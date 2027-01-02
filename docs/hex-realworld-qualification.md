# HEX Real-World 64-Bit Windows & 3D/DXVK Qualification

This document records the Priority 2 qualification harness, SHA-256-pinned real-world Win64 workloads, verified host (`qemu-aarch64` + Hangover Wine 12.0-rc3) and physical **Pixel 7 Pro (`pixel-7-pro`, Tensor G2 / GS201, Mali-G710, Android 17)** results against **HEX `v0.4.0` (`c5a34b6`)**, root-cause diagnostics for every production bug exposed, and exact commands for further silicon qualification.

## 1. Existing Coverage Audit & Gaps

Before this qualification pass:

- **DroidDeck-HEX** staged `hex.dll` via `tools/packs/hex/build-pack.sh` and `tools/linuxfs/overlay/usr/local/bin/droiddeck-hex-env` (`HODLL64=hex.dll`, `HEX_ENGINE=v2`, `HEX_CACHE=1`, `HEX_CODE_CACHE_MB=64`) and launched games with `WINEDLLOVERRIDES=...d3d11,dxgi=n,b` over DXVK `v3.2.1` (`tools/dxvk/patches/release`). Unit tests (`tools/tests/test_hex_env.py`) validated prefix registry/staging logic only; no real-world Win64 application or DXVK 3.2.1 execution tests existed.
- **TRIWIZARD** (`v0.3.0`, `25ad2f9`) benchmarked OpenTTD 16.0 (`busy-network.sav`), 17 self-contained C kernels (`cross_workload_suite.c`, `realworld_3d_suite.c`), ISA probes (`isa_ext_probe.c`), and a lightweight loader probe (`gfx3d_api_probe.c`).
- **Gaps exposed**: No shipping third-party Win64 applications (compression, video codecs, multithreaded WinPthreads), no live DXVK `v3.2.1` x64 DLL loading/initialization under HEX, no `VirtualProtect`/SMC dynamic codegen stress, no D3D11 offscreen render-to-texture frame-pacing (`p50`/`p95`/`p99`) harness, and no Vulkan 1.0/1.1 Win64 compute + ARM64EC thunk benchmark.

## 2. SHA-256-Pinned Real-World Workload Inventory

All external artifacts are open-source, immutable tagged releases pinned in [`tools/packs/hex/qual-manifest.json`](../tools/packs/hex/qual-manifest.json) and `triwizard/workloads/realworld-manifest.json` (zero proprietary binaries or keys):

| Workload | Artifact / Source | Version / License | SHA-256 (Archive) | What It Stresses |
|---|---|---|---|---|
| **7-Zip Win64** | `7z2409-x64.exe` + `7z2409-arm64.exe` | `24.09` · LGPL-2.1 / BSD-3 | `bdd1a33de786...` (x64) · `bc7b3a18f218...` (arm64) | Branch-heavy LZMA2 range coding, multi-MiB dictionary PSS, ST & 4-thread sync, bit-exact `.7z` archive parity vs Native ARM64 |
| **FFmpeg Win64** | `ffmpeg-9.1-essentials_build.7z` | `9.1` · GPL-3.0 | `835b9a733445...` | Hand-written x86-64 NASM/YASM AVX2/FMA3/SSSE3/SSE4.2 assembly (`H.264`, `HEVC`, `VP9`, `libx264`, `mpeg4`), CPUID dispatch, WinPthreads, exact `-f framehash` parity vs native Linux `ffmpeg` |
| **DXVK 3.2.1 + D3D11 3D Qual** | `dxvk-3.2.1.tar.gz` + `dxvk_d3d11_qual.c` (x64 & ARM64) | `3.2.1` · Zlib / MIT | `18798917339c...` | Real DXVK `d3d11.dll`/`dxgi.dll` x64 initialization, 5+1 HLSL 5.0 `d3dcompiler_47` shader compiles, 64-cycle `VirtualProtect`+`FlushInstructionCache` SMC stress, offscreen 3D render-to-texture draw calls, mid-run shader compile stutter, `p50`/`p95`/`p99` frame pacing & RGBA CRC-64 |
| **Vulkan Win64 Qual** | `vulkan_win64_qual.c` (x64 & ARM64) | Vulkan 1.0/1.1 · MIT | Built from source (`spirv-val` verified SPIR-V) | `vulkan-1.dll` -> `winevulkan.so` ARM64EC thunk crossing rate, compute pipeline creation, 60-frame command recording pacing (`p50`/`p95`/`p99`), GPU vs CPU oracle CRC-64 |
| **HEX Bug Reproducer Suite** | `hex_realworld_repro.c` (x64) | MIT | Built from source | Minimal 9-case deterministic regression binary isolating the exact HEX `v0.4.0` bugs exposed by FFmpeg 9.1 |

