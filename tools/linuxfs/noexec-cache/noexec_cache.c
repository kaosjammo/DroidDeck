#define _GNU_SOURCE
#include "noexec_cache.h"

#include <errno.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#define HASH_BUCKETS 1024u

struct cache_key {
  uint64_t dev;
  uint64_t ino;
  uint64_t file_size;
  int64_t mtime_sec;
  int64_t mtime_nsec;
  uint64_t offset;
  uint64_t length;
};

struct cache_entry {
  struct cache_key key;
  int memfd;
  struct cache_entry *hnext;
  struct cache_entry *lru_prev;
  struct cache_entry *lru_next;
};

struct cache_table {
  struct cache_entry *buckets[HASH_BUCKETS];
  struct cache_entry *lru_head;
  struct cache_entry *lru_tail;
  size_t count;
  uint64_t total_bytes;
  size_t max_entries;
  uint64_t max_bytes;
  uint64_t max_entry_bytes;
};

static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
  (void)sig;
  g_stop = 1;
}

// Direct kernel syscall bypasses libddnatv-hook.so UID translation on getsockopt/geteuid.
static long kernel_syscall(long nr, long a1, long a2, long a3, long a4, long a5) {
#if defined(__aarch64__)
  register long x8 __asm__("x8") = nr;
  register long x0 __asm__("x0") = a1;
  register long x1 __asm__("x1") = a2;
  register long x2 __asm__("x2") = a3;
  register long x3 __asm__("x3") = a4;
  register long x4 __asm__("x4") = a5;
  __asm__ volatile("svc #0"
                   : "+r"(x0)
                   : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4)
                   : "memory");
  if (x0 < 0 && x0 >= -4095) {
    errno = (int)(-x0);
    return -1;
  }
  return x0;
#elif defined(__x86_64__)
  long ret;
  register long r10 __asm__("r10") = a4;
  register long r8 __asm__("r8") = a5;
  __asm__ volatile("syscall"
                   : "=a"(ret)
                   : "a"(nr), "D"(a1), "S"(a2), "d"(a3), "r"(r10), "r"(r8)
                   : "rcx", "r11", "memory");
  if (ret < 0 && ret >= -4095) {
    errno = (int)(-ret);
    return -1;
  }
  return ret;
#else
  return syscall(nr, a1, a2, a3, a4, a5);
#endif
}

static int create_memfd(const char *name, unsigned int flags) {
  return (int)syscall(SYS_memfd_create, name, flags);
}

