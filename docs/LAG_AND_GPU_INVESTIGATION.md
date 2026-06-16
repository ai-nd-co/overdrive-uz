# Overdrive Tablet-Lag Investigation & Resolution Control

Full record of the diagnosis, experiments, architecture findings, code change, and current state. Companion file: `GPU_TUNING_EXPERIMENTS.md` (raw experiment table).

- Vehicle: BYD Seal U DMi (`seal-u-dmi`), SoC SDM665, **Adreno 610** GPU, 8 CPU cores, 7.4 GB RAM
- Access: car node `overdrive` at `100.65.51.10:5555` over Tailscale; app `com.overdrive.app`, native daemon `byd_cam_daemon`
- Dates: 2026-06-11 to 2026-06-13

---

## Status update (2026-06-15)

This file is a historical investigation snapshot. The root-cause analysis is
still useful, but some deployment assumptions below are no longer current:

- The repo now has a **working release build path** again, and local builds are
  verified with **JDK 17** (Android Studio JBR).
- The app update flow was patched to **preserve transport daemons across app
  reinstall** and to use a faster post-update recovery schedule, so the old
  "reinstall drops Tailscale/ADB" behavior is no longer intended.
- Follow-up recording fixes landed after this investigation: the **CPU
  recording cold-start bug** and **surveillance-time OEM DVR bucketing** are
  fixed in the current repo.
- A newer runtime note now exists at
  `docs/RUNTIME_REINSTALL_TROUBLESHOOTING.md` for the June 16, 2026 live
  reinstall / watchdog-path / CPU-engine findings.

## Status update (2026-06-16)

One more GPU follow-up landed and was validated live on the car:

- The dashboard now has a **System health** card that uses the existing
  `/api/performance/connect` / `heartbeat` / `disconnect` lifecycle and shows
  CPU, memory, and GPU live while the dashboard page is open.
- `GET /api/performance` now includes `gpu.source`, so the UI can distinguish
  between:
  - `busy-counter`
  - `driver-load`
  - `frequency-ratio`
- The native blind-spot lane no longer implies unconditional PASS 1C work.
  When the lane is **armed but invisible**, `/api/bs/state` now reports:
  - `enabled=true`
  - `visible=false`
  - `laneArmed=true`
  - `renderingActive=false`

### What this proved

The blind-spot lane was successfully decoupled from always-on hidden rendering.
That specific wasteful GPU path is now observable as **off** (`renderingActive=false`)
when the overlay is hidden.

### What it did NOT prove

This did **not** solve all background GPU heat by itself.

In the same hidden blind-spot test, the live car still showed:

- `panoPipelineRunning=true`
- GPU clock around `465 MHz`
- `/api/performance.gpu = 71.5` with `source="frequency-ratio"`

So the remaining issue is broader than PASS 1C alone: the pano pipeline / camera
path can still stay active and keep the GPU governor elevated even after the
hidden blind-spot renderer is gated off.

Another focused runtime playbook now exists at:

- `docs/GPU_PIPELINE_RUNTIME_ISOLATION.md`

### New diagnostic added (June 2026)

There is now also an on-demand render/jank snapshot:

- `GET /api/performance/ui-debug`
- `GET /api/performance/ui-debug-window?ms=2000`

It is intentionally **not** part of the 1 Hz base sampler. It runs only on
demand and reports:

- current foreground package/activity
- `dumpsys gfxinfo <foreground-package>` summary:
  - total frames
  - janky frames / jank %
  - 50/90/95/99th percentile frame times
- `surfaceflinger` CPU from a one-shot `top`
- current camera/pipeline state:
  - `cameraFpsActual`
  - `pipelinePurpose`
  - `fullPipelineReady`
  - `recorderRenderActive`

The windowed variant additionally reports:

- `windowMs`
- `uiFpsEstimated`
- camera frame delta / estimated camera FPS over the same window

Important interpretation:

- if `gfxinfo.totalFrames == 0`, Android may emit sentinel percentile values on
  raw `dumpsys gfxinfo`; OverDrive now marks this explicitly as:
  - `hasFrameSamples=false`
  - `reason="no_recent_frames"`

Use this when the question is not "is the camera pipeline hot?" but
"is the foreground UI actually janking right now?"

## Status update (2026-06-16, implementation follow-up)

