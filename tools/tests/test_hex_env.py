import hashlib
import os
import runpy
import struct
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
OVERLAY = ROOT / "tools/linuxfs/overlay/usr/local/bin"
HEX_ENV = runpy.run_path(str(OVERLAY / "droiddeck-hex-env"))
PE = runpy.run_path(str(OVERLAY / "droiddeck-wine-pe"))


def make_pe(machine, *, arm64ec=False):
    buf = bytearray(0x400)
    buf[0:2] = b"MZ"
    pe_off = 0x80
    struct.pack_into("<I", buf, 0x3C, pe_off)
    buf[pe_off : pe_off + 4] = b"PE\x00\x00"
    is_pe64 = machine == 0x8664
    opt_size = 0xF0 if is_pe64 else 0xE0
    # COFF header: Machine, NumberOfSections=1, SizeOfOptionalHeader
    struct.pack_into("<HHIIIHH", buf, pe_off + 4, machine, 1, 0, 0, 0, opt_size, 0x2002)
    opt_off = pe_off + 24
    if is_pe64:
        struct.pack_into("<H", buf, opt_off, 0x20B)
        struct.pack_into("<I", buf, opt_off + 108, 16)
        if arm64ec:
            # LoadConfig data directory (index 10): RVA=0x1000, Size=0x140
            struct.pack_into("<II", buf, opt_off + 112 + 10 * 8, 0x1000, 0x140)
    else:
        struct.pack_into("<H", buf, opt_off, 0x10B)
        struct.pack_into("<I", buf, opt_off + 92, 16)
    sec_off = opt_off + opt_size
    buf[sec_off : sec_off + 8] = b".rdata\x00\x00"
    # VirtualSize, VirtualAddress=0x1000, SizeOfRawData=0x200, PointerToRawData=0x200
    struct.pack_into("<IIII", buf, sec_off + 8, 0x200, 0x1000, 0x200, 0x200)
    if arm64ec:
        # LoadConfig at file offset 0x200: Size=0x140, CHPEMetadataPointer at +0xC8
        struct.pack_into("<I", buf, 0x200, 0x140)
        struct.pack_into("<Q", buf, 0x200 + 0xC8, 0x180002000)
    return bytes(buf)


def write_staged_hex(directory, *, arm64ec=True, bad_checksum=False):
    directory = Path(directory)
    directory.mkdir(parents=True, exist_ok=True)
    data = make_pe(0x8664, arm64ec=arm64ec)
    dll = directory / "hex.dll"
    dll.write_bytes(data)
    digest = hashlib.sha256(data).hexdigest()
    if bad_checksum:
        digest = "0" * 64
    (directory / "hex.dll.sha256").write_text(digest + "\n", encoding="ascii")
    return dll, digest


SAMPLE_SYSTEM_REG = (
    "WINE REGISTRY Version 2\n"
    ";; All keys relative to \\\\Machine\n\n"
    "[Software\\\\Microsoft\\\\Wow64\\\\amd64] 1700000000\n"
    "@=\"libarm64ecfex.dll\"\n\n"
    "[Software\\\\Other\\\\Keep] 1700000000\n"
    "\"Value\"=\"preserved\"\n"
)


