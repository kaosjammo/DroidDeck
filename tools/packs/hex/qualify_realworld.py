#!/usr/bin/python3
"""DroidDeck-HEX real-world Win64 CPU and 3D/DXVK/Vulkan qualification helper."""

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

MANIFEST_DEFAULT = Path(__file__).with_name("qual-manifest.json")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
KV_RE = re.compile(r"([A-Za-z0-9_]+)=(\"[^\"]*\"|\S+)")
REQUIRED_WORKLOAD_IDS = {
    "7zip-2409-lzma2",
    "ffmpeg-9.1-decode-transcode",
    "dxvk-3.2.1-d3d11-qual",
    "vulkan-win64-qual",
}


def load_manifest(path=MANIFEST_DEFAULT):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def validate_manifest(manifest):
    errors = []
    if manifest.get("schema_version") != 1:
        errors.append("schema_version must be 1")
    workloads = manifest.get("workloads")
    if not isinstance(workloads, list) or not workloads:
        return ["workloads must be a non-empty list"]
    seen_ids = set()
    for wl in workloads:
        wid = wl.get("id", "")
        if not wid:
            errors.append("workload missing id")
            continue
        if wid in seen_ids:
            errors.append(f"duplicate workload id: {wid}")
        seen_ids.add(wid)
        if not wl.get("license"):
            errors.append(f"{wid}: missing license")
        for art in wl.get("artifacts", []):
            url = art.get("url", "")
            digest = art.get("sha256", "")
            size = art.get("size_bytes", 0)
            if not url.startswith("https://"):
                errors.append(f"{wid}/{art.get('name')}: URL must use https://")
            if "/latest/" in url:
                errors.append(f"{wid}/{art.get('name')}: URL must pin an immutable release, not /latest/")
            if not SHA256_RE.fullmatch(digest):
                errors.append(f"{wid}/{art.get('name')}: invalid sha256")
            if not isinstance(size, int) or size <= 0:
                errors.append(f"{wid}/{art.get('name')}: invalid size_bytes")
    missing = REQUIRED_WORKLOAD_IDS - seen_ids
    if missing:
        errors.append(f"missing required workloads: {sorted(missing)}")
    return errors


def build_dxvk_hex_env(base_env, *, disable_inline_ibc=False, vk_icd=None, verify_loaddll=False):
    """Builds a DroidDeck-HEX launch environment for DXVK 3.2.1 qualification."""
    env = {k: v for k, v in base_env.items() if not k.startswith("FEX_")}
    env["DROIDDECK_TRANSLATOR"] = "hex"
    env["HODLL64"] = "hex.dll"
    env.setdefault("HEX_ENGINE", "v2")
    env.setdefault("HEX_CACHE", "1")
    env.setdefault("HEX_CODE_CACHE_MB", "64")
    if disable_inline_ibc:
        env["HEX_V2_INLINE_IBC"] = "0"
    overrides = env.get("WINEDLLOVERRIDES", "")
    dxvk_override = "d3d11,dxgi=n,b"
    if dxvk_override not in overrides:
        env["WINEDLLOVERRIDES"] = f"{overrides};{dxvk_override}" if overrides else dxvk_override
    if vk_icd:
        env["VK_ICD_FILENAMES"] = vk_icd
    if verify_loaddll:
        env["DROIDDECK_HEX_VERIFY"] = "1"
    return env


def percentile(samples, p):
    if not samples:
        return 0.0
    ordered = sorted(float(x) for x in samples)
    idx = (p / 100.0) * (len(ordered) - 1)
    lo = int(idx)
    hi = min(lo + 1, len(ordered) - 1)
    frac = idx - lo
    return ordered[lo] * (1.0 - frac) + ordered[hi] * frac