The repo now contains the first architectural fix for the blind-spot GPU path:

- `/api/bs/enable` can now cold-start a **blind-spot-only** pano purpose instead
  of always demanding the full recorder/surveillance stack.
- The blind-spot-only path keeps the camera + native blind-spot lane available
  but skips:
  - recorder/encoder startup
  - `GpuMosaicRecorder` GPU composition eligibility
  - surveillance AI/downscaler setup
- Recording or parked surveillance now **upgrade** that lightweight runtime back
  to the full pipeline on demand.
- `/status.recordingStatus` and `/api/bs/state` now expose more truthful runtime
  signals:
  - `pipelinePurpose`
  - `fullPipelineReady`
  - `recorderRenderActive`
- The blind-spot settings UI now also supports `geometry.positionMode`:
  - `manual`
  - `auto`

### Why this matters

The important behavior change is:

> enabling blind-spot no longer has to imply that the heavy recorder/compositor
> path is live.

That does **not** yet prove the final on-car GPU numbers are perfect, but it
changes the architecture in the correct direction: warm blind-spot rendering can
exist without automatically paying for the full recording path.

That newer document records the June 16 daemon-isolation session that proved:

- `sentry_daemon` is **not** the GPU eater
- idle `byd_cam_daemon` is **CPU-heavy but not GPU-heavy**
- the major GPU jump happens when the **pano pipeline is actually running**

So the current visible lag driver is best described as:

> **pano pipeline active** (`pipelineRunning=true`, `viewing=[1,2,3,4]`), not
> just "a daemon exists".

## 1. The problem

While **driving**, the head-unit tablet lags: the keyboard appears with delay, the navigator stutters, and the reverse camera opens slowly. The recording pipeline runs the four surround (AVM) cameras continuously.

## 2. Hypotheses raised and corrected

| Hypothesis | Verdict | Why |
|---|---|---|
| Transcoding eats CPU/GPU | **Wrong** | Hardware H.265 encode, zero-decode. No transcode anywhere. |
| Surveillance / YOLO CV is the cost | **Wrong** | Surveillance self-disables when ACC is ON (`SurveillanceEngineGpu.java:971-978, 5349-5352`). Off while driving. |
| It's CPU starvation | **Wrong** | Driving snapshot had ~1.8 of 8 cores idle. |
| It's memory pressure | **Wrong** | `MemAvailable` ~4 GB (the small "free" number is reclaimable cache). |
| It's GPU contention | **Partly right** | Real, but not the whole story (see SD-card finding). |

## 3. Live diagnostics

**Parked baseline:** `mm-qcamera-daemon` ~70%, `byd_cam_daemon` ~37%, `media.codec` ~20%, `bmmcameraserver` ~21%. GPU clock 465-600 MHz.

**Driving snapshot:** load average 12.45; `mm-qcamera` 72%, `byd_cam_daemon` 69%, `com.byd.avc` 46% (the **factory dashcam was running simultaneously**), `surfaceflinger` 28% (the UI you were using), `system_server` 41%. 1.8 cores idle.

**Key reframe:** the bottleneck is the **shared Adreno 610 GPU**, not CPU or RAM. Overdrive's per-frame GL compositing (mosaic retile + dewarp + overlay, rendered straight onto the encoder input surface) saturates the GPU command queue, and the keyboard/navigator render on the same GPU. The code even says so: `GpuMosaicRecorder.java:1779` "saturated the Adreno 610 command queue at 2560x1920."

## 4. The acute root cause: SD card was full

The single biggest live finding. The SD card (`/storage/C49E-18FF`) was **99% full (663 MB of 59 GB)**:

- Today's recordings were **stuck as `.mp4.tmp`** and never finalized (MediaMuxer writes the moov atom only on stop, and there was no room).
- **351 old factory DVR clips (~46 GB, May 29 - Jun 10)** filled the card.
- Overdrive had **disabled the factory DVR** (`com.byd.cdr`) via `pm disable-user` (config `oemDashcam.disableNativeDvr: true`, sticky every boot; `OemDashcamApiHandler.java`). Reason: factory DVR + Overdrive fight over the camera HAL on ACC-on ("no video signal", `AvcHalWarmup.java:10-12`). With it disabled, its self-rotation stopped but the backlog stayed, and Overdrive's own `externalCleanup` (`reservedSpaceMb: 2048`) does not prune the factory `Recorder/Normal` folder.
- The full disk triggered an `mm-camera write_image_buf ERROR` storm (~30/sec) = constant CPU/IO load that worsened the lag.

