#ifndef DROIDDECK_NOEXEC_CACHE_H
#define DROIDDECK_NOEXEC_CACHE_H

#include <fcntl.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>

#define DD_NOEXEC_CACHE_ENV "DROIDDECK_NOEXEC_CACHE_SOCK"
#define DD_NOEXEC_MAGIC 0x4345584eu
#define DD_NOEXEC_VERSION 1u
#define DD_NOEXEC_TIMEOUT_MS 200
#define DD_NOEXEC_DEFAULT_MAX_BYTES (256ull * 1024ull * 1024ull)
#define DD_NOEXEC_DEFAULT_MAX_ENTRIES 512u
#define DD_NOEXEC_DEFAULT_MAX_ENTRY_BYTES (64ull * 1024ull * 1024ull)

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001u
#endif
#ifndef MFD_ALLOW_SEALING
#define MFD_ALLOW_SEALING 0x0002u
#endif
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#endif
#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
#endif
#ifndef F_SEAL_SEAL
#define F_SEAL_SEAL 0x0001
#endif
#ifndef F_SEAL_SHRINK
#define F_SEAL_SHRINK 0x0002
#endif
#ifndef F_SEAL_GROW
#define F_SEAL_GROW 0x0004
#endif
#ifndef F_SEAL_WRITE
#define F_SEAL_WRITE 0x0008
#endif

#define DD_NOEXEC_REQUIRED_SEALS (F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_WRITE | F_SEAL_SEAL)

struct dd_noexec_req {
  uint32_t magic;
  uint32_t version;
  uint64_t dev;
  uint64_t ino;
  uint64_t file_size;
  int64_t mtime_sec;
  int64_t mtime_nsec;
  uint64_t offset;
  uint64_t length;
};

struct dd_noexec_resp {
  uint32_t magic;
  uint32_t status;
  uint64_t length;
};

static inline int dd_noexec_fill_addr(const char *spec, struct sockaddr_un *addr, socklen_t *out_len) {
  if (!spec || !spec[0] || !addr || !out_len) return -1;
  memset(addr, 0, sizeof *addr);
  addr->sun_family = AF_UNIX;
  if (spec[0] == '@') {
    size_t n = strlen(spec + 1);
    if (n == 0 || n > sizeof addr->sun_path - 1) return -1;
    addr->sun_path[0] = '\0';
    memcpy(addr->sun_path + 1, spec + 1, n);
    *out_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n);
    return 0;
  }
  size_t n = strlen(spec);
  if (n >= sizeof addr->sun_path) return -1;
  memcpy(addr->sun_path, spec, n + 1);
  *out_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + n + 1);
  return 0;
}

static inline int dd_noexec_bounds_ok(uint64_t file_size, uint64_t offset, uint64_t length, uint64_t page_size) {
  if (page_size == 0 || (page_size & (page_size - 1u)) != 0) return 0;
  if (file_size == 0 || length == 0) return 0;
  if ((offset & (page_size - 1u)) != 0 || (length & (page_size - 1u)) != 0) return 0;
  if (file_size > UINT64_MAX - (page_size - 1u)) return 0;
  uint64_t aligned_file = (file_size + (page_size - 1u)) & ~(page_size - 1u);
  if (offset >= file_size || length > aligned_file - offset) return 0;
  if (length > (uint64_t)INT64_MAX || offset > (uint64_t)INT64_MAX - length) return 0;
  return 1;
}

#endif
