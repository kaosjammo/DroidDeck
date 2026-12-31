import os
from pathlib import Path
import platform
import shutil
import signal
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/mman.h>

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  int fd = open(argv[1], O_RDONLY);
  void *code = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
  printf("map %d\n", code == MAP_FAILED ? errno : 0);
  void *data = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE, fd, 0);
  printf("protect %d\n", mprotect(data, 4096, PROT_READ | PROT_EXEC) ? errno : 0);
  printf("read %c\n", code == MAP_FAILED ? '-' : *(char *)code);
  return 0;
}
"""

IMAGE = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

static void run(const char *name, void *code, size_t len, int prot) {
  int error = mprotect(code, len, prot) ? errno : 0;
  printf("%s %d %d\n", name, error, error ? -1 : ((int (*)(void))code)());
}

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  run("private", mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0), page, PROT_READ | PROT_EXEC);
  run("hidden", mmap(NULL, page, PROT_NONE, MAP_PRIVATE, fd, 0), page, PROT_READ | PROT_EXEC);
  char *mixed = mmap(NULL, 2 * page, PROT_READ, MAP_PRIVATE, fd, 0);
  if (mixed == MAP_FAILED || mmap(mixed + page, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != mixed + page)
    return 3;
  run("mixed", mixed, page + 1, PROT_READ | PROT_EXEC);
  char *past = mmap(NULL, 3 * page, PROT_NONE, MAP_PRIVATE, fd, 0);
  if (past == MAP_FAILED || mmap(past + page, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != past + page ||
      mmap(past + 2 * page, page, PROT_READ, MAP_PRIVATE | MAP_FIXED, fd, page) != past + 2 * page)
    return 3;
  int error = mprotect(past, 3 * page, PROT_READ | PROT_EXEC) ? errno : 0;
  past[page] = 7;
  printf("past %d %d\n", error, past[page]);
  error = mprotect(mmap(NULL, page, PROT_READ, MAP_SHARED, fd, 0), page, PROT_READ | PROT_EXEC) ? errno : 0;
  printf("shared %d\n", error);
  return 0;
}
"""

FAILURES = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <sys/mman.h>
#include <stdlib.h>

static void *destination;
static int fixed_calls, remap_calls, protect_calls;
void arm(void *addr) { destination = addr; }
int counts(int which) { return which == 0 ? fixed_calls : which == 1 ? remap_calls : protect_calls; }
int mprotect(void *addr, size_t len, int prot) {
  int (*next)(void *, size_t, int) = dlsym(RTLD_NEXT, "mprotect");
  if (addr == destination && (prot & PROT_EXEC)) {
    protect_calls++;
    errno = EACCES;
    return -1;
  }
  if (destination && (prot & PROT_EXEC) && getenv("FAIL_COPY")) {
    errno = EACCES;
    return -1;
  }
  return next(addr, len, prot);
}
void *mremap(void *addr, size_t old, size_t size, int flags, ...) {
  remap_calls++;
  errno = ENOMEM;
  return MAP_FAILED;
}
void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t offset) {
  void *(*next)(void *, size_t, int, int, int, off_t) = dlsym(RTLD_NEXT, "mmap");
  if (addr == destination && (flags & MAP_FIXED)) {
    void (*window)(void) = dlsym(RTLD_DEFAULT, "copy_window");
    if (window) window();
    fixed_calls++;
    if (fd >= 0 && !getenv("ALLOW_FIXED")) {
      errno = ENOMEM;
      return MAP_FAILED;
    }
  }
  return next(addr, len, prot, flags, fd, offset);
}
"""

FAILURE_IMAGE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static void mapping(void *addr, char *out) {
  FILE *maps = fopen("/proc/self/maps", "r");
  char line[1024];
  unsigned long lo, hi;
  out[0] = 0;
  while (fgets(line, sizeof line, maps))
    if (sscanf(line, "%lx-%lx", &lo, &hi) == 2 && (uintptr_t)addr >= lo && (uintptr_t)addr < hi) {
      strcpy(out, line);
      break;
    }
  fclose(maps);
}
int main(int argc, char **argv) {
  if (argc < 2) return 2;
  int anonymous = argc > 2;
  size_t page = sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  char *addr = anonymous ? mmap(NULL, page * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)
                         : mmap(NULL, page * 2, PROT_NONE, MAP_PRIVATE, fd, 0);
  if (addr == MAP_FAILED || (!anonymous && mmap(addr + page, page, PROT_READ | PROT_WRITE,
      MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != addr + page)) return 3;
  addr[page] = 73;
  char before[1024], after[1024], tail_before[1024], tail_after[1024];
  mapping(addr, before);
  mapping(addr + page, tail_before);
  void (*arm)(void *) = dlsym(RTLD_DEFAULT, "arm");
  int (*counts)(int) = dlsym(RTLD_DEFAULT, "counts");
  if (!arm || !counts) return 4;
  arm(addr);
  int result = mprotect(addr, 2 * page, PROT_READ | PROT_EXEC);
  int error = errno;
  mapping(addr, after);
  mapping(addr + page, tail_after);
  printf("result %d %d preserved %d %d tail %d calls %d %d %d\n", result, error,
      !strcmp(before, after), !strcmp(tail_before, tail_after), addr[page], counts(0), counts(1), counts(2));
  if (!result) printf("execute %d\n", ((int (*)(void))addr)());
  return 0;
}
"""

