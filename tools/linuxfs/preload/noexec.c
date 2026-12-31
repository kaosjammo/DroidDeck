#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "../noexec-cache/noexec_cache.h"

#if defined(__aarch64__) || defined(NOEXEC_TEST)

#include <linux/futex.h>

static int in_fex(void) {
  static int known = -1;
  if (known < 0) {
    char exe[512];
    ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
    exe[n > 0 ? n : 0] = 0;
    const char *name = strrchr(exe, '/');
    name = name ? name + 1 : exe;
    known = !strcmp(name, "FEX") || !strcmp(name, "FEXInterpreter") || !strcmp(name, "FEXLoader");
  }
  return known;
}

__attribute__((visibility("hidden"))) int dd_noexec_retry(int prot, int flags, int fd) {
  int error = errno;
  struct statvfs vfs;
  int retry = (error == EACCES || error == EPERM) && (prot & PROT_EXEC) && fd >= 0 && !(flags & MAP_ANONYMOUS) &&
              in_fex() && fstatvfs(fd, &vfs) == 0 && (vfs.f_flag & ST_NOEXEC);
  errno = error;
  return retry;
}

static int (*real_mprotect)(void *, size_t, int);
static int (*real_sigaction)(int, const struct sigaction *, struct sigaction *);
static long (*real_syscall)(long, ...);
static __thread int in_noexec_replace;

struct span {
  uintptr_t lo, hi;
  int prot;
};

struct backing_id {
  int valid;
  uint64_t dev;
  uint64_t ino;
  uint64_t file_off;
};

#define RECENT_COPIES 64
#define RETRIED_FAULTS 16

static struct {
  _Atomic uintptr_t lo, hi;
} recent[RECENT_COPIES];
static struct {
  atomic_int tid;
  atomic_uint generation;
  _Atomic uintptr_t addr;
} retried[RETRIED_FAULTS];
static atomic_uint copying, generation, retried_next;
static atomic_flag guard_lock = ATOMIC_FLAG_INIT;
static _Atomic uintptr_t guard_owner;
static int guard_depth;
static const struct sigaction reset_action;
static _Atomic(const struct sigaction *) chained = &reset_action;
static struct sigaction *record_pool;
static size_t record_free;

static void guard_enter(uint64_t *saved) {
  uint64_t all = ~0ULL;
  uintptr_t self = (uintptr_t)pthread_self();
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, &all, saved, sizeof all);
  if (atomic_load(&guard_owner) == self) {
    guard_depth++;
    return;
  }
  while (atomic_flag_test_and_set(&guard_lock)) syscall(SYS_sched_yield);
  atomic_store(&guard_owner, self);
  guard_depth = 1;
}

static void guard_leave(const uint64_t *saved) {
  if (!--guard_depth) {
    atomic_store(&guard_owner, 0);
    atomic_flag_clear(&guard_lock);
  }
  syscall(SYS_rt_sigprocmask, SIG_SETMASK, saved, NULL, sizeof *saved);
}

static const struct sigaction *record(const struct sigaction *action) {
  if (!record_free) {
    void *page = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (page == MAP_FAILED) return NULL;
    record_pool = page;
    record_free = 4096 / sizeof *record_pool;
  }
  record_free--;
  *record_pool = *action;
  return record_pool++;
}

static uintptr_t handler_of(const struct sigaction *action) {
  return (action->sa_flags & SA_SIGINFO) ? (uintptr_t)action->sa_sigaction : (uintptr_t)action->sa_handler;
}

static int copied(unsigned slot, uintptr_t addr) {
  return addr >= atomic_load(&recent[slot].lo) && addr < atomic_load(&recent[slot].hi);
}

static int absorb(uintptr_t addr) {
  unsigned active, slot = 0, now = atomic_load(&generation);
  int waited = 0;
  while ((active = atomic_load(&copying)) && copied(active - 1, addr)) {
    syscall(SYS_futex, &copying, FUTEX_WAIT, active, NULL, NULL, 0);
    waited = 1;
  }
  if (waited) return 1;
  while (slot < RECENT_COPIES && !copied(slot, addr)) slot++;
  if (slot == RECENT_COPIES) return 0;
  int tid = (int)syscall(SYS_gettid);
  for (slot = 0; slot < RETRIED_FAULTS; slot++)
    if (atomic_load(&retried[slot].tid) == tid && atomic_load(&retried[slot].addr) == addr && atomic_load(&retried[slot].generation) == now) {
      atomic_store(&retried[slot].tid, 0);
      return 0;
    }
  slot = atomic_fetch_add(&retried_next, 1) % RETRIED_FAULTS;
  atomic_store(&retried[slot].tid, 0);
  atomic_store(&retried[slot].addr, addr);
  atomic_store(&retried[slot].generation, now);
  atomic_store(&retried[slot].tid, tid);
  return 1;
}

