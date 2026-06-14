# Overdrive Recording Logic — How It Actually Works

_Plain-language map of when Overdrive records, what it records, and how recordings are categorized. Based on a code investigation of `RecordingModeManager`, `GpuSurveillancePipeline`, `RecordingsIndex`, `OemDashcamPipeline`, and the camera pipeline. Blunt, with file:line. Read this before touching recording behavior._

---

## 1. The modes (what decides if it records)

`RecordingModeManager.java:46-51` defines the modes:

| Mode | Records | Gate |
|---|---|---|
| **NONE** | nothing | pipeline idle |
| **CONTINUOUS** | back-to-back segments **whenever ACC is ON** | ACC on — **no gear/speed gate** |
| **DRIVE_MODE** | back-to-back segments **only when in a driving gear** | ACC on **AND** gear ∈ {D,R,S,M,N} (`isDrivingGear()`, `:824-831`). **Does NOT record in P.** |
| **PROXIMITY_GUARD** | event-gated | ACC on, non-P gear, fires only on ADAS radar proximity |
| **SURVEILLANCE** (ACC off) | event-gated | motion/actor detection while parked & off |

> **The CONTINUOUS vs DRIVE_MODE distinction is the #1 source of "why isn't it recording while parked":**
> - **CONTINUOUS** = records the entire time the car is on (Park or Drive). This is what most people mean by "always record when the car is on."
> - **DRIVE_MODE** = records only when the gear is in a driving position. **Sitting in Park with the engine running records NOTHING** until you shift out of P.
> No speed gate exists in either mode — DRIVE_MODE records while stationary in D (e.g. at a light; Auto-Hold reports gear N, still counts as driving). The gate is **gear**, not motion (`:1719-1743`).

## 2. ACC (car power) state machine

`RecordingModeManager.onAccStateChangedLocked` (`:1507-1668`):

| ACC | Gear | Active mode = CONTINUOUS | Active mode = DRIVE_MODE |
|---|---|---|---|
| **ON** | P | **records (continuous)** | **idle** — waits for gear change |
| **ON** | D/R/S/M/N | records (continuous) | records (continuous) |
| **OFF** | any | **stops** → surveillance (motion-gated) | **stops** → surveillance (motion-gated) |

- **ACC ON** → `activateModeWithWarmup()` (`:1667`) → AVC HAL warmup (`:1097`, 4 s) → `activateMode()` → `pipeline.startRecording()`.
- **ACC OFF** → recording stops (`:1592-1645`); `GpuSurveillancePipeline` flips `currentMode = SURVEILLANCE` (`GpuSurveillancePipeline.java:143-150`); the pipeline stays alive and `SurveillanceEngineGpu` arms motion detection. Recording is then **event-gated** (motion/actor), NOT continuous.

**This matches the desired behavior** ("continuous when ACC on, event-only when ACC off") — **provided the mode is CONTINUOUS** (or DRIVE_MODE while actually in gear). DRIVE_MODE + parked-in-P = no recording.

## 3. What gets recorded — the cameras and files

Overdrive can record **5 cameras across 2 files** when fully configured:

| Source | Recorder | File | Dir |
|---|---|---|---|
| **4 surround / 360 (the AVM pano)** | `GpuMosaicRecorder` (GPU) **or** `CpuPanoRecorder` (CPU engine) → `HardwareEventRecorderGpu` | `cam_<ts>.mp4` (2560x1920 2x2 mosaic) | `…/recordings/` |
| **Windshield / forward DVR (5th camera)** | `OemDashcamPipeline` (separate AVMCamera open) | `dvr_<ts>.mp4` (1080p passthrough) | `…/recordings/` (shared) |
| Surveillance event (ACC off) | `SurveillanceEngineGpu` (`:4469`) | `event_<ts>.mp4` | `…/surveillance/` |
| Proximity/radar event | `ProximityRecordingHandler` | `proximity_<ts>.mp4` | `…/proximity_events/` |

- The **360 mosaic** (`cam_*.mp4`) is the 4 fisheyes retiled to 2x2 (`GpuMosaicRecorder.java:20-31`).
- The **5th windshield camera** is recorded **only if the OEM Dashcam mode is "smart" or "continuous"** (not "off") — `OemDashcamMirror.java:10-29`. "smart" mirrors the pano lifecycle; "continuous" runs independently. **If OEM mode is off, the 5th camera is not recorded at all.**
- Optionally the windshield can ALSO be composited into the top 30% band of the 360 mosaic (`recordLayout=1` / `DASHCAM_SPLIT=0.70`, `GpuMosaicRecorder.java:322`); default `recordLayout=0` is the plain 2x2 with no windshield band.
- Concurrent pano+OEM encode is bitrate-budget-capped against the Venus block (`OemDashcamPipeline.java:802-864`).

