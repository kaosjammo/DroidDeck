# HEX Real-World 64-Bit Windows & 3D/DXVK Qualification

This document records the Priority 2 qualification harness, SHA-256-pinned real-world Win64 workloads, verified host (`qemu-aarch64` + Hangover Wine 12.0-rc3) results against **HEX `v0.4.0` (`c5a34b6`)**, root-cause diagnostics for every production bug exposed, and exact commands ready for physical **Pixel 7 Pro** silicon qualification once exclusive ADB access is available.

## 1. Existing Coverage Audit & Gaps

Before this qualification pass:

- **DroidDeck-HEX** staged `hex.dll` via `tools/packs/hex/build-pack.sh` and `tools/linuxfs/overlay/usr/local/bin/droiddeck-hex-env` (`HODLL64=hex.dll`, `HEX_ENGINE=v2`, `HEX_CACHE=1`, `HEX_CODE_CACHE_MB=64`) and launched games with `WINEDLLOVERRIDES=...d3d11,dxgi=n,b` over DXVK `v3.2.1` (`tools/dxvk/patches/release`) and Turnip/Vulkan. Unit tests (`tools/tests/test_hex_env.py`) validated prefix registry/staging logic only; no real-world Win64 application or DXVK 3.2.1 execution tests existed.
- **TRIWIZARD** (`v0.3.0`, `25ad2f9`) benchmarked OpenTTD 16.0 (`busy-network.sav`), 17 self-contained C kernels (`cross_workload_suite.c`, `realworld_3d_suite.c`), ISA probes (`isa_ext_probe.c`), and a lightweight loader probe (`gfx3d_api_probe.c` compiling 2 HLSL shaders via Wine `d3dcompiler_47.dll` and checking `LoadLibraryA` for `d3d11.dll`/`vulkan-1.dll`).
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

> **Environment Separation**: All results in the **Host (`qemu-aarch64`)** columns were executed end-to-end on Linux x86-64 under `qemu-aarch64` + Hangover Wine 12.0-rc3 with **HEX `v0.4.0` (`c5a34b6`, `hex.dll` SHA-256 `f67d47cdaec7...`)**, compared against bundled FEX (`libarm64ecfex.dll`, `FEX_TSOENABLED=0` for QEMU) and Native ARM64. All **Pixel 7 Pro (Silicon)** entries are **PENDING** until exclusive ADB hardware access is released.

