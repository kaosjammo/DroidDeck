#!/usr/bin/env bash
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../../.." && pwd)
dll=${1:-"${HEX_DLL:-$repo/../hex/target/hex-dll/hex.dll}"}
out=${2:-"$repo/app/build/packs"}

[[ -f "$dll" ]] || { echo "hex.dll not found at $dll" >&2; exit 1; }

python3 - "$dll" <<'PY'
import struct, sys
from pathlib import Path

data = Path(sys.argv[1]).read_bytes()
if len(data) < 0x40 or data[:2] != b"MZ":
    sys.exit("invalid hex.dll: missing MZ header")
pe, = struct.unpack_from("<I", data, 0x3C)
if data[pe:pe + 4] != b"PE\0\0":
    sys.exit("invalid hex.dll: missing PE signature")
machine, sections = struct.unpack_from("<HH", data, pe + 4)
opt_size, chars = struct.unpack_from("<HH", data, pe + 20)
opt = pe + 24
magic, = struct.unpack_from("<H", data, opt)
if machine != 0x8664 or magic != 0x20B or not (chars & 0x2000):
    sys.exit(f"invalid hex.dll: expected AMD64 PE32+ DLL, got machine={machine:#x} magic={magic:#x}")
dirs, = struct.unpack_from("<I", data, opt + 108)
if dirs <= 10:
    sys.exit("invalid hex.dll: missing LoadConfig directory")
lc_rva, lc_size = struct.unpack_from("<II", data, opt + 112 + 10 * 8)
if not lc_rva or lc_size < 0xD0:
    sys.exit("invalid hex.dll: short LoadConfig directory")
sec_off = opt + opt_size
chpe = 0
for i in range(sections):
    va, raw_sz, raw_off = struct.unpack_from("<III", data, sec_off + i * 40 + 12)
    if va <= lc_rva and lc_rva + 0xD0 <= va + raw_sz:
        chpe, = struct.unpack_from("<Q", data, raw_off + (lc_rva - va) + 0xC8)
        break
if not chpe:
    sys.exit("invalid hex.dll: missing CHPE v2 metadata pointer")
PY

mkdir -p "$out"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

install -m 644 "$dll" "$work/hex.dll"
sha256=$(sha256sum "$work/hex.dll" | awk '{print $1}')
printf '%s\n' "$sha256" > "$work/hex.dll.sha256"
hex_repo=$(cd "$(dirname "$dll")/../.." && pwd)
version=$(git -C "$hex_repo" rev-parse --short=12 HEAD 2>/dev/null || echo "local")
printf '%s\n' "$version" > "$work/version"

python3 -I - "$work" "$work/hex.tar" <<'PY'
import os, sys, tarfile
src, dest = sys.argv[1], sys.argv[2]
with tarfile.open(dest, "w", format=tarfile.USTAR_FORMAT) as tar:
    for name in ("hex.dll", "hex.dll.sha256", "version"):
        path = os.path.join(src, name)
        info = tar.gettarinfo(path, arcname=name)
        info.mtime, info.uid, info.gid, info.uname, info.gname = 0, 0, 0, "", ""
        info.mode = 0o644
        with open(path, "rb") as f:
            tar.addfile(info, f)
PY

zstd -q -19 -f "$work/hex.tar" -o "$out/hex.tar.zst"
pack_sha=$(sha256sum "$out/hex.tar.zst" | awk '{print $1}')
pack_size=$(wc -c < "$out/hex.tar.zst" | tr -d ' ')
echo "hex $pack_sha $pack_size (dll=$sha256 version=$version)"