## 4. The recordings list filter (Normal / Sentry / Proximity)

The UI filter buttons are **Sentry / Normal / Proximity** (`assets/web/local/events.html:1888-1891`) — "Normal" is the "dashcam" one. Categorization is **purely by filename prefix** (`RecordingsIndex.java:1198-1231`):

| Prefix | DB `type` | Filter bucket | Meaning |
|---|---|---|---|
| `cam_*` / `cam2_*` … | `normal` | **Normal (dashcam)** | 360 mosaic recorded while ACC on (driving/continuous) |
| `dvr_*` | `oemDashcam` | **Normal (dashcam)** — folded in | windshield DVR while ACC on |
| `event_*` | `sentry` | **Sentry** | parked surveillance |
| `proximity_*` | `proximity` | **Proximity** | radar events |
| **anything else** | `normal` (fallback, `:1226-1230`) | **Normal** | **unmatched filename → defaults to dashcam** |

- **"Normal" intentionally merges `cam_*` (360) + `dvr_*` (windshield)** (`:1068-1072`) — both are "driving" recordings, so this is correct: Normal is meant to show exactly the 360 + DVR recorded while driving.
- **BUG — why surveillance/wrong files leak into "Normal":** any file whose name doesn't match the four patterns **silently defaults to `type=normal`** (`:1226-1230`). So a surveillance/event file written with a slightly-off name (or any stray `.mp4`) appears under the dashcam filter. Fix: tighten categorization (match on directory + a robust prefix), don't default unknowns to `normal`.

## 5. Known bug: 360 fails to record while driving (CPU engine cold-start)

This is the live failure ("it doesn't record the 360 while driving"):

- On a **fresh daemon start in CPU mode**, the camera opens (`PanoramicCameraGpu` constructor path) **~2 s before** `GpuSurveillancePipeline.initCpuRecorder` registers the `cpuRecorder`. So `startCameraViaAvmReflection` sees `cpuRecorder == null`, takes the GPU/SurfaceTexture branch, and **never starts the NV21 callback** that feeds the CPU recorder.
- Result: no CPU frames → the byte-buffer encoder never publishes a format → `startRecording` hits `formatAvailable=false` → `RecordingModeManager` enters wedge-retry backoff and gives up. Symptom: `startRecording(... formatAvailable=false currentMode=IDLE)` + `Wedge retry deferred … failures=N`.
- **Workaround:** toggle `recordingEngine` GPU→CPU once (forces `reopenCamera` after the recorder is registered → CPU path engages).
- **Fix (todo):** register `cpuRecorder` **before** `camera.start()` in the cold-start path (`init()`), or force a `reopenCamera` after `initCpuRecorder` on cold start. The GPU engine does not have this defect.

## 6. Other blocking gates on `startRecording` (DRIVE_MODE)

From `GpuSurveillancePipeline.startRecording` (~`:2361`) and `RecordingModeManager`:

| Gate | Effect | Recovery |
|---|---|---|
| AVC warmup stuck (`:1097`) | worker pinned | `resyncFromHardware` force-clears after 30 s |
| `pipeline.isRunning()==false` mid-teardown | start skipped | resync ticker retries (30 s) |
| `formatAvailable==false` | recording deferred | format-available listener re-triggers (the CPU cold-start bug above lands here) |
| storage not write-ready (USB mounting) | deferred | `scheduleStorageReadyRetry()` |
| segment-rotation grace window | `isRecording()` flickers false between segments | wedge ticker grace-windows it (acknowledged-incomplete) |

## 7. To make it do what you want

1. **Set mode = CONTINUOUS** (not DRIVE_MODE) so it records while parked with the engine on, not just while in gear.
2. **Fix the CPU cold-start bug** (§5) so the 360 records on boot without a manual toggle.
3. **Set OEM Dashcam mode = smart/continuous** to record the 5th (windshield) camera as `dvr_*.mp4`.
4. **Tighten recordings categorization** (§4) so only `cam_*`+`dvr_*` show under "Normal" and surveillance stays in "Sentry".