static int64_t monotonic_ms(void) {
  struct timespec ts;
  if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
  return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int wait_fd(int fd, short events, int64_t deadline_ms) {
  for (;;) {
    int64_t rem = deadline_ms - monotonic_ms();
    if (rem <= 0) {
      errno = ETIMEDOUT;
      return -1;
    }
    int timeout = rem > (int64_t)INT_MAX ? INT_MAX : (int)rem;
    struct pollfd pfd = {.fd = fd, .events = events, .revents = 0};
    int r = poll(&pfd, 1, timeout);
    if (r < 0) {
      if (errno == EINTR) continue;
      return -1;
    }
    if (r == 0) {
      errno = ETIMEDOUT;
      return -1;
    }
    if (pfd.revents & (POLLERR | POLLNVAL)) {
      errno = EIO;
      return -1;
    }
    if (pfd.revents & (events | POLLHUP)) return 0;
  }
}

static uint32_t key_hash(const struct cache_key *k) {
  uint64_t h = k->dev ^ (k->ino * 0x9e3779b97f4a7c15ull);
  h ^= k->file_size * 0xbf58476d1ce4e5b9ull;
  h ^= ((uint64_t)k->mtime_sec << 17) ^ (uint64_t)k->mtime_nsec;
  h ^= (k->offset * 0x94d049bb133111ebull) ^ k->length;
  h ^= h >> 30;
  h *= 0xbf58476d1ce4e5b9ull;
  h ^= h >> 27;
  return (uint32_t)(h & (HASH_BUCKETS - 1u));
}

static int key_equal(const struct cache_key *a, const struct cache_key *b) {
  return a->dev == b->dev && a->ino == b->ino && a->file_size == b->file_size &&
         a->mtime_sec == b->mtime_sec && a->mtime_nsec == b->mtime_nsec &&
         a->offset == b->offset && a->length == b->length;
}

static void lru_unlink(struct cache_table *t, struct cache_entry *e) {
  if (e->lru_prev) e->lru_prev->lru_next = e->lru_next;
  else t->lru_head = e->lru_next;
  if (e->lru_next) e->lru_next->lru_prev = e->lru_prev;
  else t->lru_tail = e->lru_prev;
  e->lru_prev = e->lru_next = NULL;
}

static void lru_push_front(struct cache_table *t, struct cache_entry *e) {
  e->lru_prev = NULL;
  e->lru_next = t->lru_head;
  if (t->lru_head) t->lru_head->lru_prev = e;
  else t->lru_tail = e;
  t->lru_head = e;
}

static struct cache_entry *cache_lookup(struct cache_table *t, const struct cache_key *k) {
  uint32_t b = key_hash(k);
  for (struct cache_entry *e = t->buckets[b]; e; e = e->hnext) {
    if (key_equal(&e->key, k)) {
      if (t->lru_head != e) {
        lru_unlink(t, e);
        lru_push_front(t, e);
      }
      return e;
    }
  }
  return NULL;
}

static void cache_evict_one(struct cache_table *t) {
  struct cache_entry *victim = t->lru_tail;
  if (!victim) return;
  lru_unlink(t, victim);
  uint32_t b = key_hash(&victim->key);
  struct cache_entry **pp = &t->buckets[b];
  while (*pp) {
    if (*pp == victim) {
      *pp = victim->hnext;
      break;
    }
    pp = &(*pp)->hnext;
  }
  t->total_bytes -= victim->key.length;
  t->count--;
  if (victim->memfd >= 0) close(victim->memfd);
  free(victim);
}

static void cache_destroy(struct cache_table *t) {
  while (t->lru_tail) cache_evict_one(t);
}

static int cache_insert(struct cache_table *t, const struct cache_key *k, int memfd) {
  if (k->length > t->max_bytes || t->max_entries == 0) return -1;
  while (t->lru_tail && (t->count >= t->max_entries || k->length > t->max_bytes - t->total_bytes)) {
    cache_evict_one(t);
  }
  struct cache_entry *e = calloc(1, sizeof *e);
  if (!e) return -1;
  e->key = *k;
  e->memfd = memfd;
  uint32_t b = key_hash(k);
  e->hnext = t->buckets[b];
  t->buckets[b] = e;
  lru_push_front(t, e);
  t->count++;
  t->total_bytes += k->length;
  return 0;
}

static int build_sealed_memfd(int src_fd, const struct cache_key *k) {
  int mfd = create_memfd("noexec-shared", MFD_CLOEXEC | MFD_ALLOW_SEALING);
  if (mfd < 0) return -1;
  if (ftruncate(mfd, (off_t)k->length) != 0) {
    int err = errno;
    close(mfd);
    errno = err;
    return -1;
  }
  uint64_t avail = k->offset < k->file_size ? (k->file_size - k->offset) : 0;
  uint64_t to_copy = avail < k->length ? avail : k->length;
  uint64_t done = 0;
  unsigned char buf[65536];
  while (done < to_copy) {
    size_t want = sizeof buf;
    if (to_copy - done < want) want = (size_t)(to_copy - done);
    ssize_t r = pread(src_fd, buf, want, (off_t)(k->offset + done));
    if (r < 0) {
      if (errno == EINTR) continue;
      int err = errno;
      close(mfd);
      errno = err;
      return -1;
    }
    if (r == 0) break;
    size_t off = 0;
    while (off < (size_t)r) {
      ssize_t w = write(mfd, buf + off, (size_t)r - off);
      if (w <= 0) {
        if (w < 0 && errno == EINTR) continue;
        int err = (w < 0 && errno) ? errno : EIO;
        close(mfd);
        errno = err;
        return -1;
      }
      off += (size_t)w;
    }
    done += (uint64_t)r;
  }
  if (done != to_copy) {
    close(mfd);
    errno = ESTALE;
    return -1;
  }
  struct stat st2;
  if (fstat(src_fd, &st2) != 0 || (uint64_t)st2.st_size != k->file_size ||
      (int64_t)st2.st_mtim.tv_sec != k->mtime_sec ||
      (int64_t)st2.st_mtim.tv_nsec != k->mtime_nsec) {
    close(mfd);
    errno = ESTALE;
    return -1;
  }
  if (fcntl(mfd, F_ADD_SEALS, DD_NOEXEC_REQUIRED_SEALS) != 0) {
    int err = errno;
    close(mfd);
    errno = err;
    return -1;
  }
  return mfd;
}

static int recv_req(int cfd, struct dd_noexec_req *req, int *out_fd, int64_t deadline) {
  unsigned char *dst = (unsigned char *)req;
  size_t got = 0;
  int received_fd = -1;
  union {
    char buf[CMSG_SPACE(sizeof(int) * 4)];
    struct cmsghdr align;
  } cbuf;

  while (got < sizeof *req) {
    struct iovec iov = {dst + got, sizeof *req - got};
    struct msghdr msg;
    memset(&msg, 0, sizeof msg);
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cbuf.buf;
    msg.msg_controllen = sizeof cbuf.buf;
    ssize_t n = recvmsg(cfd, &msg, MSG_CMSG_CLOEXEC);
    if (n < 0) {
      if (errno == EINTR) continue;
      if ((errno == EAGAIN || errno == EWOULDBLOCK) && wait_fd(cfd, POLLIN, deadline) == 0) continue;
      if (received_fd >= 0) close(received_fd);
      return -1;
    }
    if (n == 0) {
      if (received_fd >= 0) close(received_fd);
      errno = EPROTO;
      return -1;
    }
    for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
      if (cm->cmsg_level == SOL_SOCKET && cm->cmsg_type == SCM_RIGHTS) {
        size_t payload = cm->cmsg_len > CMSG_LEN(0) ? cm->cmsg_len - CMSG_LEN(0) : 0;
        size_t nfds = payload / sizeof(int);
        int *fds = (int *)CMSG_DATA(cm);
        for (size_t i = 0; i < nfds; i++) {
          if (received_fd < 0) received_fd = fds[i];
          else close(fds[i]);
        }
      }
    }
    if (msg.msg_flags & MSG_CTRUNC) {
      if (received_fd >= 0) close(received_fd);
      errno = EPROTO;
      return -1;
    }
    got += (size_t)n;
  }
  *out_fd = received_fd;
  return 0;
}