static void on_fault(int sig, siginfo_t *info, void *context) {
  int error = errno;
  int handled = info->si_code == SEGV_ACCERR && absorb((uintptr_t)info->si_addr);
  errno = error;
  if (handled) return;
  const struct sigaction *action;
  uintptr_t handler;
  int flags, sent = info->si_code <= 0;
  for (;;) {
    action = atomic_load(&chained);
    flags = action->sa_flags;
    handler = handler_of(action);
    if (!(flags & SA_RESETHAND) || handler == (uintptr_t)SIG_DFL || handler == (uintptr_t)SIG_IGN ||
        atomic_compare_exchange_strong(&chained, &action, &reset_action))
      break;
  }
  if (handler == (uintptr_t)SIG_IGN && sent) return;
  if (handler == (uintptr_t)SIG_DFL || handler == (uintptr_t)SIG_IGN) {
    struct sigaction fallback;
    memset(&fallback, 0, sizeof fallback);
    fallback.sa_handler = SIG_DFL;
    real_sigaction(SIGSEGV, &fallback, NULL);
    if (sent) syscall(SYS_tgkill, getpid(), syscall(SYS_gettid), SIGSEGV);
    errno = error;
    return;
  }
  if (flags & SA_SIGINFO)
    ((void (*)(int, siginfo_t *, void *))handler)(sig, info, context);
  else
    ((void (*)(int))handler)(sig);
}

static int guarding(void) {
  struct sigaction current;
  return !real_sigaction(SIGSEGV, NULL, &current) && (current.sa_flags & SA_SIGINFO) && current.sa_sigaction == on_fault;
}

static int guard(const struct sigaction *next, const struct sigaction **replaced) {
  const struct sigaction *published = record(next);
  if (!published) {
    errno = ENOMEM;
    return -1;
  }
  struct sigaction mine = *next;
  mine.sa_sigaction = on_fault;
  mine.sa_flags = (next->sa_flags | SA_SIGINFO) & ~SA_RESETHAND;
  const struct sigaction *before = atomic_exchange(&chained, published);
  if (replaced) *replaced = before;
  if (!real_sigaction(SIGSEGV, &mine, NULL)) return 0;
  atomic_compare_exchange_strong(&chained, &published, before);
  return -1;
}

static int held(int prot, int guarded) {
  return guarded ? (prot | PROT_READ) & ~PROT_WRITE : prot | PROT_READ;
}

// Bypasses libddsession.so hooks (robust.c SYS_openat, udevmon/net/netif/ntsync/opens).
static inline long raw_sys(long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
  long (*fn)(long, ...) = __atomic_load_n(&real_syscall, __ATOMIC_ACQUIRE);
  if (!fn) {
    fn = (long (*)(long, ...))dlsym(RTLD_NEXT, "syscall");
    if (fn) __atomic_store_n(&real_syscall, fn, __ATOMIC_RELEASE);
  }
  return fn ? fn(nr, a1, a2, a3, a4, a5, a6) : syscall(nr, a1, a2, a3, a4, a5, a6);
}

static inline int raw_open_ro(const char *path) {
  return (int)raw_sys(SYS_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0, 0, 0);
}

static inline void raw_close(int fd) {
  if (fd >= 0) raw_sys(SYS_close, fd, 0, 0, 0, 0, 0);
}

// Strip a host rootfs prefix when /proc/self/maps paths are re-translated by NativeGuest or PRoot.
static const char *strip_root_prefix(const char *path, const char *root) {
  if (!root || root[0] != '/') return NULL;
  size_t rlen = strlen(root);
  while (rlen > 1 && root[rlen - 1] == '/') rlen--;
  if (rlen <= 1 || strncmp(path, root, rlen) != 0) return NULL;
  if (path[rlen] == '/') return path + rlen;
  return NULL;
}

