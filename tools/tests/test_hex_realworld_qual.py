import importlib.util
import re
import runpy
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
HEX_PACK_DIR = ROOT / "tools/packs/hex"
OVERLAY = ROOT / "tools/linuxfs/overlay/usr/local/bin"
HEX_ENV = runpy.run_path(str(OVERLAY / "droiddeck-hex-env"))
PE = runpy.run_path(str(OVERLAY / "droiddeck-wine-pe"))

SPEC = importlib.util.spec_from_file_location("qualify_realworld", HEX_PACK_DIR / "qualify_realworld.py")
QUAL = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(QUAL)


class HexRealworldQualTest(unittest.TestCase):
    def test_manifest_is_valid_and_pinned(self):
        manifest = QUAL.load_manifest(HEX_PACK_DIR / "qual-manifest.json")
        self.assertEqual(QUAL.validate_manifest(manifest), [])
        self.assertEqual(manifest["dxvk_version"], "3.2.1")
        self.assertEqual(manifest["hex_baseline_tag"], "v0.4.0")

    def test_manifest_rejects_unpinned_latest_or_bad_hash(self):
        manifest = QUAL.load_manifest(HEX_PACK_DIR / "qual-manifest.json")
        manifest["workloads"][0]["artifacts"][0]["url"] = "https://example.invalid/releases/latest/app.zip"
        manifest["workloads"][0]["artifacts"][0]["sha256"] = "not-a-sha256"
        errors = QUAL.validate_manifest(manifest)
        self.assertTrue(any("/latest/" in err for err in errors))
        self.assertTrue(any("invalid sha256" in err for err in errors))

    def test_build_dxvk_hex_env_strips_fex_and_wires_dxvk_overrides(self):
        base = {
            "FEX_TSOENABLED": "1",
            "FEX_MULTIBLOCK": "1",
            "WINEDLLOVERRIDES": "mshtml,mscoree=",
            "DXVK_HUD": "fps",
        }
        env = QUAL.build_dxvk_hex_env(
            base,
            disable_inline_ibc=True,
            vk_icd="/vendor/etc/vulkan/icd.json",
            verify_loaddll=True,
        )
        self.assertFalse(any(k.startswith("FEX_") for k in env))
        self.assertEqual(env["DROIDDECK_TRANSLATOR"], "hex")
        self.assertEqual(env["HODLL64"], "hex.dll")
        self.assertEqual(env["HEX_ENGINE"], "v2")
        self.assertEqual(env["HEX_V2_INLINE_IBC"], "0")
        self.assertEqual(env["VK_ICD_FILENAMES"], "/vendor/etc/vulkan/icd.json")
        self.assertEqual(env["DROIDDECK_HEX_VERIFY"], "1")
        self.assertIn("d3d11,dxgi=n,b", env["WINEDLLOVERRIDES"])
        self.assertIn("mshtml,mscoree=", env["WINEDLLOVERRIDES"])

    def test_hex_env_preserves_dxvk_overrides_and_ibc_flag(self):
        from tools.tests.test_hex_env import SAMPLE_SYSTEM_REG, make_pe, write_staged_hex

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            hex_dir = root / "hex-pack"
            write_staged_hex(hex_dir)
            prefix = root / "compat/9001"
            (prefix / "pfx/drive_c/windows/system32").mkdir(parents=True)
            (prefix / "pfx/system.reg").write_text(SAMPLE_SYSTEM_REG, encoding="utf-8")
            exe = root / "dxvk_d3d11_qual.exe"
            exe.write_bytes(make_pe(0x8664))

            env = QUAL.build_dxvk_hex_env(
                {"STEAM_COMPAT_DATA_PATH": str(prefix), "FEX_TSOENABLED": "1"},
                disable_inline_ibc=True,
                verify_loaddll=True,
            )
            out = HEX_ENV["prepare"](
                str(prefix),
                ["/proton", "waitforexitandrun", str(exe)],
                env,
                pe=PE,
                lock_fn=lambda _: None,
                settled_fn=lambda _: True,
                resolve_exe=lambda p: p,
                hex_dir=str(hex_dir),
            )
            self.assertEqual(out["HODLL64"], "hex.dll")
            self.assertEqual(out["HEX_V2_INLINE_IBC"], "0")
            self.assertIn("d3d11,dxgi=n,b", out["WINEDLLOVERRIDES"])
            self.assertIn("+loaddll", out["WINEDEBUG"])

    def test_parse_qual_output_and_percentiles(self):
        sample = "\n".join(
            [
                "DXVK_HLSL status=PASS compiled=5/5 cold_ms=294.776 warm_ms=22.959 crc=2df63116b2c69e00",
                "DXVK_SMC status=PASS cycles=64 mismatches=0 p50_us=554.65 p99_us=3896.78 crc=8992f3491fcff08a",
                'DXVK_DEVICE status=READY driver=HARDWARE vendor=0x5143 adapter="Turnip Adreno"',
                "REPRO vpmaddwd_s1_xmm13 FAIL got=3200 exp=3200",
                "[HEX] misalign_healed=568",
                "[HEX] unimplemented rip=0x7ff71a081526 bytes=[66, 0f, 38, 04, c1]",
            ]
        )
        parsed = QUAL.parse_qual_output(sample)
        self.assertEqual(len(parsed["events"]), 3)
        self.assertEqual(parsed["events"][2]["fields"]["adapter"], "Turnip Adreno")
        self.assertEqual(parsed["repro"]["vpmaddwd_s1_xmm13"], "FAIL")
        self.assertEqual(parsed["hex_summary"]["misalign_healed"], "568")
        self.assertEqual(len(parsed["hex_unimplemented"]), 1)
        self.assertAlmostEqual(QUAL.percentile([10.0, 20.0, 30.0, 40.0, 50.0], 50.0), 30.0)
        self.assertAlmostEqual(QUAL.percentile([10.0, 20.0, 30.0, 40.0, 50.0], 95.0), 48.0)

    def test_qualification_files_have_no_private_paths(self):
        paths = [
            HEX_PACK_DIR / "qual-manifest.json",
            HEX_PACK_DIR / "qualify_realworld.py",
            ROOT / "docs/hex-realworld-qualification.md",
        ]
        forbidden = re.compile(
            "(" + "/" + "home/" + "|" + "/" + "Users/" + r"|@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,})"
        )
        for path in paths:
            text = path.read_text(encoding="utf-8")
            self.assertIsNone(forbidden.search(text), f"private path or email leaked in {path.name}")


if __name__ == "__main__":
    unittest.main()