SIGNALS = r"""
#include <signal.h>

int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old);
int sigaction(int sig, const struct sigaction *act, struct sigaction *old) {
  if (sig == SIGSEGV) return dd_fault_sigaction(act, old);
  extern int __sigaction(int, const struct sigaction *, struct sigaction *);
  return __sigaction(sig, act, old);
}
"""

WRITERS = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define THREADS 4
static volatile long *slots;
static long written[THREADS];
static atomic_long progress[THREADS];
static atomic_int tids[THREADS];
static int windows;
static atomic_int stop, running;
static sigjmp_buf escape;
static volatile int faults;

static void *writer(void *arg) {
  long self = (long)arg, count = 0;
  atomic_store(&tids[self], (int)syscall(SYS_gettid));
  atomic_fetch_add(&running, 1);
  while (!atomic_load(&stop)) {
    slots[self * 64]++;
    count++;
    atomic_store_explicit(&progress[self], count, memory_order_relaxed);
  }
  written[self] = count;
  return NULL;
}

static atomic_int forked;
static int stuck;

void copy_window(void) {
  char path[64], line[32];
  for (;;) {
    for (long t = 0; t < THREADS; t++) {
      snprintf(path, sizeof path, "/proc/self/task/%d/syscall", atomic_load(&tids[t]));
      int fd = open(path, O_RDONLY);
      ssize_t got = fd < 0 ? -1 : read(fd, line, sizeof line - 1);
      if (fd >= 0) close(fd);
      if (got > 0) {
        line[got] = 0;
        if (atol(line) == SYS_futex) {
          windows++;
          return;
        }
      }
    }
    sched_yield();
  }
}

static void *forker(void *arg) {
  while (!atomic_load(&stop)) {
    int status = 0;
    pid_t child = fork();
    if (!child) {
      struct sigaction current;
      alarm(5);
      sigaction(SIGSEGV, NULL, &current);
      slots[THREADS * 64]++;
      _exit(0);
    }
    if (child < 0 || waitpid(child, &status, 0) != child || status) stuck++;
    atomic_fetch_add(&forked, 1);
  }
  return arg;
}

static void on_fault(int sig, siginfo_t *info, void *context) {
  faults++;
  siglongjmp(escape, 1);
}