static void send_resp(int cfd, uint32_t status, uint64_t length, int memfd, int64_t deadline) {
  struct dd_noexec_resp resp = {DD_NOEXEC_MAGIC, status, length};
  const unsigned char *src = (const unsigned char *)&resp;
  size_t sent = 0;
  int attach_fd = (status == 0 && memfd >= 0);

  while (sent < sizeof resp) {
    struct iovec iov = {(void *)(src + sent), sizeof resp - sent};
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
      memcpy(CMSG_DATA(cm), &memfd, sizeof(int));
    }
    ssize_t n = sendmsg(cfd, &msg, MSG_NOSIGNAL);
    if (n < 0) {
      if (errno == EINTR) continue;
      if ((errno == EAGAIN || errno == EWOULDBLOCK) && wait_fd(cfd, POLLOUT, deadline) == 0) continue;
      return;
    }
    if (n == 0) return;
    attach_fd = 0;
    sent += (size_t)n;
  }
}

static void handle_client(int cfd, struct cache_table *cache, uint64_t page_size, uid_t self_uid) {
  struct ucred cred;
  socklen_t clen = sizeof cred;
  if (kernel_syscall(SYS_getsockopt, cfd, SOL_SOCKET, SO_PEERCRED, (long)&cred, (long)&clen) != 0 ||
      clen != sizeof cred || cred.uid != self_uid) {
    return;
  }
  int64_t deadline = monotonic_ms() + DD_NOEXEC_TIMEOUT_MS;

  struct dd_noexec_req req;
  int src_fd = -1;
  if (recv_req(cfd, &req, &src_fd, deadline) != 0) return;

  if (req.magic != DD_NOEXEC_MAGIC || req.version != DD_NOEXEC_VERSION || src_fd < 0) {
    if (src_fd >= 0) close(src_fd);
    send_resp(cfd, EINVAL, 0, -1, deadline);
    return;
  }

  struct stat st;
  if (fstat(src_fd, &st) != 0 || !S_ISREG(st.st_mode)) {
    close(src_fd);
    send_resp(cfd, EINVAL, 0, -1, deadline);
    return;
  }

  if ((uint64_t)st.st_dev != req.dev || (uint64_t)st.st_ino != req.ino ||
      (uint64_t)st.st_size != req.file_size ||
      (int64_t)st.st_mtim.tv_sec != req.mtime_sec ||
      (int64_t)st.st_mtim.tv_nsec != req.mtime_nsec) {
    close(src_fd);
    send_resp(cfd, ESTALE, 0, -1, deadline);
    return;
  }

  if (req.length > cache->max_entry_bytes ||
      !dd_noexec_bounds_ok(req.file_size, req.offset, req.length, page_size)) {
    close(src_fd);
    send_resp(cfd, EINVAL, 0, -1, deadline);
    return;
  }

  struct cache_key key = {
    .dev = req.dev,
    .ino = req.ino,
    .file_size = req.file_size,
    .mtime_sec = req.mtime_sec,
    .mtime_nsec = req.mtime_nsec,
    .offset = req.offset,
    .length = req.length,
  };

  struct cache_entry *hit = cache_lookup(cache, &key);
  if (hit) {
    close(src_fd);
    send_resp(cfd, 0, key.length, hit->memfd, deadline);
    return;
  }

  int mfd = build_sealed_memfd(src_fd, &key);
  int build_err = errno;
  close(src_fd);
  if (mfd < 0) {
    send_resp(cfd, (uint32_t)(build_err ? build_err : EIO), 0, -1, deadline);
    return;
  }

  if (cache_insert(cache, &key, mfd) != 0) {
    send_resp(cfd, 0, key.length, mfd, deadline);
    close(mfd);
    return;
  }
  send_resp(cfd, 0, key.length, mfd, deadline);
}