| Workload / Scenario | Host: HEX `v0.4.0` (`v2`) | Host: FEX Oracle | Host: Native ARM64 | Pixel 7 Pro Silicon (Turnip/Vulkan + DXVK 3.2.1) | Key Metric / Bottleneck Observed on Host |
|---|---|---|---|---|---|
| **7-Zip 24.09** ST LZMA2 compress+extract | **PASS (EXACT)** | PASS | **PASS (EXACT)** | **PENDING** | Normalized `.7z` SHA-256 `fecfd13fa4a6...` bit-identical to Native ARM64; decompressed corpus `6172dc3a2c68...` exact |
| **7-Zip 24.09** MT (`-mmt=4`) compress+extract | **PASS (EXACT)** | PASS | PASS | **PENDING** | 3 live threads, `misalign_healed=8`, `ward_reclaimed_slabs=1`, `curse_reclaimed_blocks=1478`, corpus exact |
| **7-Zip 24.09** `7z b -mmt1` & `-mmt4` (`-md16`) | **PASS** | PASS | PASS | **PENDING** | ST `813 MIPS`, MT `1898 MIPS` (`threads=23`, `max_live_threads=7`) under QEMU-aarch64 |
| **FFmpeg 9.1** H.264 / HEVC / VP9 decode (**default CPUID**) | **FAIL (`rc=29`)** | **PASS (24/24 EXACT)** | Host `ffmpeg` oracle | **PENDING** | Crashes immediately on unimplemented SSSE3/MMX opcodes (`PMADDUBSW`, MMX `PSHUFB`) despite `CPUID` advertising `SSSE3=1`, `MMX=1` |
| **FFmpeg 9.1** H.264 / HEVC / VP9 decode (`-cpuflags 0` / `sse2` / `sse4.2`) | **PASS (24/24 EXACT)** | PASS | Host `ffmpeg` oracle | **PENDING** | Bit-identical framehash vs native Linux `ffmpeg` on all 3 codecs; up to `misalign_healed=545` traps in 1 s |
| **FFmpeg 9.1** H.264 decode (`-cpuflags avx2` / `avx2+fma3`) | **PASS (24/24 EXACT)** | PASS | Host `ffmpeg` oracle | **PENDING** | Exact 24/24 framehash; `misalign_healed=568` in 1 s clip |
| **FFmpeg 9.1** HEVC & VP9 decode (`-cpuflags avx` / `avx2` / `avx2+fma3`) | **FAIL (SILENT CORRUPTION, 24/24 WRONG)** | **PASS (24/24 EXACT)** | Host `ffmpeg` oracle | **PENDING** | **P0 silent data corruption** caused by `xmm13` scratch clobber in `isa.rs:2279-2323` (`Vpmaddwd`, `Vpackuswb`, `Vpacksswb`, `Vpackssdw`) |
| **FFmpeg 9.1** `mpeg4` transcode (`-cpuflags sse4.2`) | **PASS (`rc=0`, 45,852 B)** | PASS | N/A | **PENDING** | Clean transcode; default CPUID crashes on `PMADDUBSW` (`66 0f 38 04 d4`) |
| **FFmpeg 9.1** `libx264` encode (default / `-cpuflags 0` + `asm=0`) | **FAIL (`rc=29`, `rip=0x0`)** | **PASS (21,726 B MP4)** | N/A | **PENDING** | **P1 stack corruption** isolated 100% to `HEX_V2_TRACE=1`; `HEX_V2_TRACE=0` passes (`rc=0`, 26,736 B MP4) |
| **`dxvk_d3d11_qual`** HLSL 5.0 (5 shaders) + 64× `VirtualProtect` SMC | **PASS (EXACT CRC)** | **PASS (EXACT CRC)** | **PASS (EXACT CRC)** | **PENDING** | HLSL CRC `2df63116b2c69e00` & SMC CRC `8992f3491fcff08a` match Native ARM64; HEX SMC `p50=555 us`, `p99=3.90 ms` (21–25× Native `22 us`/`182 us`, ~2.7× FEX `p99=1.46 ms`) |
| **`dxvk_d3d11_qual` + DXVK 3.2.1** (`d3d11,dxgi=n`, default HEX `v2`) | **FAIL (`SIGSEGV`, `rc=139`)** | **PASS (`rc=0`)** | N/A (x64 DLLs) | **PENDING (EXPECT FAIL ON NON-LSE2)** | **P0 DXVK blocker**: crashes in `d3d11.dll` init -> unmapped JIT PC -> infinite `ntdll.dll+0xccf88` SEH recursion |
| **`dxvk_d3d11_qual` + DXVK 3.2.1** (`HEX_V2_INLINE_IBC=0` or `stage3a`) | **PASS (`rc=0`, `NO_GPU_ICD`)** | PASS | N/A | **PENDING (GPU RENDER)** | Cleanly initializes DXVK 3.2.1 & probes `winevulkan.dll`; full 3D render-to-texture + `p50`/`p95`/`p99` awaiting Pixel 7 Pro Vulkan ICD |
| **`vulkan_win64_qual`** (`vulkan-1.dll` + SPIR-V compute) | **PASS (Loader)** / `NO_ICD` (`-3`) | PASS (Loader) / `NO_ICD` | PASS (Loader) / `NO_ICD` | **PENDING (GPU COMPUTE & THUNKS)** | `vulkan-1.dll` loads cleanly under HEX; host `arm64-sysroot` has no `libvulkan.so.1` ICD; full thunk rate + SPIR-V compute CRC verification ready for Pixel 7 Pro |
| **`hex_realworld_repro`** (9 minimal bug cases) | **FAIL (9/9 reproduce bugs)** | **PASS (9/9)** | N/A (x64) | **PENDING** | 5/5 silent `xmm13` corruptions (`vex-alias`) + 4/4 `rc=29` unimplemented SSSE3/MMX crashes |

## 4. Real Production Bugs & Bottlenecks Exposed in HEX `v0.4.0` (`c5a34b6`)