**Fix applied:** deleted the oldest 331 `Recorder/Normal/*.mp4` (kept newest 20 + all `Event`/`Copy` locked footage). Freed to **44 GB**. Recording recovered immediately (`dvr_*.mp4` finalizing again) and the error storm dropped to **0**.

See memory note: `overdrive-sd-full-recording-stall`.

## 5. Architecture findings (recording pipeline)

The camera HAL hands the app **one 5120x960 strip** (four fisheyes side by side). The hardware encoder can't take anything wider than ~4096, so the app **must retile** the strip into a **2560x1920** 2x2 mosaic. That retile is the GPU work.

- Frame flow: AVMCamera HAL -> single `cameraTextureId` (SurfaceTexture/ImageReader) -> GL render loop fans it out to consumers.
- `GpuMosaicRecorder.drawFrame()` does **retile + fisheye dewarp + telemetry overlay**, rendering directly onto the MediaCodec encoder input surface. **The GL pass IS the encode pass** (`drawFrame` early-returns with zero GPU work if `encoderSurface == null`, `GpuMosaicRecorder.java:690-693`).
- Three "modes" share the one camera/GL pipeline: **live view** (separate stream encoder), **AVR / DRIVE_MODE** (the recorder+encoder), **surveillance / SENTRY** (event-gated, ACC-off only).
- AI (motion MOG2 + YOLO) reads the **raw fisheye** texture via `GpuDownscaler`/`FoveatedCropper`, **independent** of the recording shader.

### Why encoding is mandatory
Raw surround video is ~6 GB/min; the card holds ~6 minutes. H.265 compresses ~200x. Both Overdrive and the factory DVR encode. The factory gets away with a light HAL-direct path because it records a **single 1080p camera** (no retile needed); Overdrive records **all four** and must composite.

### Factory DVR (com.byd.cdr) and crash-safety
- Encodes H.264 via `setMediaCodec` (HAL-fed, no app GPU), single camera, watermark burned in by the **HAL** (`WatermarkRender` in `libbmmcamera_jni.so` via `bmmcameraserver`).
- Crash-safe: the live file is a continuously **fsync'd** `.mp4.cpy` (encoded stream) + a `.mp4_index` (per-frame offset/size/pts). Boot resumer `Mp4Reumser.resumeFrombadMp4()` rebuilds a clean `.mp4`. Power cut loses ~3 s.
- Overdrive uses plain MediaMuxer (moov-on-stop): a power cut loses the whole current segment. Crash-safety is **orthogonal** to the GPU work and can be added later (fsync+index or fragmented MP4).

### HAL watermark is not reachable
Speed overlay burn-in done by the factory is BYD-proprietary native code, gated to the `cameraserver` SELinux domain and BYD signing. An unsigned app cannot use it. Overdrive's overlay is a cheap app-side composite (~2 Hz) and is **not** the GPU cost; telemetry is also written to JSON/SRT sidecars.

### AI is safe to keep on raw
Disabling the recording dewarp does **not** affect recognition: motion detection and YOLO already run on the raw fisheye texture, not the dewarped recording.

## 6. GPU tuning experiments (config-only, live on car)

Goal: find which setting actually moves the GPU. Method: GPU clock distribution (no root for busy%), `byd_cam_daemon` (GL) + `media.codec` (encoder) CPU%.

| Setting changed | GPU clock | Result |
|---|---|---|
| Baseline (STANDARD/H265/15fps/fisheye 100) | ~470 MHz | reference |
| Fisheye correction 100 -> 0 | ~463 MHz | **no change** (shader runs dewarp at any strength) |
| FPS 15 -> 10 | ~484 MHz | **no change** (HAL floors at 16 fps) |
| Codec / Quality | n/a | encoder-side (Venus block), cannot touch GPU; needs recording restart |

**Conclusion:** no config lever reduces the GPU. The bottleneck is **resolution** (the mandatory 2560x1920 retile), which is the only knob with no config control (hardcoded per vehicle profile). The fix requires code.

## 7. The change: a Resolution control

A **separate** control (not a bundled "lite" switch), shared by recording + surveillance, default Native = no behavior change.