static void once(int sig, siginfo_t *info, void *context) {
  struct sigaction again = {0};
  if (!faults) {
    again.sa_sigaction = once;
    again.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &again, NULL);
  }
  faults++;
  siglongjmp(escape, 1);
}

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  char *addr = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
  void (*arm)(void *) = dlsym(RTLD_DEFAULT, "arm");
  struct sigaction mine = {0}, seen;
  if (addr == MAP_FAILED || !arm) return 3;
  mine.sa_sigaction = on_fault;
  mine.sa_flags = SA_SIGINFO;
  if (argc > 2) sigaction(SIGSEGV, &mine, NULL);
  slots = (volatile long *)addr;
  for (long i = 0; i < THREADS; i++) slots[i * 64] = 0;
  arm(addr);
  pthread_t threads[THREADS];
  for (long i = 0; i < THREADS; i++)
    if (pthread_create(&threads[i], NULL, writer, (void *)i)) return 4;
  while (atomic_load(&running) < THREADS) sched_yield();
  int forking = argc > 2 && !strcmp(argv[2], "fork");
  pthread_t extra;
  if (forking && pthread_create(&extra, NULL, forker, NULL)) return 4;
  int failed = 0;
  long last[THREADS] = {0};
  for (int i = 0; i < 3000; i++) {
    for (long t = 0; t < THREADS; t++) {
      while (atomic_load(&progress[t]) == last[t]) sched_yield();
      last[t] = atomic_load(&progress[t]);
    }
    failed += mprotect(addr, page, PROT_READ | PROT_WRITE) || mprotect(addr, page, PROT_READ | PROT_WRITE | PROT_EXEC);
  }
  while (forking && !atomic_load(&forked)) sched_yield();
  atomic_store(&stop, 1);
  long lost = 0;
  if (forking) pthread_join(extra, NULL);
  for (long i = 0; i < THREADS; i++) {
    pthread_join(threads[i], NULL);
    lost += written[i] - slots[i * 64];
  }
  if (argc <= 2) sigaction(SIGSEGV, &mine, NULL);
  sigaction(SIGSEGV, NULL, &seen);
  arm(NULL);
  mprotect(addr, page, PROT_READ);
  if (!sigsetjmp(escape, 1)) addr[0] = 1;
  printf("failed %d lost %ld windows %d handler %d faults %d", failed, lost, windows, seen.sa_sigaction == on_fault, faults);
  if (forking) printf(" forked %d stuck %d", atomic_load(&forked) > 0, stuck);
  printf("\n");
  if (argc > 2 && !strcmp(argv[2], "oneshot")) {
    struct sigaction one = {0}, after;
    faults = 0;
    one.sa_sigaction = once;
    one.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &one, NULL);
    if (!sigsetjmp(escape, 1)) addr[0] = 1;
    if (!sigsetjmp(escape, 1)) addr[0] = 1;
    sigaction(SIGSEGV, NULL, &after);
    printf("oneshot %d reset %d\n", faults, after.sa_handler == SIG_DFL && !(after.sa_flags & SA_SIGINFO));
    fflush(stdout);
    addr[0] = 1;
  }
  return 0;
}
"""

RETURN_42 = {"x86_64": bytes.fromhex("b82a000000c3"), "aarch64": bytes.fromhex("40058052c0035fd6")}


def noexec_folder():
    for folder in ("/run/lock", "/dev/shm", "/run/user/%d" % os.getuid()):
        try:
            if os.access(folder, os.W_OK) and os.statvfs(folder).f_flag & os.ST_NOEXEC:
                return folder
        except OSError:
            pass
    return None


@unittest.skipUnless(shutil.which("cc"), "needs cc")
class NoexecPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        cls.lib = cls.tmp / "libnoexec.so"
        (cls.tmp / "signals.c").write_text(SIGNALS)
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-fPIC", "-shared", "-pthread", "-DNOEXEC_TEST", "-o", str(cls.lib),
                        str(PRELOAD / "noexec.c"), str(PRELOAD / "fsync.c"), str(PRELOAD / "robust.c"), str(PRELOAD / "writewatch.c"), str(PRELOAD / "clockpause.c"), str(cls.tmp / "signals.c"), "-ldl"], check=True)
        source = cls.tmp / "program.c"
        source.write_text(PROGRAM)
        for name in ("FEX", "game"):
            subprocess.run(["cc", "-O2", "-o", str(cls.tmp / name), str(source)], check=True)
        image = cls.tmp / "image.c"
        image.write_text(IMAGE)
        subprocess.run(["cc", "-O2", "-o", str(cls.tmp / "wine"), str(image)], check=True)
        failures = cls.tmp / "failures.c"
        failures.write_text(FAILURES)
        cls.failures = cls.tmp / "failures.so"
        subprocess.run(["cc", "-Wall", "-Werror", "-shared", "-fPIC", "-o", str(cls.failures), str(failures), "-ldl"], check=True)
        failure_image = cls.tmp / "failure_image.c"
        failure_image.write_text(FAILURE_IMAGE)
        subprocess.run(["cc", "-Wall", "-Werror", "-o", str(cls.tmp / "failure_image"), str(failure_image), "-ldl"], check=True)
        writers = cls.tmp / "writers.c"
        writers.write_text(WRITERS)
        subprocess.run(["cc", "-O1", "-Wall", "-Werror", "-pthread", "-rdynamic", "-o", str(cls.tmp / "writers"), str(writers), "-ldl"], check=True)
        cls.target = Path(tempfile.mkdtemp(dir=noexec_folder())) / "Game.x86_64"
        cls.target.write_bytes(b"\x7fELF" + bytes(4092))
        cls.code = cls.target.parent / "game.exe"
        cls.code.write_bytes(RETURN_42.get(platform.machine(), b"").ljust(os.sysconf("SC_PAGE_SIZE"), b"\0"))

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)
        shutil.rmtree(cls.target.parent, ignore_errors=True)

    def run_as(self, name, preload=True, target=None, lines=3):
        env = dict(os.environ, LD_PRELOAD=str(self.lib)) if preload else {k: v for k, v in os.environ.items() if k != "LD_PRELOAD"}
        result = subprocess.run([str(self.tmp / name), str(target or self.target)], env=env, capture_output=True, text=True, check=True)
        return result.stdout.split("\n")[:lines]

    def test_failed_replacement_preserves_original_mappings_and_permissions(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 1 0 1")

    def test_failed_copy_protection_preserves_original_mappings(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", FAIL_COPY="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 0 0 1")

    def test_anonymous_memory_is_never_replaced(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code), "anonymous"], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 0 0 1")

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    def test_replacement_installs_executable_pages_without_final_mprotect(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertIn("preserved 0 0 tail 73 calls 1 0 1", result.stdout)
        self.assertEqual(result.stdout.splitlines()[-1], "execute 42")

    def writers(self, *args):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        return subprocess.run([str(self.tmp / "writers"), str(self.code), *args], env=env, capture_output=True, text=True, check=True, timeout=120).stdout.strip()

    def test_stores_from_other_threads_survive_the_replacement(self):
        self.assertEqual(self.writers(), "failed 0 lost 0 windows 3000 handler 1 faults 1")

    def test_a_handler_installed_before_the_first_copy_keeps_its_faults(self):
        self.assertEqual(self.writers("early"), "failed 0 lost 0 windows 3000 handler 1 faults 1")

    def test_a_one_shot_handler_that_registers_itself_again_runs_once_per_registration(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "writers"), str(self.code), "oneshot"], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout.splitlines()[-1], "oneshot 2 reset 1")
        self.assertEqual(result.returncode, -signal.SIGSEGV)

    def test_a_child_forked_during_a_replacement_is_not_left_waiting(self):
        self.assertEqual(self.writers("fork"), "failed 0 lost 0 windows 3000 handler 1 faults 1 forked 1 stuck 0")

    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_fex_maps_a_program_on_noexec_storage(self):
        self.assertEqual(self.run_as("FEX"), ["map 0", "protect 0", "read \x7f"])

    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_the_kernel_still_refuses_everyone_else(self):
        refused = self.run_as("FEX", preload=False)
        self.assertIn(refused[0], ("map 1", "map 13"))
        self.assertEqual(refused[1:], ["protect 13", "read -"])
        self.assertIn(self.run_as("game")[0], ("map 1", "map 13"))

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_private_image_pages_become_executable_copies(self):
        self.assertEqual(self.run_as("wine", target=self.code, lines=5), ["private 0 42", "hidden 0 42", "mixed 0 42", "past 13 7", "shared 13"])

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_image_pages_stay_refused_without_the_preload(self):
        self.assertEqual(self.run_as("wine", preload=False, target=self.code, lines=5),
                         ["private 13 -1", "hidden 13 -1", "mixed 13 -1", "past 13 7", "shared 13"])


EACCES_SHIM = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>

static int is_target_fd(int fd) {
  const char *env = getenv("DD_EACCES_INO");
  if (!env || !env[0] || fd < 0) return 0;
  struct stat st;
  if (fstat(fd, &st) != 0) return 0;
  return (unsigned long long)st.st_ino == strtoull(env, NULL, 10);
}

static int is_file_mapping(void *addr) {
  FILE *f = fopen("/proc/self/maps", "r");
  if (!f) return 0;
  char line[1024];
  uintptr_t target = (uintptr_t)addr;
  int hit = 0;
  while (fgets(line, sizeof line, f)) {
    unsigned long lo = 0, hi = 0, off = 0, ino = 0;
    char perms[8] = {0}, dev[16] = {0}, path[512] = {0};
    int n = sscanf(line, "%lx-%lx %7s %lx %15s %lu %511[^\n]", &lo, &hi, perms, &off, dev, &ino, path);
    if (n >= 6 && target >= lo && target < hi) {
      if (ino != 0 && path[0] == '/' && strncmp(path, "/memfd:", 7) != 0) hit = 1;
      break;
    }
  }
  fclose(f);
  return hit;
}

int mprotect(void *addr, size_t len, int prot) {
  int (*next)(void *, size_t, int) = dlsym(RTLD_NEXT, "mprotect");
  if ((prot & PROT_EXEC) && getenv("DD_FORCE_MPROTECT_EACCES") && is_file_mapping(addr)) {
    errno = EACCES;
    return -1;
  }
  return next(addr, len, prot);
}

void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off) {
  void *(*next)(void *, size_t, int, int, int, off_t) = dlsym(RTLD_NEXT, "mmap");
  if ((prot & PROT_EXEC) && !(flags & MAP_ANONYMOUS) && is_target_fd(fd)) {
    errno = EACCES;
    return MAP_FAILED;
  }
  return next(addr, len, prot, flags, fd, off);
}

void *mmap64(void *addr, size_t len, int prot, int flags, int fd, off64_t off) {
  void *(*next)(void *, size_t, int, int, int, off64_t) = dlsym(RTLD_NEXT, "mmap64");
  if ((prot & PROT_EXEC) && !(flags & MAP_ANONYMOUS) && is_target_fd(fd)) {
    errno = EACCES;
    return MAP_FAILED;
  }
  return next(addr, len, prot, flags, fd, off);
}
"""

