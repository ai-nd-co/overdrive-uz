# CPU Recording Engine — Implementation & Investigation Report

_BYD Seal U DMi (`seal-u-dmi`), SoC SDM665 / Adreno 610, DiLink 3.0. Authorized personal RE. Dates: 2026-06-13 to 2026-06-14._

This documents the "CPU recording engine" added to Overdrive: why it exists, how it works, everything implemented, the on-car validation, the config/backups, and the known issues that still need attention.

---

## Status update (2026-06-17) — CPU 360 recordings were ~1-2 fps; now ~15 fps

The CPU dewarp was recomputing a per-pixel division-model warp + bilinear gather
**every frame, fully scalar**, so the worker only kept ~2 fps and the bounded
NV21 queue silently dropped ~90% of frames — the 360 (`cam_*`) recordings played
as a ~1-2 fps slideshow while driving. Fixed by a precomputed remap LUT (integer
gather) + parallel quadrant gather + an NV21 buffer pool: **2.0 -> 8.9 -> 13.3 ->
~14.8 fps**, visually byte-correct. The remaining gap to 20 fps is
memory-bandwidth bound (cores sit idle). Also fixed: the previously-silent queue
drops are now counted, and the fed PTS is zero-based (defensive fix for the
"170-minute duration" bug).

**Decision (2026-06-17): dewarp is OFF (`rectifyStrength=0`, persisted).** Dewarp
is a view transform, not data; recording raw keeps full FOV + runs the cheap
tiler at the full ~21 fps, and any correction can be applied per-clip in post. So
normal recording no longer touches the dewarp path; the optimization above stands
for whenever dewarp is re-enabled (~15 fps). Full writeup + the A/B + post-dewarp
parameters: `docs/2026-06-17-cpu-recording-fps-fix.md`.

## Status update (2026-06-15)

This file is still the authoritative architecture write-up, but parts of the
"known issues" / deploy notes below were superseded by later repo changes:

- The **CPU cold-start ordering bug** described in §9 was fixed in the repo:
  the CPU recorder is now wired before camera start, and the auto-start path
  goes through the normal deferred `startRecording()` flow instead of a bare
  recorder start.
- **Surveillance-time OEM DVR bucketing** was also fixed after this report:
  `dvr_*` clips that share a timestamp with `event_*` are now grouped with
  Sentry instead of being hidden under Normal.
- The **update path now preserves transport daemons** (`tailscaled`,
  `cloudflared`, `zrok`, `sing-box`) across package replacement and uses a
  faster post-update recovery profile, so remote access is less likely to drop
  during installs.
- The daemon watchdog scripts now also resolve the **current** APK path at
  launch time instead of freezing one `/data/app/com.overdrive.app-...` path
  forever. That fixes the reinstall-specific crash loop where old watchdogs
  kept launching against a dead APK directory after Android assigned a new
  install suffix.
- Local builds currently require **JDK 17** (AGP 8.13). The verified local
  toolchain is Android Studio's bundled JBR.
- A newer live runtime note now exists at
  `docs/RUNTIME_REINSTALL_TROUBLESHOOTING.md`. Read that alongside this file
  for the June 16, 2026 reinstall / Tailscale / live CPU-engine findings.

## 1. The problem it solves

While **driving**, the head unit lags — slow keyboard, stuttering navigator, slow reverse camera. Root cause: Overdrive records all 4 surround cameras by retiling the HAL's raw **5120x960 NV21** pano (4 fisheyes side by side) into a **2560x1920** 2x2 mosaic in a **GPU (Adreno 610) shader** every frame, then dewarping + burning a telemetry overlay, rendered straight onto the encoder input surface. That continuous GL pass saturates the Adreno command queue — and the keyboard/navigator render on the **same GPU**. It is GPU contention, not CPU or RAM (the drive snapshot had ~1.8 of 8 cores idle, ~4 GB free).

We also fixed an acute, unrelated issue first: the **SD card was 99% full** (351 old factory-DVR clips, ~46 GB) which stalled recording and triggered an `mm-camera write_image_buf` error storm. Freed it to 44 GB. See `docs/LAG_AND_GPU_INVESTIGATION.md`.

## 2. Why the obvious fixes don't work (HAL ruled out, on-car)