### Bug 1 (P0 — DXVK 3.2.1 Blocker): `tso_guard` `misalign_healed` vs `HEX_V2_INLINE_IBC` `SIGSEGV` (`rc=139`)
- **Repro**: Run `dxvk_d3d11_qual.exe` with DXVK `3.2.1` x64 `d3d11.dll` + `dxgi.dll` (`WINEDLLOVERRIDES=d3d11,dxgi=n`) under `HODLL64=hex.dll HEX_ENGINE=v2`.
- **Symptom**: During `d3d11.dll` initialization (`DllMainCRTStartup`), after several misaligned `movq` writes healed by HEX's VEH (`d3d11.dll+0x6202ad`), execution faults at an unmapped JIT address (`rip=0x5ebc0d3000`), triggering infinite recursive `EXCEPTION_ACCESS_VIOLATION` inside `ntdll.dll+0xccf88` until stack overflow (`SIGSEGV`, `rc=139`). FEX (`rc=0`) and `HEX_ENGINE=stage3a` (`rc=0`) both load DXVK 3.2.1 cleanly.
- **Exact Bisect & Root Cause**: Passing **either** `HEX_V2_INLINE_IBC=0` **or** `HEX_V2_DIAG_UNSAFE_NO_BARRIERS=1` eliminates the crash completely (`rc=0`). Every other toggle (`HEX_V2_TRACE=0`, `HEX_V2_CHAIN=0`, `HEX_INDIRECT_PIC=0`, `HEX_V2_DEADFLAGS=0`, `HEX_CRT_INTRINSICS=0`, `HEX_STRICT_TSO=1`, `HEX_CODE_CACHE_MB=128`) still segfaults. In `hex/crates/hex-rune/src/wine.rs:287-288`, `ResetToConsistentState` handles `is_lrcpc_insn` misalignment faults by calling `crate::tso_guard::mark_unaligned(rip)` and `hex_ward::invalidate_range(rip, 1)` while leaving live per-thread inline IBC / RAS state stale across invalidation/reclamation.
- **Impact on Pixel 7 Pro**: Pixel 7 Pro's Tensor G2 (`host_arm64_features=lse,lrcpc,crc32,dp,crypto`) lacks `FEAT_LSE2`, so it exercises `tso_guard` misalignment healing heavily and will hit this crash on DXVK 3.2.1 unless `HEX_V2_INLINE_IBC=0` is set or `wine.rs:288` is fixed.

### Bug 2 (P0 — Silent Data Corruption): VEX `xmm13` Scratch Clobber in `hex-charm/src/v2/isa.rs`
- **Repro**: `hex_realworld_repro.exe vex-alias` (or FFmpeg 9.1 `-cpuflags avx` / `avx2` decoding HEVC or VP9).
- **Symptom**: All 24/24 HEVC and VP9 frames decode without crashing but produce completely wrong pixel SHA-256 hashes under HEX `v0.4.0`, while `-cpuflags sse4.2` and FEX default produce 24/24 exact matches against native Linux `ffmpeg`.
- **Exact Root Cause**: In `hex/crates/hex-charm/src/v2/isa.rs:2279-2323`, the `Vpmaddwd` (`:2293`), `Vpackuswb`/`Vpacksswb`/`Vpackssdw` (`:2307`), and `Vpmuludq` (`:2279`) emitters spill `v13` to `Q13_SPILL_OFF` and immediately write intermediate results into `v13` **before** moving `s1`/`s2` out of `v13` (unlike `avx_ext.rs:2608`, which moves `s1 -> v15` and `s2 -> v14` first). Whenever a guest VEX instruction uses `xmm13`/`ymm13` as `s1` or `s2`, the second NEON half reads the overwritten `v13` scratch instead of the guest source register. Verified 5/5 FAIL on HEX vs 5/5 PASS on FEX in `hex_realworld_repro.exe vex-alias`.

### Bug 3 (P0 — Default App Crash): Unimplemented SSSE3 & MMX Opcodes Advertised by `CPUID`
- **Repro**: Default `ffmpeg.exe -i clip_h264.mp4 -f framehash -` (or `clip_hevc.mp4` / `clip_vp9.webm`), or `hex_realworld_repro.exe [pmaddubsw|psignw-xmm14|mmx-ssse3]`.
- **Symptom**: Fatal `rc=29` `[HEX] unimplemented` on all 3 codecs under default CPU auto-dispatch (FEX passes 3/3 with exact framehashes):
  1. `66 0f 38 04 ...` — legacy 128-bit SSSE3 **`PMADDUBSW xmm, xmm/m128`** (only VEX `Vpmaddubsw` exists in `avx_ext.rs:2657`, legacy SSE encoding is unimplemented).
  2. `66 44 0f 38 09 ...` — legacy SSSE3 **`PSIGNW xmm14, m128`** (rejected by `isa.rs:139` `xmm_host(i.op0_register()).is_some()`, which excludes spilled `xmm14`/`xmm15` for `Pshufb`, `Phsubw/d`, `Psignb/w/d`, `Pblendw`, `Blendps/pd`).
  3. `0f 38 00 d3` & `0f 38 0b de` — MMX SSSE3 **`PSHUFB mm, mm`** and **`PMULHRSW mm, mm`** (excluded by `isa.rs:138` comment `exclude MMX!`).