## 3. Compatibility & Bottleneck Matrix

> **Environment Separation**: Host results ran under Linux x86-64 `qemu-aarch64` + Hangover Wine 12.0-rc3. Silicon results ran on physical **Pixel 7 Pro (`pixel-7-pro`, Tensor G2 / GS201, Mali-G710, Android 17, `host_arm64_features=lse,lrcpc,crc32,dp,crypto`)** via TRIWIZARD `android-direct` (`HEX v0.4.0` `c5a34b6`, `hex.dll` SHA-256 `f67d47cdaec7...`). Live hardware GPU 3D/Vulkan rendering (`Mali-G710` system Mali Vulkan ICD + DXVK 3.2.1) requires a glibc/Bionic Vulkan bridge (`libvulkan.so.1` is absent from TRIWIZARD's glibc `sys/`) and remains **PENDING** on Mali-G710.

| Workload / Scenario | Host (`qemu-aarch64`): HEX `v0.4.0` | Pixel 7 Pro Silicon: HEX `v0.4.0` (`v2`) | Pixel 7 Pro Silicon: FEX (`TSO=1`) | Pixel 7 Pro Silicon: Box64EC | Pixel 7 Pro Silicon: Native ARM64 | Key Metric / Bottleneck |
|---|---|---|---|---|---|---|
| **7-Zip 24.09** ST LZMA2 (`7z b -mmt1 -md18`) | PASS (`813 MIPS` `-md16`) | **PASS: 5,648 MIPS** (**74.9% Nat, +3.0% vs FEX**) | 5,486 MIPS | 5,378 MIPS | 7,538 MIPS | HEX beats both FEX and Box64EC on real ST LZMA2; normalized `.7z` `fecfd13fa4a6...` bit-identical across all 4 engines |
| **7-Zip 24.09** MT LZMA2 (`7z b -mmt4 -md18`) | PASS (`1,898 MIPS` `-md16`) | **PASS: 13,104 MIPS** (64.6% Nat, 91.4% FEX) | 14,333 MIPS | 14,706 MIPS | 20,300 MIPS | Multithreaded scaling trails FEX/Box64EC despite ST win (`threads=23`, `max_live_threads=7`) |
| **FFmpeg 9.1** H.264 / HEVC / VP9 (**default CPUID**) | **FAIL (`rc=29`)** | **FAIL (`rc=29`, 3/3 codecs)** | **PASS (3/3 EXACT, 8.25–8.49 s)** | **PASS (3/3 EXACT, 7.94–8.38 s)** | Linux `ffmpeg` oracle | Crashes on unimplemented SSSE3/MMX (`PMADDUBSW`, MMX `PSHUFB`) despite `CPUID` advertising `SSSE3=1`, `MMX=1` |
| **FFmpeg 9.1** H.264 / HEVC / VP9 (`-cpuflags sse4.2`) | PASS (3/3 EXACT) | **PASS (3/3 EXACT, 7.78–8.11 s)** | PASS (3/3 EXACT, 8.17–8.39 s) | PASS (3/3 EXACT, 7.86–8.27 s) | Linux `ffmpeg` oracle | HEX beats FEX wall time on all 3 codecs; incurs `misalign_healed=146..543` VEH traps on Tensor G2 |
| **FFmpeg 9.1** H.264 (`-cpuflags avx2`) | PASS (24/24 EXACT) | **PASS (24/24 EXACT, 8.02 s)** | PASS (24/24 EXACT, 8.26 s) | PASS (24/24 EXACT, 8.42 s) | Linux `ffmpeg` oracle | `misalign_healed=568` VEH traps in 1 s clip |
| **FFmpeg 9.1** HEVC & VP9 (`-cpuflags avx2`) | **FAIL (SILENT CORRUPTION)** | **FAIL (SILENT CORRUPTION, 24/24 WRONG)** | **PASS (24/24 EXACT)** | **PASS (24/24 EXACT)** | Linux `ffmpeg` oracle | **P0 silent data corruption** confirmed on silicon (`isa.rs:2279-2323` `xmm13` scratch clobber) |
| **FFmpeg 9.1** `libx264` (`-cpuflags 0`, `asm=0`) | **FAIL (`rc=29`, `rip=0x0`)** | **FAIL (`rc=29`, `rip=0x0`)** | **PASS (8.31 s, 26,736 B)** | **PASS (8.30 s, 26,736 B)** | N/A | **P1 stack corruption** isolated to `HEX_V2_TRACE=1`; `HEX_V2_TRACE=0` passes on silicon (`rc=0`, 23.77 s, exact 26,736 B MP4) |
| **`dxvk_d3d11_qual`** HLSL 5.0 (5 shaders) | PASS (EXACT CRC) | **PASS (28.94 ms cold / 2.59 ms warm)** | 22.60 ms / 2.36 ms | 22.11 ms / 2.03 ms | 25.76 ms / 2.32 ms | Exact bytecode CRC across all 4 engines (`2df63116b2c69e00` pre-`row_major`; `aa3e4e19fd65f857` with `row_major`) |
| **`dxvk_d3d11_qual`** 64× `VirtualProtect` SMC | PASS (`p50=555 us`, `p99=3.90 ms`) | **PASS (`p50=28.5 us`, `p99=295.3 us`)** | `p50=51.4 us`, `p99=100.0 us` | `p50=21.3 us`, `p99=1476.7 us` | `p50=7.7 us`, `p99=14.3 us` | Exact CRC `8992f3491fcff08a`; HEX `p50` is **1.8× faster than FEX** and `p99` is **5.0× better than Box64EC** (3.0× FEX `p99`) |
| **`dxvk_d3d11_qual` + DXVK 3.2.1** (`d3d11,dxgi=n`) | **FAIL (`SIGSEGV`, `rc=139`)**; PASS with `HEX_V2_INLINE_IBC=0` | **PASS init (`rc=0`, `49.08 ms`, `NO_GPU_ICD`)** | PASS init (`50.73 ms`, `NO_GPU_ICD`) | PASS init (`47.80 ms`, `NO_GPU_ICD`) | N/A (x64 DLLs) | QEMU triggers `misalign_healed` + `HEX_V2_INLINE_IBC=1` `SIGSEGV`; Pixel 7 Pro hit 0 `misalign_healed` in init (`49.08 ms` vs FEX `50.73 ms`), leaving live Mali-G710 GPU draw-call pacing **PENDING** Vulkan ICD bridge |
| **`vulkan_win64_qual`** (`vulkan-1.dll` + SPIR-V) | PASS Loader / `NO_ICD` | PASS Loader / `NO_ICD` (`-3`) | PASS Loader / `NO_ICD` | PASS Loader / `NO_ICD` | PASS Loader / `NO_ICD` | Full Vulkan compute & thunk benchmark **PENDING** Mali-G710 system Mali Vulkan ICD bridge |
| **`hex_realworld_repro`** (9 minimal bug cases) | **FAIL (9/9 reproduce bugs)** | **FAIL (9/9 reproduce bugs)** | **PASS (9/9)** | **PASS (9/9)** | N/A (x64) | 100% identical reproduction on host and Pixel 7 Pro Tensor G2 silicon |

## 4. Real Production Bugs & Bottlenecks Exposed in HEX `v0.4.0` (`c5a34b6`)

### Bug 1 (P0 — DXVK 3.2.1 Latent/QEMU Crash): `tso_guard` `misalign_healed` vs `HEX_V2_INLINE_IBC` `SIGSEGV` (`rc=139`)
- **Repro**: Run `dxvk_d3d11_qual.exe` with DXVK `3.2.1` x64 `d3d11.dll` + `dxgi.dll` (`WINEDLLOVERRIDES=d3d11,dxgi=n`) under `HODLL64=hex.dll HEX_ENGINE=v2` on `qemu-aarch64` (strict alignment-faulting `LDAPR`/`STLR`).
- **Symptom**: During `d3d11.dll` initialization (`DllMainCRTStartup`), after several VEH-healed misaligned `movq` writes (`d3d11.dll+0x6202ad`), execution faults at an unmapped JIT address (`rip=0x5ebc0d3000`), triggering infinite recursive `EXCEPTION_ACCESS_VIOLATION` inside `ntdll.dll+0xccf88` until stack overflow (`SIGSEGV`, `rc=139`). FEX (`rc=0`) and `HEX_ENGINE=stage3a` (`rc=0`) both load DXVK 3.2.1 cleanly.
- **Exact Bisect & Root Cause**: Passing **either** `HEX_V2_INLINE_IBC=0` **or** `HEX_V2_DIAG_UNSAFE_NO_BARRIERS=1` eliminates the crash completely (`rc=0`). Every other toggle (`HEX_V2_TRACE=0`, `HEX_V2_CHAIN=0`, `HEX_INDIRECT_PIC=0`, `HEX_V2_DEADFLAGS=0`, `HEX_CRT_INTRINSICS=0`, `HEX_STRICT_TSO=1`, `HEX_CODE_CACHE_MB=128`) still segfaults. In `hex/crates/hex-rune/src/wine.rs:287-288`, `ResetToConsistentState` handles `is_lrcpc_insn` misalignment faults by calling `crate::tso_guard::mark_unaligned(rip)` and `hex_ward::invalidate_range(rip, 1)` while leaving live per-thread inline IBC / RAS state stale across invalidation/reclamation.
- **Silicon Note**: On Pixel 7 Pro (`lse2=0`), `dxvk_d3d11_qual` DXVK init hit `0` `misalign_healed` traps and returned cleanly (`49.08 ms`), while FFmpeg hit `568` `misalign_healed` traps — making this a live crash hazard for any DXVK/game code path triggering unaligned `LDAPR`/`STLR` traps on non-LSE2 silicon.

### Bug 2 (P0 — Silent Data Corruption, Confirmed on Silicon): VEX `xmm13` Scratch Clobber in `hex-charm/src/v2/isa.rs`
- **Repro**: `hex_realworld_repro.exe vex-alias` (or FFmpeg 9.1 `-cpuflags avx` / `avx2` decoding HEVC or VP9).
- **Symptom**: All 24/24 HEVC and VP9 frames decode without crashing but produce completely wrong pixel SHA-256 hashes under HEX `v0.4.0` on both host and Pixel 7 Pro silicon, while `-cpuflags sse4.2`, FEX `TSO=1`, and Box64EC produce 24/24 exact matches.
- **Exact Root Cause**: In `hex/crates/hex-charm/src/v2/isa.rs:2279-2323`, `Vpmaddwd` (`:2293`), `Vpackuswb`/`Vpacksswb`/`Vpackssdw` (`:2307`), and `Vpmuludq` (`:2279`) spill `v13` to `Q13_SPILL_OFF` and overwrite `v13` mid-sequence **before** moving `s1`/`s2` out of `v13` (unlike `avx_ext.rs:2608`, which moves `s1 -> v15` and `s2 -> v14` first). Verified 5/5 FAIL on HEX vs 5/5 PASS on FEX and Box64EC on Pixel 7 Pro.

### Bug 3 (P0 — Default App Crash, Confirmed on Silicon): Unimplemented SSSE3 & MMX Opcodes Advertised by `CPUID`
- **Repro**: Default `ffmpeg.exe -i clip_h264.mp4 -f framehash -` (or `clip_hevc.mp4` / `clip_vp9.webm`), or `hex_realworld_repro.exe [pmaddubsw|psignw-xmm14|mmx-ssse3]`.
- **Symptom**: Fatal `rc=29` `[HEX] unimplemented` on all 3 codecs under default CPU auto-dispatch on both host and Pixel 7 Pro (FEX and Box64EC pass 3/3 with exact framehashes):
  1. `66 0f 38 04 ...` — legacy 128-bit SSSE3 **`PMADDUBSW xmm, xmm/m128`** (only VEX `Vpmaddubsw` exists in `avx_ext.rs:2657`).
  2. `66 44 0f 38 09 ...` — legacy SSSE3 **`PSIGNW xmm14, m128`** (rejected by `isa.rs:139` `xmm_host(i.op0_register()).is_some()`, which excludes spilled `xmm14`/`xmm15` for `Pshufb`, `Phsubw/d`, `Psignb/w/d`, `Pblendw`, `Blendps/pd`).
  3. `0f 38 00 d3` & `0f 38 0b de` — MMX SSSE3 **`PSHUFB mm, mm`** and **`PMULHRSW mm, mm`** (excluded by `isa.rs:138`).

### Bug 4 (P1 — Stack Corruption Crash, Confirmed on Silicon): `HEX_V2_TRACE=1` Corrupts Return Address in `libx264`
- **Repro**: `ffmpeg.exe -threads 1 -cpuflags 0 -i clip_h264.mp4 -frames:v 6 -c:v libx264 -preset ultrafast -x264-params threads=1:asm=0 out.mp4`
- **Symptom**: Fatal `rc=29` `[HEX] unreadable guest code rip=0x0 bytes=[]` (or with `-loglevel debug`, `rip=0x20656c3970343434` = little-endian ASCII `"444p9le "` from a stale `av_log` stack buffer). Confirmed identically on Pixel 7 Pro silicon.
- **Exact Bisect**: Passing **`HEX_V2_TRACE=0`** alone makes `libx264` succeed cleanly on both host and Pixel 7 Pro (`rc=0`, valid 26,736-byte MP4, matching FEX and Box64EC byte-count).

### Bottleneck 5 (P2 — Trap Volume, SMC Tail & MT Scaling on Silicon)
- GCC-16 media code triggers up to `568` `misalign_healed` VEH traps in 1 s of FFmpeg H.264 on Pixel 7 Pro (`lse2=0`).
- 64-cycle `VirtualProtect` SMC on Pixel 7 Pro: HEX `p50=28.5 us` beats FEX `51.4 us`, but HEX `p99=295.3 us` trails FEX `100.0 us` (while beating Box64EC `1,476.7 us`).
- 7-Zip 24.09 MT (`-mmt4`) on Pixel 7 Pro: HEX reaches `13,104 MIPS` (91.4% of FEX `14,333 MIPS`, 89.1% of Box64EC `14,706 MIPS`) despite leading ST (`5,648 MIPS` vs FEX `5,486 MIPS` and Box64EC `5,378 MIPS`).

## 5. Reproduction & Silicon Qualification Commands

```bash
# 1. Verify DroidDeck-HEX qualification manifest and unit tests on host
python3 tools/packs/hex/qualify_realworld.py --verify-manifest --plan-android
python3 -m unittest discover -s tools/tests -p 'test_hex*.py'

# 2. Fetch pinned real-world workloads (7-Zip 24.09, FFmpeg 9.1, DXVK 3.2.1) and build 3D/Vulkan/repro PE binaries in TRIWIZARD
cd ../triwizard
./scripts/fetch-realworld-workloads.sh
./scripts/build-realworld-3d.sh

# 3. Sanity-check Android runner without downloads, builds, or ADB
./scripts/run-realworld-android.sh --dry-run --hex-dll <path/to/hex.dll>

# 4. Run full silicon qualification on Pixel 7 Pro (Mali-G710 + Android 17)
./scripts/run-realworld-android.sh \
  --hex-dll <path/to/hex.dll> \
  --engines "native hex-v2 hex-v2-noibc fex-tso1 box64ec" \
  --frames 60

# 5. Package HEX addon pack for DroidDeck-HEX in-app Mali-G710 + DXVK 3.2.1 testing
cd ../DroidDeck-HEX
./tools/packs/hex/build-pack.sh <path/to/hex.dll>
```