We probed every HAL offload route on the actual car (`scratch/avm/halprobe/HalProbe.java`):
- **`setAlgMode`** (the factory's 2D/3D/bird's-eye engine that runs the stitch on dedicated silicon) is on BYD's signature-gated DiLink SPI — **unreachable** to an unsigned app. The framework `android.hardware.AVMCamera` we _can_ reach has no `setAlgMode`.
- **`setMediaCodec`** (HAL → encoder direct, what the factory DVR uses for its single 1080p cam) only feeds at the **native 5120 width**, which **exceeds the Venus encoder's 4096 ceiling**. At 4096/2560 it configures but yields **0 frames** — the HAL won't downscale onto a smaller codec surface. `setPreviewSize` doesn't shrink the pano either.
- **No crop overloads** exist on this device's `AVMCamera` (enumerated by reflection).

Conclusion: the 4-camera retile is **unavoidable in our app**. The only choice is **where** — the contended GPU (today) or the **idle CPU cores**.

## 3. The decision: do the retile on the CPU (Architecture A)

Proved on-car: pulling the raw NV21 via the HAL `enablePreviewCallback` and tiling on the CPU records a valid MP4 with the **GPU pinned at idle**. Then a second probe (`HalProbe coexist`) proved the HAL delivers the **GL SurfaceTexture AND the NV21 callback simultaneously** (154 vs 152 frames/6s). That unlocked **Architecture A**:

> Keep the entire existing GPU pipeline **except** swap the heavy recorder. In CPU mode the `GpuMosaicRecorder` is kept only for recording *control* (it delegates to the encoder) but is never GL-initialized — its `drawFrame` self-skips (`encoderSurface==null` guard) to **zero Adreno work**. The SurfaceTexture stays attached and keeps feeding the **light** consumers (AI / live-view / blind-spot) **unchanged**. A new `CpuPanoRecorder` consumes the NV21 callback and does the tile + dewarp + overlay on the CPU, feeding a byte-buffer encoder.

So AI, live-view, and blind-spot keep working on the GPU texture; only the heavy 2560x1920 retile+dewarp+overlay moves to the CPU.

## 4. What we added (components)

| Component | File | What it does |
|---|---|---|
| **Native NEON tiler + dewarp + overlay** | `app/src/main/cpp/camera/pano_processor.cpp` | `tileNv21ToNv12` (5120x960 NV21 → 2560x1920 NV12 2x2, NEON), `tileDewarpNv21ToNv12` (adds the division-model fisheye dewarp + bilinear), `blitOverlayNv12` (alpha-blends the 1280x80 telemetry strip onto the top band). Ports the GPU shader math exactly. |
| **JNI bridge** | `app/src/main/java/com/overdrive/app/camera/NativePanoProcessor.java` | Direct-`ByteBuffer` native methods + `stripOffsetsToPixels`. |
| **Byte-buffer encoder mode** | `…/surveillance/HardwareEventRecorderGpu.java` | `setByteBufferInput(true)` + `feedFrame(byte[],ptsUs)` — `COLOR_FormatYUV420SemiPlanar`, no input surface. Inherits the existing muxer / sidecar / segment-rotation / audio / pre-record machinery (all keyed off the muxer write path, not the input). |
| **CPU recorder** | `…/camera/CpuPanoRecorder.java` | NV21 callback (reflection proxy) → bounded drop-oldest queue → worker thread: native tile/dewarp + overlay blit → `encoder.feedFrame`. Owns `OverlayBitmapRenderer`; reads `rectifyStrength` live. |
| **Control-only recorder hook** | `…/surveillance/GpuMosaicRecorder.java` | `attachEncoderForControl()` — wires the encoder for `startRecording/stopRecording/isRecording` without GL, so the pipeline's ~25 `recorder.*` call sites work unchanged in CPU mode while `drawFrame` is a no-op. |
| **Engine selection + restart** | `…/surveillance/GpuSurveillancePipeline.java` | Branch on `getRecordingEngine()` in `init()` + `reinitializeEncoder()`; `buildCpuRecorder()`; `applyBatchedChange(...recordingEngine)` → `engineChanged` → `reinitializeEncoder()` + `camera.reopenCamera()` so the toggle applies live. |
| **Capture switch** | `…/camera/PanoramicCameraGpu.java` | In `startCameraViaAvmReflection`, when `cpuRecorder != null`: attach the texture (esco **or** ImageReader, whichever the car uses) with `startPreview` **deferred**, then `cpuRecorder.start()` does `setPreviewCallback → startPreview → enablePreviewCallback` (the proven order). `initCpuRecorder`, `clearCpuRecorder`, teardown in `closeCameraForPath`. |
| **Toggle UI/API/config** | `UnifiedConfigManager.kt`, `QualitySettingsApiHandler.java`, `assets/web/local/recording.html`, `assets/web/shared/recording.js`, `i18n/en.json` | `recordingEngine` "GPU" (default) / "CPU" — mirrors the existing `resolutionScale` control across all 6 layers. |
| **Native lib load** | `…/daemon/CameraDaemon.java` | `NativePanoProcessor.tryLoadLibrary` alongside `NativeMotion`. |
| **CMake fix** | `app/src/main/cpp/CMakeLists.txt` | `pano_processor.cpp` compiled with `-fno-fast-math -fno-vectorize` — see §6. |