### Bug 4 (P1 — Stack Corruption Crash): `HEX_V2_TRACE=1` Corrupts Return Address in `libx264`
- **Repro**: `ffmpeg.exe -threads 1 -cpuflags 0 -i clip_h264.mp4 -frames:v 6 -c:v libx264 -preset ultrafast -x264-params threads=1:asm=0 out.mp4`
- **Symptom**: Fatal `rc=29` `[HEX] unreadable guest code rip=0x0 bytes=[]` (or with `-loglevel debug`, `rip=0x20656c3970343434` = little-endian ASCII `"444p9le "` from a stale `av_log` stack buffer!).
- **Exact Bisect**: Passing **`HEX_V2_TRACE=0`** alone makes `libx264` succeed cleanly (`rc=0`, valid 26,736-byte MP4). Every other toggle (`HEX_V2_CHAIN=0`, `HEX_V2_INLINE_IBC=0`, `HEX_INDIRECT_PIC=0`, `HEX_V2_DEADFLAGS=0`, `HEX_CRT_INTRINSICS=0`, `HEX_V2_DIAG_UNSAFE_NO_BARRIERS=1`) still hits `rip=0x0`.

### Bottleneck 5 (P2 — Stutter & Trap Overhead): `misalign_healed` Volume & `VirtualProtect` SMC Tail Latency
- Real GCC-16-compiled media & graphics code (FFmpeg 9.1, DXVK 3.2.1) emits hundreds of unaligned 8-byte/16-byte accesses (`misalign_healed=568` in a 1 s FFmpeg clip, `misalign_healed=8` in 7-Zip MT), triggering Wine VEH traps + `invalidate_range` + recompilation on non-LSE2 ARM64 cores until persisted in Grimoire v2.
- On 64 cycles of `VirtualProtect(RWX->RX)` + `FlushInstructionCache` + re-execution (`dxvk_d3d11_qual.exe`), HEX `v0.4.0` incurs `p50=555 us`, `p99=3.90 ms`, `max=8.39 ms` vs Native `p50=22 us`, `p99=182 us` and FEX `p50=450 us`, `p99=1.46 ms`.

## 5. Ready-to-Run Pixel 7 Pro Silicon Qualification Commands

Once exclusive Pixel 7 Pro ADB access is released:

```bash
# 1. Verify DroidDeck-HEX qualification manifest and unit tests on host
python3 tools/packs/hex/qualify_realworld.py --verify-manifest --plan-android
python3 -m unittest discover -s tools/tests -p 'test_hex*.py'

# 2. Fetch pinned real-world workloads (7-Zip 24.09, FFmpeg 9.1, DXVK 3.2.1) and build 3D/Vulkan/repro PE binaries in TRIWIZARD
cd ../triwizard
./scripts/fetch-realworld-workloads.sh
./scripts/build-realworld-3d.sh

# 3. Sanity-check Android runner without touching ADB
./scripts/run-realworld-android.sh --dry-run --hex-dll <path/to/hex.dll>

# 4. Run full silicon qualification on Pixel 7 Pro (compares Native ARM64, HEX v2 default, HEX v2 + HEX_V2_INLINE_IBC=0, FEX TSO=1, Box64EC)
./scripts/run-realworld-android.sh \
  --hex-dll <path/to/hex.dll> \
  --engines "native hex-v2 hex-v2-noibc fex-tso1 box64ec" \
  --frames 60

# 5. Optional: package HEX addon pack for DroidDeck-HEX in-app Turnip+DXVK qualification
cd ../DroidDeck-HEX
./tools/packs/hex/build-pack.sh <path/to/hex.dll>
```