class HexEnvTest(unittest.TestCase):
    def test_existing_prefix_hex_and_reversible_fex_restore(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hex_dir = root / "hex-pack"
            _, digest = write_staged_hex(hex_dir)
            prefix_a = root / "compat/100"
            prefix_b = root / "compat/200"
            for p in (prefix_a, prefix_b):
                (p / "pfx/drive_c/windows/system32").mkdir(parents=True)
                (p / "pfx/system.reg").write_text(SAMPLE_SYSTEM_REG, encoding="utf-8")
            game_exe = root / "openttd.exe"
            game_exe.write_bytes(make_pe(0x8664))

            base_env = {
                "DROIDDECK_TRANSLATOR": "hex",
                "FEX_TSOENABLED": "1",
                "FEX_MULTIBLOCK": "1",
                "STEAM_COMPAT_DATA_PATH": str(prefix_a),
                "DXVK_HUD": "fps",
            }
            out = HEX_ENV["prepare"](
                str(prefix_a),
                ["/proton", "waitforexitandrun", str(game_exe)],
                base_env,
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(out["HODLL64"], "hex.dll")
            self.assertEqual(out["HEX_ENGINE"], "v2")
            self.assertEqual(out["HEX_CACHE"], "1")
            self.assertEqual(out["HEX_CODE_CACHE_MB"], "64")
            self.assertEqual(out["DXVK_HUD"], "fps")
            self.assertFalse(any(k.startswith("FEX_") for k in out))
            self.assertTrue((prefix_a / "pfx/drive_c/windows/system32/hex.dll").is_file())
            self.assertEqual(
                HEX_ENV["sha256_file"](prefix_a / "pfx/drive_c/windows/system32/hex.dll"),
                digest,
            )
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix_a / "pfx/system.reg"), "hex.dll")
            self.assertTrue((prefix_a / "pfx" / HEX_ENV["HEX_CACHE_REL"]).is_dir())
            self.assertTrue((prefix_a / "pfx" / HEX_ENV["HEX_MARKER"]).is_file())
            self.assertIn('"Value"="preserved"', (prefix_a / "pfx/system.reg").read_text(encoding="utf-8"))
            # Other game's prefix stays untouched.
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix_b / "pfx/system.reg"), "libarm64ecfex.dll")
            self.assertFalse((prefix_b / "pfx/drive_c/windows/system32/hex.dll").exists())

            # Switch back to FEX: registry and env restore cleanly without losing other keys.
            fex_env = {
                "DROIDDECK_TRANSLATOR": "fex",
                "HODLL64": "hex.dll",
                "FEX_TSOENABLED": "1",
                "STEAM_COMPAT_DATA_PATH": str(prefix_a),
            }
            restored = HEX_ENV["prepare"](
                str(prefix_a),
                ["/proton", "waitforexitandrun", str(game_exe)],
                fex_env,
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertNotIn("HODLL64", restored)
            self.assertEqual(restored["FEX_TSOENABLED"], "1")
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix_a / "pfx/system.reg"), "libarm64ecfex.dll")
            self.assertFalse((prefix_a / "pfx" / HEX_ENV["HEX_MARKER"]).exists())
            self.assertIn('"Value"="preserved"', (prefix_a / "pfx/system.reg").read_text(encoding="utf-8"))

    def test_fresh_prefix_bootstraps_via_reg_exe(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hex_dir = root / "hex-pack"
            write_staged_hex(hex_dir)
            prefix = root / "compat/fresh"
            game_exe = root / "game64.exe"
            game_exe.write_bytes(make_pe(0x8664))
            fake_proton = root / "proton"
            fake_proton.write_text(
                "#!/bin/sh\n"
                "set -e\n"
                "mkdir -p \"$STEAM_COMPAT_DATA_PATH/pfx/drive_c/windows/system32\"\n"
                "cat > \"$STEAM_COMPAT_DATA_PATH/pfx/system.reg\" <<'EOF'\n"
                "WINE REGISTRY Version 2\n\n"
                "[Software\\\\Microsoft\\\\Wow64\\\\amd64] 1700000000\n"
                "@=\"libarm64ecfex.dll\"\n"
                "EOF\n",
                encoding="utf-8",
            )
            fake_proton.chmod(0o755)

            out = HEX_ENV["prepare"](
                str(prefix),
                [str(fake_proton), "waitforexitandrun", str(game_exe)],
                {"DROIDDECK_TRANSLATOR": "hex", "STEAM_COMPAT_DATA_PATH": str(prefix)},
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(out["HODLL64"], "hex.dll")
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix / "pfx/system.reg"), "hex.dll")
            self.assertTrue((prefix / "pfx/drive_c/windows/system32/hex.dll").is_file())

    def test_rejects_32bit_exe_and_recovers_on_fex(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hex_dir = root / "hex-pack"
            write_staged_hex(hex_dir)
            prefix = root / "compat/32bit"
            (prefix / "pfx/drive_c/windows/system32").mkdir(parents=True)
            (prefix / "pfx/system.reg").write_text(SAMPLE_SYSTEM_REG, encoding="utf-8")
            exe32 = root / "game32.exe"
            exe32.write_bytes(make_pe(0x14C))

            with self.assertRaises(HEX_ENV["HexLaunchError"]) as ctx:
                HEX_ENV["prepare"](
                    str(prefix),
                    ["/proton", "waitforexitandrun", str(exe32)],
                    {"DROIDDECK_TRANSLATOR": "hex", "STEAM_COMPAT_DATA_PATH": str(prefix)},
                    pe=PE,
                    lock_fn=lambda _: None,
                    settled_fn=lambda _: True,
                    resolve_exe=lambda p: p,
                    hex_dir=str(hex_dir),
                )
            self.assertIn("32-bit", str(ctx.exception))
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix / "pfx/system.reg"), "libarm64ecfex.dll")

            # Recovery with FEX succeeds cleanly.
            recovered = HEX_ENV["prepare"](
                str(prefix),
                ["/proton", "waitforexitandrun", str(exe32)],
                {"DROIDDECK_TRANSLATOR": "fex", "STEAM_COMPAT_DATA_PATH": str(prefix)},
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(recovered["DROIDDECK_TRANSLATOR"], "fex")

    def test_fails_closed_on_missing_corrupt_checksum_or_unsettled_registry(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            prefix = root / "compat/1"
            (prefix / "pfx/drive_c/windows/system32").mkdir(parents=True)
            (prefix / "pfx/system.reg").write_text(SAMPLE_SYSTEM_REG, encoding="utf-8")
            game_exe = root / "game64.exe"
            game_exe.write_bytes(make_pe(0x8664))
            env = {"DROIDDECK_TRANSLATOR": "hex", "STEAM_COMPAT_DATA_PATH": str(prefix)}

            # Missing hex.dll
            with self.assertRaises(HEX_ENV["HexLaunchError"]):
                HEX_ENV["prepare"](
                    str(prefix), ["/proton", "waitforexitandrun", str(game_exe)], env,
                    pe=PE, lock_fn=lambda _: None, settled_fn=lambda _: True,
                    resolve_exe=lambda p: p, hex_dir=str(root / "missing"),
                )

            # Plain AMD64 DLL without CHPE metadata
            bad_chpe = root / "bad-chpe"
            write_staged_hex(bad_chpe, arm64ec=False)
            with self.assertRaises(HEX_ENV["HexLaunchError"]):
                HEX_ENV["prepare"](
                    str(prefix), ["/proton", "waitforexitandrun", str(game_exe)], env,
                    pe=PE, lock_fn=lambda _: None, settled_fn=lambda _: True,
                    resolve_exe=lambda p: p, hex_dir=str(bad_chpe),
                )

            # Checksum mismatch
            bad_sha = root / "bad-sha"
            write_staged_hex(bad_sha, bad_checksum=True)
            with self.assertRaises(HEX_ENV["HexLaunchError"]):
                HEX_ENV["prepare"](
                    str(prefix), ["/proton", "waitforexitandrun", str(game_exe)], env,
                    pe=PE, lock_fn=lambda _: None, settled_fn=lambda _: True,
                    resolve_exe=lambda p: p, hex_dir=str(bad_sha),
                )

            # Unsettled registry awaiting repair
            good = root / "good"
            write_staged_hex(good)
            with self.assertRaises(HEX_ENV["HexLaunchError"]):
                HEX_ENV["prepare"](
                    str(prefix), ["/proton", "waitforexitandrun", str(game_exe)], env,
                    pe=PE, lock_fn=lambda _: None, settled_fn=lambda _: False,
                    resolve_exe=lambda p: p, hex_dir=str(good),
                )

    def test_aux_run_verb_preserves_hex_prefix_and_verify_enables_loaddll(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hex_dir = root / "hex-pack"
            write_staged_hex(hex_dir)
            prefix = root / "compat/1"
            (prefix / "pfx/drive_c/windows/system32").mkdir(parents=True)
            (prefix / "pfx/system.reg").write_text(SAMPLE_SYSTEM_REG, encoding="utf-8")
            game_exe = root / "game64.exe"
            game_exe.write_bytes(make_pe(0x8664))

            out = HEX_ENV["prepare"](
                str(prefix),
                ["/proton", "waitforexitandrun", str(game_exe)],
                {"DROIDDECK_TRANSLATOR": "hex", "DROIDDECK_HEX_VERIFY": "1", "WINEDEBUG": "-all,err+all", "STEAM_COMPAT_DATA_PATH": str(prefix)},
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(out["WINEDEBUG"], "-all,err+all,+loaddll")
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix / "pfx/system.reg"), "hex.dll")

            # Auxiliary `run` without DROIDDECK_TRANSLATOR does not clobber active HEX prefix.
            HEX_ENV["prepare"](
                str(prefix),
                ["/proton", "run", str(game_exe)],
                {"STEAM_COMPAT_DATA_PATH": str(prefix)},
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(HEX_ENV["read_wow64_amd64"](prefix / "pfx/system.reg"), "hex.dll")


if __name__ == "__main__":
    unittest.main()