## 5. How a CPU-mode frame flows

```
HAL ── enablePreviewCallback ──► onPreview(NV21 5120x960) ──► bounded queue (drop-oldest)
                                                                     │ (worker thread)
                                  native tileDewarpNv21ToNv12 ◄──────┘   (tile + fisheye dewarp, bilinear)
                                  native blitOverlayNv12 (speed/gear/time strip, top band)
                                  HardwareEventRecorderGpu.feedFrame(NV12)
                                        │
            background drainer ─────────┘──► MediaCodec (Venus, H.265) ──► MediaMuxer ──► .mp4 + .json/.srt sidecar
HAL ── SurfaceTexture (unchanged) ──► GL render loop ──► AI / live-view / blind-spot   [GPU, light]
GpuMosaicRecorder.drawFrame() ──► no-op (encoderSurface==null)                          [GPU: zero]
```

`recordingEngine = "GPU"` → everything is **byte-for-byte the original path** (the audit confirmed this; `setByteBufferInput` is only called in the CPU branches).

## 6. The one real bug found & fixed during dev: the dewarp stripes

First dewarp output was **vertical-stripe garbage** (the overlay rendered perfectly, proving the native infra was fine). The math was **provably correct** (verified offline in Python), so it was the on-device compile: the lib-wide `-O3 -ffast-math` + NEON auto-vectorization **miscompiled the bilinear gather**, collapsing the vertical sample into stripes. The integer-indexed tile and overlay paths were unaffected — which is exactly why only the dewarp broke. **Fix:** compile `pano_processor.cpp` alone with `-fno-fast-math -fno-vectorize -fno-slp-vectorize` (precise FP, no auto-vec; cost negligible on idle cores). After that the dewarp matches the GPU output.

## 7. Validation on-car

- **GPU offload proven:** in CPU mode the recorder's GPU stage drops to **`mosaic+swap=0ms`** and the Adreno clock sits at **320 MHz (lowest p-state)** vs elevated in GPU mode.
- **Recording proven:** finalized **2560x1920 H.265** MP4 (e.g. 2016 frames / 126 s) with the **dewarp correct** (matches a GPU-engine reference frame) and the **telemetry overlay burned in**, plus the JSON sidecar.
- **CPU cost:** ~0.35 core tile-only; **~0.92 core** with dewarp + overlay at `rectifyStrength=100`. Plenty of headroom (7 idle cores).
- **Architecture A holds:** AI / live-view stayed on the GPU texture, unaffected.
- **Re-validated 2026-06-16 (post storage-stall fix):** same parked scene, GPU mode `465 MHz` vs CPU mode `320 MHz` (idle floor); `GL-RenderLoop` ~11% → ~6.4%; `CpuPanoRecorder` ~0.87 core; 360 segments rotating in both. Residual GPU in CPU mode is the OEM DVR composite (`OemDvr-GL`). See `docs/2026-06-16-cpu-engine-vs-storage-start-stall.md`.

## 8. Independent audit (and the codex incident)

A `codex-subagent` audit was requested. **Codex hung** in a runaway loop (~2 h of 100% CPU, 566 MB log, zero output) and was killed — a codex-CLI bug, not our code. A reliable reviewer agent ran the same audit in ~3 min: the implementation is **sound** (GPU path unaffected, dewarp/chroma/overlay correct, `drawFrame` truly a no-op). It found **3 real issues, all fixed**:
- **C1** — `srcBuf`/`panoW`/`panoH` published across threads without happens-before → made `volatile` + worker guard.
- **H1** — old CPU recorder could feed a released encoder during a toggle → `clearCpuRecorder()` before `reinitializeEncoder()`.
- **H3** — overlay band hardcoded 160px vs scaled frame height → band now scales with `outH`.

## 9. Known issues / next steps (current)

1. **Cold-start ordering bug — resolved in repo.** Historically, the camera
   could open before `initCpuRecorder` registered `cpuRecorder`, which left the
   CPU engine wedged at `formatAvailable=false` until the user toggled
   GPU→CPU. That bug is fixed in the current repo. If an installed build still
   exhibits it, that build is older than the fix.
2. **Deploy fragility is improved, not eliminated.** Package replacement now
   preserves transport daemons and uses faster post-update recovery, but a
   full APK is still large and remote installs can still fail on weak links.