| Layer | File | What was added |
|---|---|---|
| Config | `app/.../config/UnifiedConfigManager.kt` | `recording.resolutionScale` (100/75/50) default 100; `getResolutionScale()` / `setResolutionScale()` |
| Pipeline | `app/.../surveillance/GpuSurveillancePipeline.java` | `loadResolutionScale()` + `scaleEncoderDim()` (align to 32); scaled dims applied at encoder + recorder construction in `init()` and `reinitializeEncoder()`; new 4th param on `applyBatchedChange(..., Integer resolutionScale)` that forces a full reinit |
| API | `app/.../server/QualitySettingsApiHandler.java` | parse `resolutionScale` in POST (routes through the batched reinit), expose it in GET |
| UI | `assets/web/local/recording.html` | Resolution button group: Native / 1920x1440 / 1280x960 |
| UI | `assets/web/shared/recording.js` | config field, load, save, `setResolutionScale()`, active-state render |
| i18n | `assets/web/i18n/en.json` | `resolution`, `resolution_desc`, `res_native` |

How it works: changing the scale persists to config and triggers the existing encoder re-init path, which reads the new scale and rebuilds the encoder + mosaic recorder at the smaller dimensions. Lower resolution cuts the per-frame fragment count (shader), the encode load, and the eglSwap backpressure together.

**Build:** SUCCESSFUL (AGP 8.13 / Gradle 8.13, JDK 17 from Android Studio JBR). Output `app/build/outputs/apk/debug/app-arm64-v8a-debug.apk`.

**Estimated gain (not yet measured on car):** Moderate (1920x1440) ~halves Overdrive's GPU+encode work; Aggressive (1280x960 + frame logic) ~one-sixth. The fixed `mm-qcamera` ~0.7 core (four fisheye sensors) is unavoidable.

## 8. Historical deployment blocker (superseded)

The installed app is **release-signed** (signer `fab834c9`); the local build uses the debug keystore, so `adb install -r` fails with a signature mismatch, and the release keystore is not in the repo (`build.gradle.kts:197` reads it from `KEYSTORE_FILE`/`KEYSTORE_PASSWORD` env). Options:

- **A (recommended):** set the release keystore env vars, build a signed release APK, install in place (no data loss).
- **B:** push the branch, let CI build/sign, install via the normal flow.
- **C:** uninstall + install the debug build now (you re-grant accessibility/autostart afterward).

The resolution-control build is **not deployed**. The car still runs the original release v11.0.

This was the correct situation at the time of the investigation. Since then:

- the repo's release packaging path has been repaired,
- a local release-type APK was built and installed in place,
- and the update flow was changed so it no longer intentionally kills tunnel
  daemons during package replacement.

## 9. Backups (timestamp 20260613_014150, in `.backups/car-config/`)

- `overdrive_config_..._FULLBACKUP.json` - all settings incl. RoadSense calibration (`cal`, `calQuietCount`, `calVehicleKey`, `tileCursors`)
- `api_quality_*.json`, `api_unified_*.json` - live settings via API
- `app_identity_*.txt` + `overdrive_INSTALLED_release_*.apk` - exact working app for clean restore
- `roadsense_20260613_014150/` - RoadSense H2 databases (`h2.mv.db` road events, `labels_h2.mv.db`, `coverage.json`)

RoadSense persists to `/data/local/tmp/`, which an app uninstall does **not** wipe, so its accelerometer/road data survives every deploy path. The off-device copy is a second safety net.

## 10. Current state

- **Car:** settings restored to original (DRIVE_MODE, STANDARD, H265, fps 15, fisheye 100). SD card freed to 44 GB; recording working; factory DVR still disabled (unchanged). App = original release v11.0.
- **Code:** resolution control implemented and compiles; sits on the local working tree, **not committed or deployed**.
- **Pending:**
  1. Decide the deploy path (signing) and install the resolution build.
  2. Measure GPU at 1920x1440 and 1280x960 on the car (A/B against baseline).
  3. Optional follow-ups: port factory-style crash-safe recording (fsync+index or fragmented MP4); fix `externalCleanup` so the factory `Recorder/Normal` backlog can't refill the card; add a no-dewarp "fast retile" shader (smaller, secondary GPU win).

This "current state" section is also historical to the dates above. For the
live repo state, prefer the newer recording docs and recent git history.