static int open_maps_path_ro(const char *path) {
  int fd = raw_open_ro(path);
  if (fd >= 0 || errno != ENOENT) return fd;
  const char *guest = strip_root_prefix(path, getenv("DDNATV_ROOT"));
  if (!guest) guest = strip_root_prefix(path, getenv("PROOT_FP_ROOT"));
  if (guest) fd = raw_open_ro(guest);
  return fd;
}

static int64_t monotonic_ms(void) {
  struct timespec ts;
  if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
  return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int wait_fd(int fd, short events, int64_t deadline_ms) {
  for (;;) {
    int64_t rem = deadline_ms - monotonic_ms();
    if (rem <= 0) return -1;
    struct pollfd pfd = {.fd = fd, .events = events, .revents = 0};
    struct timespec ts = {.tv_sec = rem / 1000, .tv_nsec = (rem % 1000) * 1000000};
    long r = raw_sys(SYS_ppoll, (long)&pfd, 1, (long)&ts, 0, 8, 0);
    if (r < 0) {
      if (errno == EINTR) continue;
      return -1;
    }
    if (r == 0) return -1;
    if (pfd.revents & (POLLERR | POLLNVAL)) return -1;
    if (pfd.revents & (events | POLLHUP)) return 0;
  }
}

static int cache_sock_configured(void) {
  const char *spec = getenv(DD_NOEXEC_CACHE_ENV);
  return spec && spec[0] != '\0';
}

static int request_cached_memfd(int src_fd, const struct stat *st, uint64_t file_off, size_t size, size_t page_size) {
  int saved_err = errno;
  const char *spec = getenv(DD_NOEXEC_CACHE_ENV);
  if (!spec || !spec[0] || src_fd < 0 || !st ||
      !dd_noexec_bounds_ok((uint64_t)st->st_size, file_off, (uint64_t)size, (uint64_t)page_size)) {
    errno = saved_err;
    return -1;
  }

  struct sockaddr_un addr;
  socklen_t addr_len = 0;
  if (dd_noexec_fill_addr(spec, &addr, &addr_len) != 0) {
    errno = saved_err;
    return -1;
  }

  int sfd = (int)raw_sys(SYS_socket, AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0, 0, 0, 0);
  if (sfd < 0) {
    errno = saved_err;
    return -1;
  }

  int64_t deadline = monotonic_ms() + DD_NOEXEC_TIMEOUT_MS;
  if (raw_sys(SYS_connect, sfd, (long)&addr, (long)addr_len, 0, 0, 0) != 0) {
    if (errno != EINPROGRESS || wait_fd(sfd, POLLOUT, deadline) != 0) {
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    int so_err = 0;
    socklen_t so_len = sizeof so_err;
    if (raw_sys(SYS_getsockopt, sfd, SOL_SOCKET, SO_ERROR, (long)&so_err, (long)&so_len, 0) != 0 || so_err != 0) {
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
  }

  struct dd_noexec_req req = {
    .magic = DD_NOEXEC_MAGIC,
    .version = DD_NOEXEC_VERSION,
    .dev = (uint64_t)st->st_dev,
    .ino = (uint64_t)st->st_ino,
    .file_size = (uint64_t)st->st_size,
    .mtime_sec = (int64_t)st->st_mtim.tv_sec,
    .mtime_nsec = (int64_t)st->st_mtim.tv_nsec,
    .offset = file_off,
    .length = (uint64_t)size,
  };

  const unsigned char *src = (const unsigned char *)&req;
  size_t sent = 0;
  int attach_fd = 1;
  while (sent < sizeof req) {
    struct iovec iov = {(void *)(src + sent), sizeof req - sent};
    struct msghdr msg;
    union {
      char buf[CMSG_SPACE(sizeof(int))];
      struct cmsghdr align;
    } cbuf;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    if (attach_fd) {
      memset(cbuf.buf, 0, sizeof cbuf.buf);
      msg.msg_control = cbuf.buf;
      msg.msg_controllen = CMSG_SPACE(sizeof(int));
      struct cmsghdr *cm = CMSG_FIRSTHDR(&msg);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int));
      memcpy(CMSG_DATA(cm), &src_fd, sizeof(int));
    }
    ssize_t n = (ssize_t)raw_sys(SYS_sendmsg, sfd, (long)&msg, MSG_NOSIGNAL, 0, 0, 0);
    if (n < 0) {
      if (errno == EINTR) continue;
      if ((errno == EAGAIN || errno == EWOULDBLOCK) && wait_fd(sfd, POLLOUT, deadline) == 0) continue;
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    if (n == 0) {
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    attach_fd = 0;
    sent += (size_t)n;
  }

  struct dd_noexec_resp resp;
  unsigned char *dst = (unsigned char *)&resp;
  size_t got = 0;
  int mfd = -1;
  union {
    char buf[CMSG_SPACE(sizeof(int) * 4)];
    struct cmsghdr align;
  } rbuf;

  while (got < sizeof resp) {
    struct iovec iov = {dst + got, sizeof resp - got};
    struct msghdr msg;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = rbuf.buf;
    msg.msg_controllen = sizeof rbuf.buf;
    ssize_t n = (ssize_t)raw_sys(SYS_recvmsg, sfd, (long)&msg, MSG_CMSG_CLOEXEC, 0, 0, 0);
    if (n < 0) {
      if (errno == EINTR) continue;
      if ((errno == EAGAIN || errno == EWOULDBLOCK) && wait_fd(sfd, POLLIN, deadline) == 0) continue;
      raw_close(mfd);
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    if (n == 0) {
      raw_close(mfd);
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
      if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
        size_t payload = cm->cmsg_len > CMSG_LEN(0) ? cm->cmsg_len - CMSG_LEN(0) : 0;
        size_t nfds = payload / sizeof(int);
        int *fds = (int *)CMSG_DATA(cm);
        for (size_t i = 0; i < nfds; i++) {
          if (mfd < 0) mfd = fds[i];
          else raw_close(fds[i]);
        }
      }
    }
    if (msg.msg_flags & MSG_CTRUNC) {
      raw_close(mfd);
      raw_close(sfd);
      errno = saved_err;
      return -1;
    }
    got += (size_t)n;
  }
  raw_close(sfd);

  if (resp.magic != DD_NOEXEC_MAGIC || resp.status != 0 || resp.length != (uint64_t)size || mfd < 0) {
    raw_close(mfd);
    errno = saved_err;
    return -1;
  }
  struct stat mst;
  int seals = fcntl(mfd, F_GET_SEALS);
  if (fstat(mfd, &mst) != 0 || (uint64_t)mst.st_size != (uint64_t)size || seals < 0 ||
      (seals & DD_NOEXEC_REQUIRED_SEALS) != DD_NOEXEC_REQUIRED_SEALS) {
    raw_close(mfd);
    errno = saved_err;
    return -1;
  }
  errno = saved_err;
  return mfd;
}

static size_t private_range(uintptr_t start, uintptr_t end, struct span *spans, size_t cap,
                            struct backing_id *backing, char *path_buf, size_t path_cap) {
  char buf[4096];
  size_t used = 0, count = 0;
  uintptr_t covered = start;
  int file_backed = 0;
  if (backing) backing->valid = 0;
  if (path_buf && path_cap > 0) path_buf[0] = '\0';
  int fd = raw_open_ro("/proc/self/maps");
  if (fd < 0) return 0;
  for (;;) {
    if (used >= sizeof buf - 1) used = 0;
    ssize_t n;
    do {
      n = read(fd, buf + used, sizeof buf - 1 - used);
    } while (n < 0 && errno == EINTR);
    if (n <= 0) break;
    used += (size_t)n;
    buf[used] = 0;
    char *line = buf, *nl;
    while ((nl = strchr(line, '\n'))) {
      *nl = 0;
      char *p = line;
      uintptr_t lo = strtoull(p, &p, 16), hi = strtoull(p + 1, &p, 16);
      char perms[5] = {0};
      uint64_t vma_off = 0, dev = 0, ino = 0;
      const char *path = NULL;
      if (*p == ' ') {
        memcpy(perms, p + 1, 4);
        char *field = p + 5;
        vma_off = strtoull(field, &field, 16);
        while (*field == ' ') field++;
        unsigned long maj = strtoul(field, &field, 16);
        unsigned long min = 0;
        if (*field == ':') min = strtoul(field + 1, &field, 16);
        dev = (uint64_t)makedev(maj, min);
        while (*field == ' ') field++;
        ino = strtoull(field, &field, 10);
        while (*field == ' ' || *field == '\t') field++;
        if (*field) path = field;
      }
      line = nl + 1;
      if (hi <= covered || lo >= end) continue;
      if (lo > covered || perms[3] != 'p' || count == cap) {
        raw_close(fd);
        if (backing) backing->valid = 0;
        return 0;
      }
      spans[count].lo = covered;
      spans[count].hi = hi < end ? hi : end;
      file_backed |= (ino != 0);
      spans[count].prot = (perms[0] == 'r' ? PROT_READ : 0) | (perms[1] == 'w' ? PROT_WRITE : 0) | (perms[2] == 'x' ? PROT_EXEC : 0);
      if (backing && count == 0 && ino != 0 && path && path[0] == '/' &&
          strncmp(path, "/memfd:", 7) != 0 && !strstr(path, " (deleted)")) {
        size_t plen = strlen(path);
        if (!path_buf || plen < path_cap) {
          backing->dev = dev;
          backing->ino = ino;
          backing->file_off = vma_off + (uint64_t)(covered - lo);
          if (path_buf) memcpy(path_buf, path, plen + 1);
          backing->valid = 1;
        }
      } else if (backing && count > 0) {
        backing->valid = 0;
      }
      covered = spans[count++].hi;
      if (covered >= end) {
        raw_close(fd);
        if (backing && count != 1) backing->valid = 0;
        return file_backed ? count : 0;
      }
    }
    used = strlen(line);
    memmove(buf, line, used);
  }
  raw_close(fd);
  if (backing) backing->valid = 0;
  return 0;
}

static void restore(const struct span *spans, size_t count, int guarded) {
  for (size_t i = 0; i < count; i++)
    if (held(spans[i].prot, guarded) != spans[i].prot) real_mprotect((void *)spans[i].lo, spans[i].hi - spans[i].lo, spans[i].prot);
}

static int fetch_cached_for_backing(const struct backing_id *backing, const char *path, size_t size, size_t page_size) {
  int file_fd = open_maps_path_ro(path);
  if (file_fd < 0) return -1;
  struct stat st;
  int mfd = -1;
  if (fstat(file_fd, &st) == 0 && S_ISREG(st.st_mode) &&
      (uint64_t)st.st_dev == backing->dev && (uint64_t)st.st_ino == backing->ino) {
    mfd = request_cached_memfd(file_fd, &st, backing->file_off, size, page_size);
  }
  raw_close(file_fd);
  return mfd;
}

static int replace_shared(void *addr, size_t size, int prot, const struct span *spans, size_t count, int guarded, int mfd, int *mismatch) {
  // Serialized by guard_lock; static avoids adding 16 KiB to caller thread stacks.
  static unsigned char chunk[16384];
  size_t opened = 0;
  *mismatch = 0;
  in_noexec_replace++;
  void *ref = mmap(NULL, size, PROT_READ, MAP_PRIVATE, mfd, 0);
  if (ref == MAP_FAILED) {
    in_noexec_replace--;
    *mismatch = 1;
    return -1;
  }
  while (opened < count && (held(spans[opened].prot, guarded) == spans[opened].prot ||
                            !real_mprotect((void *)spans[opened].lo, spans[opened].hi - spans[opened].lo, held(spans[opened].prot, guarded))))
    opened++;
  if (opened < count) {
    restore(spans, opened, guarded);
    munmap(ref, size);
    in_noexec_replace--;
    *mismatch = 1;
    return -1;
  }
  // Verify the live private mapping has no dirty COW modifications (e.g. PE relocations).
  size_t off = 0;
  while (off < size) {
    size_t want = sizeof chunk;
    if (size - off < want) want = size - off;
    struct iovec local = {chunk, want};
    struct iovec remote = {(unsigned char *)addr + off, want};
    if (process_vm_readv(getpid(), &local, 1, &remote, 1, 0) != (ssize_t)want ||
        memcmp(chunk, (const unsigned char *)ref + off, want) != 0) {
      restore(spans, opened, guarded);
      munmap(ref, size);
      in_noexec_replace--;
      *mismatch = 1;
      return -1;
    }
    off += want;
  }
  int result = mmap(addr, size, prot, MAP_PRIVATE | MAP_FIXED, mfd, 0) == addr ? 0 : -1;
  if (result) restore(spans, count, guarded);
  munmap(ref, size);
  in_noexec_replace--;
  return result;
}

static int replace(void *addr, size_t size, int prot, const struct span *spans, size_t count, int guarded) {
  size_t opened = 0;
  int fd = memfd_create("noexec-image", MFD_CLOEXEC);
  if (fd < 0) return -1;
  if (ftruncate(fd, (off_t)size)) {
    raw_close(fd);
    return -1;
  }
  in_noexec_replace++;
  void *copy = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (copy == MAP_FAILED) {
    in_noexec_replace--;
    raw_close(fd);
    return -1;
  }
  while (opened < count && (held(spans[opened].prot, guarded) == spans[opened].prot ||
                            !real_mprotect((void *)spans[opened].lo, spans[opened].hi - spans[opened].lo, held(spans[opened].prot, guarded))))
    opened++;
  struct iovec local = {copy, size}, remote = {addr, size};
  if (opened < count || process_vm_readv(getpid(), &local, 1, &remote, 1, 0) != (ssize_t)size || real_mprotect(copy, size, prot)) {
    restore(spans, opened, guarded);
    munmap(copy, size);
    in_noexec_replace--;
    raw_close(fd);
    return -1;
  }
  int result = mmap(addr, size, prot, MAP_PRIVATE | MAP_FIXED, fd, 0) == addr ? 0 : -1;
  if (result) restore(spans, count, guarded);
  munmap(copy, size);
  in_noexec_replace--;
  raw_close(fd);
  return result;
}

static int prefetch_shared_memfd(uintptr_t start, uintptr_t end, size_t page, struct backing_id *out_backing) {
  struct span pre_spans[2];
  char path[PATH_MAX];
  out_backing->valid = 0;
  size_t pre_count = private_range(start, end, pre_spans, 2, out_backing, path, sizeof path);
  if (pre_count != 1 || !out_backing->valid) return -1;
  return fetch_cached_for_backing(out_backing, path, (size_t)(end - start), page);
}

static int copy_to_anonymous(void *addr, size_t len, int prot) {
  uintptr_t page = (uintptr_t)sysconf(_SC_PAGESIZE);
  uintptr_t start = (uintptr_t)addr, end = (start + len + page - 1) & ~(page - 1);
  struct span spans[64];
  struct backing_id pre_backing, live_backing;
  struct sigaction current;
  size_t count = 0;
  uint64_t saved;
  if (start & (page - 1) || end <= start) return -1;

  int cached_fd = -1;
  pre_backing.valid = 0;
  if (!(prot & PROT_WRITE) && cache_sock_configured()) {
    cached_fd = prefetch_shared_memfd(start, end, (size_t)page, &pre_backing);
  }

  guard_enter(&saved);
  if (!(count = private_range(start, end, spans, sizeof spans / sizeof *spans, &live_backing, NULL, 0))) {
    guard_leave(&saved);
    raw_close(cached_fd);
    return -1;
  }
  int guarded = guarding() || (!real_sigaction(SIGSEGV, NULL, &current) && !guard(&current, NULL));
  unsigned slot = atomic_fetch_add(&generation, 1) % RECENT_COPIES;
  if (guarded) {
    atomic_store(&recent[slot].hi, 0);
    atomic_store(&recent[slot].lo, start);
    atomic_store(&recent[slot].hi, end);
    atomic_store(&copying, slot + 1);
  }
  int result = -1;
  int use_shared = cached_fd >= 0 && count == 1 && live_backing.valid &&
                   live_backing.dev == pre_backing.dev && live_backing.ino == pre_backing.ino &&
                   live_backing.file_off == pre_backing.file_off;
  if (use_shared) {
    int mismatch = 0;
    result = replace_shared(addr, end - start, prot, spans, count, guarded, cached_fd, &mismatch);
    if (result && mismatch) {
      result = replace(addr, end - start, prot, spans, count, guarded);
    }
  } else {
    result = replace(addr, end - start, prot, spans, count, guarded);
  }
  if (guarded) {
    atomic_store(&copying, 0);
    syscall(SYS_futex, &copying, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
  }
  guard_leave(&saved);
  raw_close(cached_fd);
  return result;
}

__attribute__((visibility("hidden"))) void *dd_noexec_mmap_cached(
    void *addr, size_t len, int prot, int flags, int fd, off64_t off,
    void *(*real)(void *, size_t, int, int, int, off64_t)) {
  int error = errno;
  if (in_noexec_replace > 0 || atomic_load(&guard_owner) == (uintptr_t)pthread_self()) {
    errno = error;
    return MAP_FAILED;
  }
  if ((error != EACCES && error != EPERM) || !(prot & PROT_EXEC) || (prot & PROT_WRITE) ||
      (flags & MAP_TYPE) != MAP_PRIVATE || (flags & MAP_ANONYMOUS) || fd < 0 || off < 0 || len == 0 ||
      in_fex() || !cache_sock_configured()) {
    errno = error;
    return MAP_FAILED;
  }
  struct statvfs vfs;
  int on_noexec = fstatvfs(fd, &vfs) == 0 && (vfs.f_flag & ST_NOEXEC);
#ifdef NOEXEC_TEST
  if (!on_noexec && getenv("DD_NOEXEC_TEST_SKIP_ST_NOEXEC")) on_noexec = 1;
#endif
  if (!on_noexec) {
    errno = error;
    return MAP_FAILED;
  }
  long ps = sysconf(_SC_PAGESIZE);
  size_t page = ps > 0 ? (size_t)ps : 4096u;
  if (((uint64_t)off & (page - 1u)) != 0 || len > SIZE_MAX - (page - 1u)) {
    errno = error;
    return MAP_FAILED;
  }
  size_t aligned_len = (len + page - 1u) & ~(page - 1u);
  struct stat st;
  if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
    errno = error;
    return MAP_FAILED;
  }
  int mfd = request_cached_memfd(fd, &st, (uint64_t)off, aligned_len, page);
  if (mfd < 0) {
    errno = error;
    return MAP_FAILED;
  }
  void *p = real(addr, len, prot, flags, mfd, 0);
  int map_err = errno;
  raw_close(mfd);
  if (p == MAP_FAILED) errno = map_err ? map_err : error;
  return p;
}

static uint64_t fork_saved;

static void fork_prepare(void) {
  uint64_t saved;
  guard_enter(&saved);
  fork_saved = saved;
}

static void fork_done(void) {
  uint64_t saved = fork_saved;
  guard_leave(&saved);
}

__attribute__((constructor)) static void noexec_init(void) {
  static atomic_flag registered = ATOMIC_FLAG_INIT;
  if (!atomic_flag_test_and_set(&registered)) pthread_atfork(fork_prepare, fork_done, fork_done);
  real_mprotect = (int (*)(void *, size_t, int))dlsym(RTLD_NEXT, "mprotect");
  real_sigaction = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
  long (*fn)(long, ...) = (long (*)(long, ...))dlsym(RTLD_NEXT, "syscall");
  if (fn) __atomic_store_n(&real_syscall, fn, __ATOMIC_RELEASE);
}

__attribute__((visibility("hidden"))) int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old) {
  if (!real_sigaction) noexec_init();
  uint64_t saved;
  guard_enter(&saved);
  int result;
  if (!guarding()) {
    result = real_sigaction(SIGSEGV, act, old);
  } else {
    const struct sigaction *previous = atomic_load(&chained);
    result = act ? guard(act, &previous) : 0;
    if (!result && old) *old = *previous;
  }
  guard_leave(&saved);
  return result;
}

int mprotect(void *addr, size_t len, int prot) {
  if (!real_mprotect) noexec_init();
  int result = real_mprotect(addr, len, prot);
  if (result && errno == EACCES && (prot & PROT_EXEC)) {
    result = in_fex() ? real_mprotect(addr, len, prot & ~PROT_EXEC) : copy_to_anonymous(addr, len, prot);
    if (result) errno = EACCES;
  }
  return result;
}

#else

__attribute__((visibility("hidden"))) int dd_noexec_retry(int prot, int flags, int fd) {
  (void)prot, (void)flags, (void)fd;
  return 0;
}

__attribute__((visibility("hidden"))) void *dd_noexec_mmap_cached(
    void *addr, size_t len, int prot, int flags, int fd, off64_t off,
    void *(*real)(void *, size_t, int, int, int, off64_t)) {
  (void)addr, (void)len, (void)prot, (void)flags, (void)fd, (void)off, (void)real;
  return MAP_FAILED;
}

__attribute__((visibility("hidden"))) int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old) {
  static int (*real)(int, const struct sigaction *, struct sigaction *);
  if (!real) real = (int (*)(int, const struct sigaction *, struct sigaction *))dlsym(RTLD_NEXT, "sigaction");
  return real(SIGSEGV, act, old);
}

#endif
