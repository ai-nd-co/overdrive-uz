# Overdrive Recording Logic — How It Actually Works

_Plain-language map of when Overdrive records, what it records, and how recordings are categorized. Based on a code investigation of `RecordingModeManager`, `GpuSurveillancePipeline`, `RecordingsIndex`, `OemDashcamPipeline`, and the camera pipeline. Blunt, with file:line. Read this before touching recording behavior._

---

## Status update (2026-06-15)

- The UI wording for **CONTINUOUS** vs **DRIVE_MODE** now explicitly says that
  these are **ACC-on** modes only, and that `CONTINUOUS` records while parked
  in `P` as long as ACC stays on.
- The **CPU recording cold-start bug** described below was fixed in the repo.
  If an installed build still wedges at `formatAvailable=false`, it predates
  that fix.
- **Surveillance-time OEM DVR clips** (`dvr_*`) are now re-bucketed into
  Sentry when a same-timestamp `event_*` clip exists, instead of always being
  shown under Normal.
- A newer live runtime note now exists at
  `docs/RUNTIME_REINSTALL_TROUBLESHOOTING.md`. That document covers the June
  16, 2026 reinstall session, including the watchdog-path issue, the
  re-authorization prompt, and the still-broken live CPU runtime path.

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

## 4. The recordings list filter (Normal / Sentry / Proximity / Locked)

The UI filter buttons are **Sentry / Normal / Proximity / Locked** (`assets/web/local/events.html:1888-1892`) — "Normal" is the "dashcam" one. Type categorization is **purely by filename prefix** (`RecordingsIndex.java:1198-1231`):

| Prefix | DB `type` | Filter bucket | Meaning |
|---|---|---|---|
| `cam_*` / `cam2_*` … | `normal` | **Normal (dashcam)** | 360 mosaic recorded while ACC on (driving/continuous) |
| `dvr_*` | `oemDashcam` | **Normal** when standalone ACC-on clip; **Sentry** when a matching `event_*` timestamp exists | windshield DVR while ACC on, or mirrored forward-DVR saved alongside a surveillance event |
| `event_*` | `sentry` | **Sentry** | parked surveillance |
| `proximity_*` | `proximity` | **Proximity** | radar events |
| **anything else** | `normal` (fallback, `:1226-1230`) | **Normal** | **unmatched filename → defaults to dashcam** |

- **"Normal" intentionally merges `cam_*` (360) + ACC-on `dvr_*` (windshield)** — both are driving recordings.
- **Historical bug, now fixed in repo:** surveillance-time `dvr_*` files used to be folded into Normal even when they clearly belonged to the same parked event as an `event_*` clip. The indexer now correlates by timestamp and buckets those clips with Sentry.
- **Still true:** any filename that matches none of the known patterns still falls back to `type=normal` (`:1226-1230`). That is a separate catch-all behavior, not the sentry DVR bug above.

**Locked** is an orthogonal filter, not a type. It selects clips the user has pinned so retention never deletes them (`?locked=true`), and stacks with everything else. A lock is a zero-byte `<name>.mp4.lock` marker beside the clip (durable truth), mirrored into the index `locked` column for fast filtering. Both reapers (`StorageManager.ensureSpace`, `HardwareEventRecorderGpu.cleanupOldSegments`) skip a clip when its marker exists — a pure `File.exists()` check that holds even if the index is down. Toggle via `POST /api/recordings/<name>/lock|unlock`. Manual delete is still allowed (with a stronger confirm); only auto-cleanup is blocked. Full writeup: `docs/2026-06-17-recording-lock-feature.md`.

## 5. Historical bug: 360 fails to record while driving (CPU engine cold-start)

This was the live failure on older CPU-engine builds ("it doesn't record the
360 while driving"):

- On a **fresh daemon start in CPU mode**, the camera opens (`PanoramicCameraGpu` constructor path) **~2 s before** `GpuSurveillancePipeline.initCpuRecorder` registers the `cpuRecorder`. So `startCameraViaAvmReflection` sees `cpuRecorder == null`, takes the GPU/SurfaceTexture branch, and **never starts the NV21 callback** that feeds the CPU recorder.
- Result: no CPU frames → the byte-buffer encoder never publishes a format → `startRecording` hits `formatAvailable=false` → `RecordingModeManager` enters wedge-retry backoff and gives up. Symptom: `startRecording(... formatAvailable=false currentMode=IDLE)` + `Wedge retry deferred … failures=N`.
- **Old workaround:** toggle `recordingEngine` GPU→CPU once (forces `reopenCamera` after the recorder is registered → CPU path engages).
- **Repo status:** fixed. The CPU recorder is now wired before `camera.start()` on cold start, and the auto-start path goes through the normal `startRecording()` deferral logic. The GPU engine never had this defect.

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
2. **Either engine records** (corrected 2026-06-16). CPU works (reproduced live at 16 FPS); the earlier
   "CPU wedges at ~2.2 fps" was a storage-start stall, not an engine fault — see §8. Use `CPU` for the
   low-lag path once the start-stall fix is on the car; `GPU` is fine meanwhile.
3. **Set OEM Dashcam mode = smart/continuous** to record the 5th (windshield) camera as `dvr_*.mp4`.
4. **Keep the indexer correlation fix** (§4) so surveillance-time forward DVR clips stay under Sentry instead of being hidden in Normal.

## 8. Live caveat (June 16, 2026) — CORRECTED, this was a storage-start stall, not a CPU bug

Originally this section reported that `CPU + CONTINUOUS + ACC ON + gear=P` stayed
unhealthy (`isRecording=false`, FPS ≈ 2.2) while GPU recovered. **Re-investigated
the same evening: that was a misdiagnosis.**

- CPU recording works — reproduced live at 16 FPS, segments rotating.
- The `isRecording=false` / ~2.2 fps window was the daemon sampled **during a
  ~20s synchronous `ensureRecordingsSpace` stall on the recording-start path**,
  because recordings were pinned at ~99% of the 16 GB retention cap.
- A GPU↔CPU switch forces a fresh recording start that re-triggers the stall, so
  it only *looked* CPU-specific. GPU hits the same stall on a fresh near-cap
  start.

Fixed in repo by decoupling cleanup from the recording loop
(`StorageManager.requestRecordingsCleanup()` + the independent 30s ticker).
Full writeup: `docs/2026-06-16-cpu-engine-vs-storage-start-stall.md`.