3. **77 MB APK over a moving-car cellular link is still unreliable.** Use the
   lib-only fast path for native iterations, and prefer full APK installs only
   when stationary / on a stable network.
4. **Live validation remains separate from repo status.** The repo contains
   the CPU cold-start fix, the sentry DVR bucketing fix, and the update-path
   stability fix; each still needs confirmation on the target car build after
   deployment.
5. **~~A distinct live CPU runtime bug still exists on the car.~~ CORRECTED
   2026-06-16 — this was NOT a CPU bug.** The symptom (`isRecording=false`,
   `cameraFpsActual ≈ 2.2` after switching to `CPU`) was the daemon sampled
   during a ~20s synchronous storage-cleanup stall on the recording-start path
   (recordings pinned near the 16 GB retention cap). CPU recording itself works
   — reproduced live at 16 FPS with segments rotating. The GPU↔CPU switch
   forces a fresh start that re-triggers the stall, which is why it looked
   CPU-specific; it also affects GPU on a fresh near-cap start. Fixed in repo by
   decoupling cleanup from the start path
   (`StorageManager.requestRecordingsCleanup()`). Full writeup:
   `docs/2026-06-16-cpu-engine-vs-storage-start-stall.md`.

## 10. Configuration & backups

- **Settings were never lost.** The config lives at `/data/local/tmp/overdrive_config.json`, which **survives app uninstall** (same as RoadSense data in `/data/local/tmp`). In-place `adb install -r` with the same signer also preserves normal app data. Verified by diffing the live config against the full backup — **identical** settings (`rectifyStrength=100`, `telemetryOverlay.enabled=true`, codec, bydCloud creds, VIN `LGXCD4C41P0009388`, RoadSense calibration), now with `recordingEngine=CPU` and `mode=DRIVE_MODE`.
- **Backups taken** (`.backups/car-config/`):
  - `overdrive_config_20260613_014150_FULLBACKUP.json` — full config incl. RoadSense calibration.
  - `overdrive_config_20260614_154916_preUninstall.json` — fresh pre-uninstall snapshot.
  - `api_unified_*.json`, `api_quality_*.json` — live settings via API.
  - `overdrive_INSTALLED_release_*.apk` + `app_identity_*.txt` — the exact original release-signed app, for a clean restore.
  - `roadsense_20260613_014150/` — RoadSense H2 DBs (`h2.mv.db`, `labels_h2.mv.db`, `coverage.json`).
- **What we configured on-car:** `recordingEngine=CPU` (the new toggle), `mode=DRIVE_MODE`. Everything else is the user's original config, preserved.

## 11. Bonus finding: the JS automation runtime exists

The app already ships a **sandboxed Mozilla Rhino "Scenarios" engine** (`app/src/main/java/com/overdrive/app/automation/`). Users push `.js` files that react to vehicle triggers (`vehicle.wake/sleep`, `door.open/close`, `charge.start/stop`, `battery.low`, `schedule.tick`) and run actions (`lock`, `unlock`, `closeWindows`, `climateOn/Off/Temp/Fan`, `sunroof`, `sunshade`, `lights`, `flash`, `notify`, `log`). **Trunk is hard-blocked at multiple layers.** Safety: disabled by default (`enabled` flag file), dry-run by default (`live` flag file), 3 s time budget, all actions routed through `VehicleCommandRouter` (PIN gate + rate limit), append-only audit log. Web editor at `/automation`, REST API at `/api/automation/*`, scenarios stored in `/data/local/tmp/overdrive/scenarios/`. Fully wired and active — ready to use for real automations.

## 12. Key files (quick index)

- Native: `app/src/main/cpp/camera/pano_processor.cpp`, `CMakeLists.txt`
- CPU recorder: `app/src/main/java/com/overdrive/app/camera/{CpuPanoRecorder,NativePanoProcessor}.java`
- Capture switch: `app/src/main/java/com/overdrive/app/camera/PanoramicCameraGpu.java`
- Pipeline/engine: `app/src/main/java/com/overdrive/app/surveillance/{GpuSurveillancePipeline,HardwareEventRecorderGpu,GpuMosaicRecorder}.java`
- Toggle: `config/UnifiedConfigManager.kt`, `server/QualitySettingsApiHandler.java`, `assets/web/local/recording.html`, `assets/web/shared/recording.js`, `i18n/en.json`
- Probes: `scratch/avm/halprobe/HalProbe.java`
- Related: `docs/LAG_AND_GPU_INVESTIGATION.md`, `BYD/docs/avm-pano-quadrant-mapping.md`