static int parse_u64(const char *s, uint64_t *out) {
  if (!s || s[0] < '0' || s[0] > '9') return -1;
  char *end = NULL;
  errno = 0;
  unsigned long long v = strtoull(s, &end, 10);
  if (errno != 0 || !end || *end != '\0') return -1;
  *out = (uint64_t)v;
  return 0;
}

static int safe_unlink_socket(const char *path) {
  struct stat st;
  if (lstat(path, &st) != 0) {
    return errno == ENOENT ? 0 : -1;
  }
  if (!S_ISSOCK(st.st_mode)) {
    errno = EEXIST;
    return -1;
  }
  return unlink(path);
}

int main(int argc, char **argv) {
  struct cache_table cache;
  memset(&cache, 0, sizeof cache);
  cache.max_bytes = DD_NOEXEC_DEFAULT_MAX_BYTES;
  cache.max_entries = DD_NOEXEC_DEFAULT_MAX_ENTRIES;
  cache.max_entry_bytes = DD_NOEXEC_DEFAULT_MAX_ENTRY_BYTES;

  pid_t parent_pid = 0;
  const char *sock_spec = NULL;
  for (int i = 1; i < argc; i++) {
    uint64_t parsed = 0;
    if (!strcmp(argv[i], "--max-bytes") && i + 1 < argc) {
      if (parse_u64(argv[++i], &parsed) != 0) return 2;
      cache.max_bytes = parsed;
    } else if (!strcmp(argv[i], "--max-entries") && i + 1 < argc) {
      if (parse_u64(argv[++i], &parsed) != 0 || parsed > (uint64_t)SIZE_MAX) return 2;
      cache.max_entries = (size_t)parsed;
    } else if (!strcmp(argv[i], "--max-entry-bytes") && i + 1 < argc) {
      if (parse_u64(argv[++i], &parsed) != 0) return 2;
      cache.max_entry_bytes = parsed;
    } else if (!strcmp(argv[i], "--parent-pid") && i + 1 < argc) {
      if (parse_u64(argv[++i], &parsed) != 0 || parsed == 0 || parsed > (uint64_t)INT_MAX) return 2;
      parent_pid = (pid_t)parsed;
    } else if (argv[i][0] != '-') {
      sock_spec = argv[i];
    } else {
      fprintf(stderr, "usage: %s [--max-bytes N] [--max-entries N] [--max-entry-bytes N] [--parent-pid PID] SOCKET\n", argv[0]);
      return 2;
    }
  }
  if (!sock_spec) sock_spec = getenv(DD_NOEXEC_CACHE_ENV);
  if (!sock_spec || !sock_spec[0]) return 2;

  signal(SIGPIPE, SIG_IGN);
  struct sigaction sa;
  memset(&sa, 0, sizeof sa);
  sa.sa_handler = on_signal;
  sigaction(SIGTERM, &sa, NULL);
  sigaction(SIGINT, &sa, NULL);
  sigaction(SIGHUP, &sa, NULL);

  if (parent_pid <= 0) {
    pid_t orig_ppid = getppid();
    prctl(PR_SET_PDEATHSIG, SIGTERM);
    if (getppid() != orig_ppid) return 0;
  }

  struct sockaddr_un addr;
  socklen_t addr_len = 0;
  if (dd_noexec_fill_addr(sock_spec, &addr, &addr_len) != 0) return 2;

  int is_path = sock_spec[0] != '@';
  int lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (lfd < 0) return 1;

  mode_t old_mask = 0;
  if (is_path) {
    if (safe_unlink_socket(sock_spec) != 0) {
      close(lfd);
      return 1;
    }
    old_mask = umask(0077);
  }
  if (bind(lfd, (struct sockaddr *)&addr, addr_len) != 0) {
    if (is_path) umask(old_mask);
    close(lfd);
    return 1;
  }
  if (is_path) {
    umask(old_mask);
    chmod(sock_spec, 0600);
  }
  if (listen(lfd, 64) != 0) {
    close(lfd);
    if (is_path) safe_unlink_socket(sock_spec);
    return 1;
  }

  long ps = sysconf(_SC_PAGESIZE);
  uint64_t page_size = ps > 0 ? (uint64_t)ps : 4096u;
  uid_t self_uid = (uid_t)kernel_syscall(SYS_geteuid, 0, 0, 0, 0, 0);

  while (!g_stop) {
    if (parent_pid > 0 && kill(parent_pid, 0) < 0 && (errno == ESRCH || errno == EPERM)) break;
    struct pollfd pfd = {.fd = lfd, .events = POLLIN, .revents = 0};
    int r = poll(&pfd, 1, 1000);
    if (r < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (r == 0) continue;
    for (;;) {
      int cfd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
      if (cfd < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) break;
        if (errno == EINTR) continue;
        g_stop = 1;
        break;
      }
      handle_client(cfd, &cache, page_size, self_uid);
      close(cfd);
    }
  }

  cache_destroy(&cache);
  close(lfd);
  if (is_path) safe_unlink_socket(sock_spec);
  return 0;
}