def parse_qual_output(text):
    """Parses structured DXVK_*, VK_*, REPRO, and [HEX] lines from qualification logs."""
    records = {"events": [], "repro": {}, "hex_unimplemented": [], "hex_summary": {}}
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line:
            continue
        if line.startswith(("DXVK_", "VK_")):
            tag, _, rest = line.partition(" ")
            fields = {}
            for key, val in KV_RE.findall(rest):
                fields[key] = val.strip('"')
            records["events"].append({"tag": tag, "fields": fields})
        elif line.startswith("REPRO "):
            parts = line.split()
            if len(parts) >= 3:
                records["repro"][parts[1]] = parts[2]
        elif line.startswith("[HEX] unimplemented") or line.startswith("[HEX] unreadable"):
            records["hex_unimplemented"].append(line)
        elif line.startswith("[HEX] "):
            for key, val in KV_RE.findall(line[6:]):
                records["hex_summary"][key] = val
    return records


def format_android_plan(manifest, *, hex_dll_placeholder="<path/to/hex.dll>", vk_icd=None):
    lines = [
        "DroidDeck-HEX / TRIWIZARD Pixel 7 Pro Real-World Qualification Plan",
        f"Baseline: HEX {manifest['hex_baseline_tag']} ({manifest['hex_baseline_commit']}) | DXVK {manifest['dxvk_version']}",
        "",
        "1. Prepare pinned workloads and cross-compile 3D/DXVK/Vulkan binaries on host:",
        "   ./scripts/fetch-realworld-workloads.sh",
        "   ./scripts/build-realworld-3d.sh",
        "",
        "2. Verify host dry-run (no ADB commands):",
        f"   ./scripts/run-realworld-android.sh --dry-run --hex-dll {hex_dll_placeholder}",
        "",
        "3. Execute on Pixel 7 Pro after acquiring exclusive device lock:",
    ]
    icd_flag = f" --vk-icd {vk_icd}" if vk_icd else ""
    lines.append(
        f"   ./scripts/run-realworld-android.sh --hex-dll {hex_dll_placeholder}"
        f" --engines \"native hex-v2 hex-v2-noibc fex-tso1 box64ec\" --frames 60{icd_flag}"
    )
    lines.extend(
        [
            "",
            "4. Package HEX addon pack for DroidDeck-HEX in-app Mali-G710 + DXVK launch:",
            f"   ./tools/packs/hex/build-pack.sh {hex_dll_placeholder}",
            "   (Note: HEX v0.4.0 on non-LSE2 silicon has a latent wine.rs:288",
            "    misalign_healed <-> inline-IBC invalidation bug; set HEX_V2_INLINE_IBC=0 if hit.)",
        ]
    )
    return "\n".join(lines)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", type=Path, default=MANIFEST_DEFAULT)
    parser.add_argument("--verify-manifest", action="store_true")
    parser.add_argument("--plan-android", action="store_true")
    parser.add_argument("--vk-icd", default=None)
    parser.add_argument("--run-host", action="store_true")
    parser.add_argument("--triwizard-dir", type=Path, default=None)
    parser.add_argument("--hex-dll", type=Path, default=None)
    parser.add_argument("--toolchain", type=Path, default=None)
    args = parser.parse_args(argv)

    manifest = load_manifest(args.manifest)
    errors = validate_manifest(manifest)
    if errors:
        for err in errors:
            print(f"manifest error: {err}", file=sys.stderr)
        return 1

    if args.verify_manifest:
        art_count = sum(len(w.get("artifacts", [])) for w in manifest["workloads"])
        print(f"OK: {len(manifest['workloads'])} workloads, {art_count} SHA-256-pinned artifacts verified")

    if args.plan_android:
        print(format_android_plan(manifest, vk_icd=args.vk_icd))

    if args.run_host:
        if not args.triwizard_dir or not args.hex_dll:
            print("error: --run-host requires --triwizard-dir and --hex-dll", file=sys.stderr)
            return 2
        runner = args.triwizard_dir / "scripts/run-realworld-host.sh"
        cmd = [str(runner), "--hex-dll", str(args.hex_dll)]
        if args.toolchain:
            cmd.extend(["--toolchain", str(args.toolchain)])
        return subprocess.call(cmd)

    if not (args.verify_manifest or args.plan_android or args.run_host):
        parser.print_help()
    return 0


if __name__ == "__main__":
    sys.exit(main())