SHARED_HARNESS = r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static int count_open_fds(void) {
  DIR *d = opendir("/proc/self/fd");
  if (!d) return -1;
  int n = 0;
  struct dirent *de;
  while ((de = readdir(d))) {
    if (de->d_name[0] != '.') n++;
  }
  closedir(d);
  return n - 1;
}

static int read_rollup(pid_t pid, long *pss_kib, long *shclean_kib, long *shdirty_kib, long *pdirty_kib) {
  char path[64], line[256];
  snprintf(path, sizeof path, "/proc/%d/smaps_rollup", (int)pid);
  FILE *f = fopen(path, "r");
  if (!f) return -1;
  *pss_kib = *shclean_kib = *shdirty_kib = *pdirty_kib = 0;
  while (fgets(line, sizeof line, f)) {
    long v = 0;
    if (sscanf(line, "Pss: %ld kB", &v) == 1) *pss_kib = v;
    else if (sscanf(line, "Shared_Clean: %ld kB", &v) == 1) *shclean_kib = v;
    else if (sscanf(line, "Shared_Dirty: %ld kB", &v) == 1) *shdirty_kib = v;
    else if (sscanf(line, "Private_Dirty: %ld kB", &v) == 1) *pdirty_kib = v;
  }
  fclose(f);
  return 0;
}

static int run_single(const char *path, int mode) {
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(path, O_RDONLY);
  if (fd < 0) return 2;
  struct stat st;
  if (fstat(fd, &st) != 0) return 3;
  size_t size = (size_t)((st.st_size + (off_t)page - 1) & ~((off_t)page - 1));
  int fds_before = count_open_fds();
  unsigned char *p = NULL;
  if (mode == 2) {
    p = mmap(NULL, size, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
    if (p == MAP_FAILED) {
      printf("err %d\n", errno);
      close(fd);
      return 0;
    }
  } else {
    int init_prot = mode == 1 ? (PROT_READ | PROT_WRITE) : PROT_READ;
    p = mmap(NULL, size, init_prot, MAP_PRIVATE, fd, 0);
    if (p == MAP_FAILED) return 4;
    if (mode == 1) {
#if defined(__x86_64__)
      unsigned char patch[6] = {0xb8, 88, 0, 0, 0, 0xc3};
      memcpy(p, patch, sizeof patch);
      __builtin___clear_cache((char *)p, (char *)p + sizeof patch);
#elif defined(__aarch64__)
      uint32_t patch[2] = {0x52800b00u, 0xd65f03c0u};
      memcpy(p, patch, sizeof patch);
      __builtin___clear_cache((char *)p, (char *)p + sizeof patch);
#endif
    }
    if (mprotect(p, size, PROT_READ | PROT_EXEC) != 0) {
      printf("err %d\n", errno);
      munmap(p, size);
      close(fd);
      return 0;
    }
  }
  int fds_after = count_open_fds();
  int rv = ((int (*)(void))p)();
  int rv_last = ((int (*)(void))(p + size - page))();
  printf("ok %d %d fd_delta %d\n", rv, rv_last, fds_after - fds_before);
  munmap(p, size);
  close(fd);
  return 0;
}

static int run_multi(const char *path, int nproc, int test_cow) {
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(path, O_RDONLY);
  if (fd < 0) return 2;
  struct stat st;
  if (fstat(fd, &st) != 0) return 3;
  size_t size = (size_t)((st.st_size + (off_t)page - 1) & ~((off_t)page - 1));
  close(fd);

  int ready_pipes[16][2];
  int go_pipes[16][2];
  int done_pipes[16][2];
  pid_t pids[16];
  if (nproc > 16) return 2;

  for (int i = 0; i < nproc; i++) {
    if (pipe(ready_pipes[i]) || pipe(go_pipes[i]) || pipe(done_pipes[i])) return 5;
    pid_t pid = fork();
    if (pid < 0) return 6;
    if (pid == 0) {
      for (int j = 0; j <= i; j++) {
        close(ready_pipes[j][0]);
        close(go_pipes[j][1]);
        close(done_pipes[j][0]);
      }
      int cfd = open(path, O_RDONLY);
      int fds_before = count_open_fds();
      unsigned char *p = mmap(NULL, size, PROT_READ, MAP_PRIVATE, cfd, 0);
      if (p == MAP_FAILED) _exit(10);
      if (mprotect(p, size, PROT_READ | PROT_EXEC) != 0) _exit(11);
      int fds_after = count_open_fds();
      if (fds_after != fds_before) _exit(12);
      close(cfd);

      volatile unsigned long sum = 0;
      for (size_t off = 0; off < size; off += page) {
        sum += p[off + 64];
      }
      int v0 = ((int (*)(void))p)();
      int v1 = ((int (*)(void))(p + size - page))();
      if (v0 != 42 || v1 != 42 || sum == 0) _exit(13);

      char ack = 'R';
      if (write(ready_pipes[i][1], &ack, 1) != 1) _exit(14);
      char cmd = 0;
      if (read(go_pipes[i][0], &cmd, 1) != 1) _exit(15);

      int after_v = v0;
      if (test_cow && i == 0) {
        if (mprotect(p, page, PROT_READ | PROT_WRITE) != 0) _exit(16);
        p[128] ^= 0xff;
#if defined(__x86_64__)
        unsigned char patch[6] = {0xb8, 99, 0, 0, 0, 0xc3};
        memcpy(p, patch, sizeof patch);
        __builtin___clear_cache((char *)p, (char *)p + sizeof patch);
#elif defined(__aarch64__)
        uint32_t patch[2] = {0x52800c60u, 0xd65f03c0u};
        memcpy(p, patch, sizeof patch);
        __builtin___clear_cache((char *)p, (char *)p + sizeof patch);
#endif
        if (mprotect(p, page, PROT_READ | PROT_EXEC) != 0) _exit(17);
        after_v = ((int (*)(void))p)();
      } else if (test_cow) {
        after_v = ((int (*)(void))p)();
        if (p[128] == (unsigned char)(0x5au ^ 0xff)) _exit(18);
      }
      unsigned char res = (unsigned char)after_v;
      if (write(done_pipes[i][1], &res, 1) != 1) _exit(19);
      _exit(0);
    }
    pids[i] = pid;
    close(ready_pipes[i][1]);
    close(go_pipes[i][0]);
    close(done_pipes[i][1]);
  }

  for (int i = 0; i < nproc; i++) {
    char ack = 0;
    if (read(ready_pipes[i][0], &ack, 1) != 1 || ack != 'R') return 20;
  }

  long total_pss = 0, total_shclean = 0, total_shdirty = 0, total_pdirty = 0;
  for (int i = 0; i < nproc; i++) {
    long pss = 0, shc = 0, shd = 0, pd = 0;
    if (read_rollup(pids[i], &pss, &shc, &shd, &pd) != 0) return 21;
    total_pss += pss;
    total_shclean += shc;
    total_shdirty += shd;
    total_pdirty += pd;
  }

  char go = 'G';
  // Trigger child 0's COW write first, wait for it, then verify children 1..N-1.
  if (write(go_pipes[0][1], &go, 1) != 1) return 22;
  unsigned char r0 = 0;
  if (read(done_pipes[0][0], &r0, 1) != 1) return 23;
  int cow_ok = (!test_cow || r0 == 99);
  for (int i = 1; i < nproc; i++) {
    if (write(go_pipes[i][1], &go, 1) != 1) return 24;
    unsigned char ri = 0;
    if (read(done_pipes[i][0], &ri, 1) != 1) return 25;
    if (ri != 42) cow_ok = 0;
  }

  for (int i = 0; i < nproc; i++) {
    int status = 0;
    waitpid(pids[i], &status, 0);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return 30 + WEXITSTATUS(status);
    close(ready_pipes[i][0]);
    close(go_pipes[i][1]);
    close(done_pipes[i][0]);
  }
  printf("pss %ld shclean %ld shdirty %ld pdirty %ld cow %d\n", total_pss, total_shclean, total_shdirty, total_pdirty, cow_ok);
  return 0;
}

static int run_mmap_flags(const char *path, int map_flags, size_t extra_pages) {
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(path, O_RDONLY);
  if (fd < 0) return 2;
  struct stat st;
  if (fstat(fd, &st) != 0) return 3;
  size_t size = (size_t)((st.st_size + (off_t)page - 1) & ~((off_t)page - 1)) + extra_pages * page;
  void *p = mmap(NULL, size, PROT_READ | PROT_EXEC, map_flags, fd, 0);
  if (p == MAP_FAILED) {
    printf("err %d\n", errno);
    close(fd);
    return 0;
  }
  printf("ok %d\n", ((int (*)(void))p)());
  munmap(p, size);
  close(fd);
  return 0;
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  if (!strcmp(argv[1], "multi")) return run_multi(argv[2], atoi(argv[3]), argc > 4 ? atoi(argv[4]) : 0);
  if (!strcmp(argv[1], "single")) return run_single(argv[2], 0);
  if (!strcmp(argv[1], "dirty")) return run_single(argv[2], 1);
  if (!strcmp(argv[1], "mmap")) return run_single(argv[2], 2);
  if (!strcmp(argv[1], "mmap_shared_validate")) return run_mmap_flags(argv[2], 0x03, 0);
  if (!strcmp(argv[1], "mmap_past_eof")) return run_mmap_flags(argv[2], MAP_PRIVATE, 2);
  return 2;
}
"""


def make_code_image(path, pages, ret_val):
    page_size = os.sysconf("SC_PAGE_SIZE")
    arch = platform.machine()
    if arch == "x86_64":
        stub = bytes([0xb8, ret_val & 0xff, 0, 0, 0, 0xc3])
    elif arch == "aarch64":
        insn = 0x52800000 | ((ret_val & 0xffff) << 5)
        stub = insn.to_bytes(4, "little") + (0xd65f03c0).to_bytes(4, "little")
    else:
        raise unittest.SkipTest("needs x86_64 or aarch64")
    with open(path, "wb") as f:
        for i in range(pages):
            block = bytearray(page_size)
            block[:len(stub)] = stub
            block[64] = (i & 0xfe) | 1
            block[128] = 0x5a
            f.write(block)


@unittest.skipUnless(shutil.which("cc") and platform.machine() in RETURN_42, "needs cc on x86_64/aarch64")
class NoexecSharedMemfdCacheTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        cls.lib = cls.tmp / "libnoexec.so"
        (cls.tmp / "signals.c").write_text(SIGNALS)
        subprocess.run(
            ["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-fPIC", "-shared", "-pthread", "-DNOEXEC_TEST",
             "-o", str(cls.lib),
             str(PRELOAD / "noexec.c"), str(PRELOAD / "fsync.c"), str(PRELOAD / "robust.c"),
             str(PRELOAD / "writewatch.c"), str(PRELOAD / "clockpause.c"), str(cls.tmp / "signals.c"), "-ldl"],
            check=True,
        )
        cls.daemon = cls.tmp / "droiddeck-noexec-cache"
        subprocess.run(
            ["cc", "-O2", "-Wall", "-Wextra", "-Werror", "-o", str(cls.daemon),
             str(PRELOAD.parent / "noexec-cache/noexec_cache.c")],
            check=True,
        )
        shim_src = cls.tmp / "eacces_shim.c"
        shim_src.write_text(EACCES_SHIM)
        cls.shim = cls.tmp / "eacces_shim.so"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-shared", "-fPIC", "-o", str(cls.shim), str(shim_src), "-ldl"],
                       check=True)
        harness_src = cls.tmp / "shared_harness.c"
        harness_src.write_text(SHARED_HARNESS)
        cls.harness = cls.tmp / "shared_harness"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-o", str(cls.harness), str(harness_src)], check=True)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def start_daemon(self, sock_spec, extra_args=()):
        proc = subprocess.Popen([str(self.daemon), *extra_args, sock_spec])
        self.addCleanup(self.stop_daemon, proc)
        if not sock_spec.startswith("@"):
            for _ in range(100):
                if os.path.exists(sock_spec):
                    break
                import time
                time.sleep(0.01)
            self.assertTrue(os.path.exists(sock_spec), "cache daemon did not create socket")
        else:
            import time
            time.sleep(0.05)
        return proc

    @staticmethod
    def stop_daemon(proc):
        if proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait()

    def base_env(self, sock=None, force_mprotect=True, eacces_ino=None, skip_st_noexec=False):
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DROIDDECK_NOEXEC_CACHE_SOCK")}
        env["LD_PRELOAD"] = f"{self.lib}:{self.shim}"
        if force_mprotect:
            env["DD_FORCE_MPROTECT_EACCES"] = "1"
        if eacces_ino is not None:
            env["DD_EACCES_INO"] = str(eacces_ino)
        if skip_st_noexec:
            env["DD_NOEXEC_TEST_SKIP_ST_NOEXEC"] = "1"
        if sock is not None:
            env["DROIDDECK_NOEXEC_CACHE_SOCK"] = sock
        return env

    def test_shared_memfd_cache_reduces_8_process_pss_and_preserves_cow_isolation(self):
        img = self.tmp / "big_image.dll"
        make_code_image(img, pages=1024, ret_val=42)  # 4 MiB image
        sock = str(self.tmp / "cache.sock")
        daemon = self.start_daemon(sock)

        # Uncached baseline (8 children, each creates its own 4 MiB private memfd).
        base = subprocess.run(
            [str(self.harness), "multi", str(img), "8", "1"],
            env=self.base_env(sock=None),
            capture_output=True, text=True, check=True, timeout=30,
        ).stdout.strip().split()
        base_pss, base_shc, base_shd, base_pd, base_cow = (
            int(base[1]), int(base[3]), int(base[5]), int(base[7]), int(base[9])
        )
        self.assertEqual(base_cow, 1)

        # Cached run (8 children share 1 sealed 4 MiB memfd via SCM_RIGHTS).
        cached = subprocess.run(
            [str(self.harness), "multi", str(img), "8", "1"],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True, timeout=30,
        ).stdout.strip().split()
        cached_pss, cached_shc, cached_shd, cached_pd, cached_cow = (
            int(cached[1]), int(cached[3]), int(cached[5]), int(cached[7]), int(cached[9])
        )
        self.assertEqual(cached_cow, 1)

        # 8x 4 MiB uncached (~32 MiB) vs 1x 4 MiB shared (~4 MiB) -> massive PSS drop and shared shmem pages.
        self.assertGreater(base_pss, 28000)
        self.assertLess(cached_pss, base_pss // 4, f"expected >=4x PSS drop: base={base_pss} KiB, cached={cached_pss} KiB")
        self.assertGreater(cached_shc + cached_shd, 28000,
                           f"expected shared pages across 8 procs, got shclean={cached_shc} shdirty={cached_shd} KiB")
        self.assertLess(cached_pd, base_pd // 4, f"expected private dirty drop: base={base_pd} KiB, cached={cached_pd} KiB")

        # Daemon should hold only listen + stdio + 1 cached memfd (no leaked client FDs).
        daemon_fds = len(os.listdir(f"/proc/{daemon.pid}/fd"))
        self.assertLessEqual(daemon_fds, 8)

    def test_file_mutation_invalidates_cache_and_dirty_private_pages_are_preserved(self):
        img = self.tmp / "mutable.dll"
        make_code_image(img, pages=8, ret_val=42)
        sock = str(self.tmp / "mut.sock")
        self.start_daemon(sock)

        out1 = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out1, "ok 42 42 fd_delta 0")

        # Pre-dirty private mapping (simulating PE relocations) must NOT be overwritten by cached bytes.
        out_dirty = subprocess.run(
            [str(self.harness), "dirty", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_dirty, "ok 88 42 fd_delta 0")

        # In-place overwrite with same size + bumped mtime must invalidate cache key.
        st_before = img.stat()
        make_code_image(img, pages=8, ret_val=77)
        os.utime(img, ns=(st_before.st_atime_ns, st_before.st_mtime_ns + 1_000_000))
        out2 = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out2, "ok 77 77 fd_delta 0")

        # Atomic replacement (new inode) must also serve fresh bytes.
        tmp_new = self.tmp / "mutable.dll.new"
        make_code_image(tmp_new, pages=10, ret_val=55)
        os.replace(tmp_new, img)
        out3 = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out3, "ok 55 55 fd_delta 0")

    def test_abstract_socket_direct_mmap_and_lru_eviction(self):
        sock = f"@dd-noexec-test-{os.getpid()}"
        daemon = self.start_daemon(sock, extra_args=("--max-entries", "2", "--max-bytes", str(128 * 1024)))

        imgs = []
        for idx, val in enumerate((11, 22, 33, 44)):
            p = self.tmp / f"mod_{idx}.dll"
            make_code_image(p, pages=4, ret_val=val)
            imgs.append((p, val))

        # Without ST_NOEXEC (and without test bypass), direct mmap must keep EACCES.
        p0, _ = imgs[0]
        out_no_st = subprocess.run(
            [str(self.harness), "mmap", str(p0)],
            env=self.base_env(sock=sock, force_mprotect=False, eacces_ino=p0.stat().st_ino, skip_st_noexec=False),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_no_st, "err 13")

        for p, val in imgs:
            ino = p.stat().st_ino
            out = subprocess.run(
                [str(self.harness), "mmap", str(p)],
                env=self.base_env(sock=sock, force_mprotect=False, eacces_ino=ino, skip_st_noexec=True),
                capture_output=True, text=True, check=True,
            ).stdout.strip()
            self.assertEqual(out, f"ok {val} {val} fd_delta 0")

        # Eviction must keep daemon FD count bounded to <= 2 cached memfds + listen + stdio.
        daemon_fds = len(os.listdir(f"/proc/{daemon.pid}/fd"))
        self.assertLessEqual(daemon_fds, 8)

    def test_abstract_socket_8_process_pss_and_hardening_rejections(self):
        import socket as pysock
        import struct
        import time

        # 1. Abstract socket (@dd-noexec-*) achieves full 8-process PSS sharing.
        img = self.tmp / "abstract_4m.dll"
        make_code_image(img, pages=1024, ret_val=42)
        sock = f"@dd-noexec-pss-{os.getpid()}"
        self.start_daemon(sock)
        cached = subprocess.run(
            [str(self.harness), "multi", str(img), "8", "1"],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True, timeout=30,
        ).stdout.strip().split()
        cached_pss, cached_shc, cached_shd, cached_cow = int(cached[1]), int(cached[3]), int(cached[5]), int(cached[9])
        self.assertEqual(cached_cow, 1)
        self.assertLess(cached_pss, 9000)
        self.assertGreater(cached_shc + cached_shd, 28000)

        # 2. MAP_SHARED_VALIDATE (0x03) must NOT be intercepted by dd_noexec_mmap_cached.
        small = self.tmp / "small.dll"
        make_code_image(small, pages=2, ret_val=42)
        ino = small.stat().st_ino
        out_sv = subprocess.run(
            [str(self.harness), "mmap_shared_validate", str(small)],
            env=self.base_env(sock=sock, force_mprotect=False, eacces_ino=ino, skip_st_noexec=True),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_sv, "err 13")

        # 3. Past-EOF mapping (file_size + 2 pages) must be rejected by both client & daemon.
        out_eof = subprocess.run(
            [str(self.harness), "mmap_past_eof", str(small)],
            env=self.base_env(sock=sock, force_mprotect=False, eacces_ino=ino, skip_st_noexec=True),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_eof, "err 13")

        # Direct daemon protocol probe: past-EOF length returns EINVAL (22) with no memfd.
        st = small.stat()
        page_size = os.sysconf("SC_PAGE_SIZE")
        req = struct.pack(
            "<IIQQQqqQQ",
            0x4345584e, 1, st.st_dev, st.st_ino, st.st_size,
            st.st_mtime_ns // 1_000_000_000, st.st_mtime_ns % 1_000_000_000,
            0, st.st_size + page_size,
        )
        with pysock.socket(pysock.AF_UNIX, pysock.SOCK_STREAM) as cli, open(small, "rb") as f:
            cli.connect("\0" + sock[1:])
            cli.sendmsg([req], [(pysock.SOL_SOCKET, pysock.SCM_RIGHTS, struct.pack("i", f.fileno()))])
            data, anc, _, _ = cli.recvmsg(64, 64)
        magic, status, length = struct.unpack("<IIQ", data)
        self.assertEqual(magic, 0x4345584e)
        self.assertEqual(status, 22)  # EINVAL
        self.assertEqual(length, 0)
        self.assertEqual(anc, [])

        # 4. Trickle-DoS client sending 1 byte per 80ms is dropped within total deadline (~200ms).
        t0 = time.monotonic()
        with pysock.socket(pysock.AF_UNIX, pysock.SOCK_STREAM) as trickle:
            trickle.connect("\0" + sock[1:])
            trickle.settimeout(1.0)
            for b in req[:10]:
                try:
                    trickle.sendall(bytes([b]))
                except OSError:
                    break
                time.sleep(0.08)
        self.assertLess(time.monotonic() - t0, 1.0)
        # Daemon remains immediately responsive after dropping trickle client.
        out_ok = subprocess.run(
            [str(self.harness), "single", str(small)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True, timeout=5,
        ).stdout.strip()
        self.assertEqual(out_ok, "ok 42 42 fd_delta 0")

        # 5. Daemon refuses to unlink non-socket files or symlinks.
        regular = self.tmp / "do-not-unlink.txt"
        regular.write_text("keep-me")
        res_file = subprocess.run([str(self.daemon), str(regular)], capture_output=True)
        self.assertNotEqual(res_file.returncode, 0)
        self.assertEqual(regular.read_text(), "keep-me")
        symlink = self.tmp / "do-not-unlink.link"
        os.symlink(regular, symlink)
        res_link = subprocess.run([str(self.daemon), str(symlink)], capture_output=True)
        self.assertNotEqual(res_link.returncode, 0)
        self.assertTrue(symlink.is_symlink())

        # 6. Strict parse_u64 rejects negative and invalid numeric CLI flags.
        for bad_args in (
            ("--max-bytes", "-1"),
            ("--max-entries", "-5"),
            ("--max-entry-bytes", "abc"),
            ("--parent-pid", "-1"),
            ("--parent-pid", "0"),
        ):
            res = subprocess.run([str(self.daemon), *bad_args, f"@dd-bad-{os.getpid()}"], capture_output=True)
            self.assertEqual(res.returncode, 2, f"expected exit 2 for {bad_args}, got {res.returncode}")

    def test_fallback_when_socket_absent_killed_or_stalled(self):
        import socket as pysock
        import threading
        import time

        img = self.tmp / "fallback.dll"
        make_code_image(img, pages=4, ret_val=42)

        # 1. Missing socket path falls back cleanly to per-process memfd.
        out_missing = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=str(self.tmp / "does-not-exist.sock")),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_missing, "ok 42 42 fd_delta 0")

        # 2. Daemon killed cleanly unlinks socket and clients fall back cleanly.
        sock = str(self.tmp / "killed.sock")
        daemon = self.start_daemon(sock)
        out_live = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_live, "ok 42 42 fd_delta 0")
        self.stop_daemon(daemon)
        self.assertFalse(os.path.exists(sock))
        out_after = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=sock),
            capture_output=True, text=True, check=True,
        ).stdout.strip()
        self.assertEqual(out_after, "ok 42 42 fd_delta 0")

        # 3. Stalled daemon that accepts and never responds times out quickly (~200ms) and falls back.
        stalled_sock = str(self.tmp / "stalled.sock")
        srv = pysock.socket(pysock.AF_UNIX, pysock.SOCK_STREAM)
        srv.bind(stalled_sock)
        srv.listen(4)
        self.addCleanup(srv.close)
        accepted = []

        def stall_accept():
            try:
                conn, _ = srv.accept()
                accepted.append(conn)
                time.sleep(1.0)
            except OSError:
                pass

        t = threading.Thread(target=stall_accept, daemon=True)
        t.start()
        t0 = time.monotonic()
        out_stalled = subprocess.run(
            [str(self.harness), "single", str(img)],
            env=self.base_env(sock=stalled_sock),
            capture_output=True, text=True, check=True, timeout=5,
        ).stdout.strip()
        elapsed = time.monotonic() - t0
        for c in accepted:
            c.close()
        self.assertEqual(out_stalled, "ok 42 42 fd_delta 0")
        self.assertLess(elapsed, 2.0)


if __name__ == "__main__":
    unittest.main()
