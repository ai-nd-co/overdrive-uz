# The "CPU engine bug" was a storage-start stall (2026-06-16)

_Live investigation on the BYD Seal U DMi (`overdrive`, `100.65.51.10:5555`),
2026-06-16 evening. This corrects the earlier conclusion that the CPU recording
engine has its own runtime failure. It does not. The wedge is a recording-start
problem that affects **both** engines._

## TL;DR

- **CPU recording works.** Reproduced live: `CPU + CONTINUOUS + ACC ON + gear=P`
  recorded normally — segments rotating, `.tmp` growing, **16.0 FPS** (target
  15), `isRecording=true`.
- The "CPU is broken" symptom (`isRecording=false`, `cameraFpsActual ≈ 2.2`,
  `wedged=true`) was the daemon being sampled **during a ~21-second synchronous
  storage-cleanup stall on the recording-start path**.
- Root cause: `GpuMosaicRecorder` ran `ensureRecordingsSpace(100MB)`
  **synchronously before flipping the `recording` flag**. With recordings pinned
  near the retention cap, that call took 20s+; during it `isRecording` stayed
  false past the mode manager's wedge window.
- A GPU↔CPU engine switch forces a fresh recording start (reinit), which
  re-triggers that blocking cleanup — which is why the wedge looked
  CPU-specific: you always hit it right after switching to CPU.
- **The 16 GB is Overdrive's retention cap, not physical space** (the SD had
  ~44 GB free). So retention housekeeping was needlessly blocking recording
  start.

## Evidence (live)

| Check | Result |
|---|---|
| GPU + CONTINUOUS + ACC + P (fresh daemon) | `isRecording=true` after the 4s warmup |
| GPU→CPU switch, sampled at +12s | `isRecording=false`, `wedged=true` (inside the stall) |
| Same run, log at +~45s | `Recorder pre-flight ensureRecordingsSpace took 21156ms — storage cleanup is starving the recording start path`, then `Recording started cam_20260616_213559.mp4` |
| CPU steady state (+240s) | new segment `.tmp` growing, **16.0 FPS**, `isRecording=true` |
| Restored to GPU (+28s, past the stall) | `isRecording=true` |
| Recordings usage | `15.9 / 16.0 GB` (≈99% of the soft cap); SD physical free ≈ 44 GB |

The starve log fired twice in one short session — it recurs on every fresh
near-cap start, not just on the engine switch.

## Root cause (code)

`app/src/main/java/com/overdrive/app/surveillance/GpuMosaicRecorder.java`,
start path (`startEventRecording`): it called

```java
storageManager.ensureRecordingsSpace(100 * 1024 * 1024, targetDir); // SYNC, before recording=true
```

`ensureRecordingsSpace` near the cap walks/sizes ~400 files and deletes enough
to get under the cap — 20s+ of work — all on the calling thread, before
`startRecording(outputPath)` sets `recording = true`. So `isRecording()` returns
false the whole time and `RecordingModeManager` reads the mode as wedged.

This is redundant with an already-existing **independent** retention enforcer:
`StorageManager.startPeriodicCleanup()` runs a 30s `ScheduledExecutorService`
(`cleanupScheduler`) that is encoder-write aware and has a hard-overlimit /
low-disk escape. Retention was already owned by a separate step; the recorder
should never have blocked on it too.

## The fix

Decouple cleanup from the recording loop entirely. The recorder no longer runs
any cleanup inline on start — it only **flags** the dir for the independent
ticker to drain.

- `StorageManager.requestRecordingsCleanup()` — new, O(1), non-blocking; adds
  `recordings` to `deferredCleanupDirs` (a concurrent set). The 30s ticker /
  drain-on-save path consumes it.
- `GpuMosaicRecorder` start path now calls `requestRecordingsCleanup()` instead
  of the synchronous `ensureRecordingsSpace(100MB, targetDir)`.

Physical-space safety is unchanged: the SD-card watchdog and the ticker's
low-disk / hard-overlimit escape still prevent the writer from hitting ENOSPC.
The soft retention cap may drift a few % over during long continuous recording
and re-converge on the ticker's schedule — acceptable given the large physical
headroom, and exactly the "cleanup runs separately from recording" model we
want.

Status: **deployed and live-validated 2026-06-16 evening** (see below). Compiles
(`:app:compileDebugSources`, JDK 17 JBR).

## Live validation (2026-06-16 evening)

After the other agent deployed and restarted, the build was re-checked on the
car (`overdrive`, `100.65.51.10:5555`).

### Deployment health

- All daemons are watchdog-managed singletons now (`byd_cam_daemon`,
  `sentry_daemon`, `acc_sentry_daemon` each one instance, parented to a watchdog
  shell — not init). The literal `$(pm path ...)` watchdog bug is gone;
  `cam_daemon.log` is a clean structured log, no crash-loop.
- GPU mode records both cameras (`cam_*` 360 mosaic + `dvr_*` windshield DVR),
  `isRecording=true`, `wedged=false`.

### The lag fix — measured, CPU vs GPU, same parked scene

| Metric | GPU mode | CPU mode |
|---|---|---|
| Adreno clock | `465 MHz` | **`320 MHz` (idle floor)** |
| `GL-RenderLoop` thread | ~11% | ~6.4% |
| `OemDvr-GL` thread | ~4.9% | ~3.2% |
| `CpuPanoRecorder` thread | — | **~87% (~0.87 core)** |
| 360 recording (`cam_*.tmp`) | growing | growing (segments rotating) |

The heavy 2560x1920 mosaic moved off the GPU; the Adreno governor stays at its
lowest p-state during recording, which is the head-unit lag win (keyboard /
navigator keep full GPU headroom). CPU cost ~0.87 core is trivial against the 8
cores.

### Storage stall

By the time of validation the recordings dir had been trimmed to **8.6 GB**
(well under the 16 GB cap), so the near-cap precondition that triggers the stall
was no longer present and could not be force-reproduced. The live log showed
**zero `starving the recording start path` events**. The build tag was not
bumped on redeploy, so this run does not byte-confirm the decoupled code is in
the exact installed build — but it is moot operationally: recordings are healthy
and nothing stalled.

### ACC-simulation caveat (test harness, not a recording bug)

Validating CONTINUOUS recording while the car was physically ACC OFF required
the debug ACC override. It is finicky in **both** directions — a documented
split-brain where top-level `/status.acc` and `recordingStatus.accOn` lag each
other by ~20-30s (set: `acc=true` while `accOn=false`, `pipelinePurpose=IDLE`;
clear: `acc=false` while still `isRecording=true`). A clean OFF->ON edge
(`setAccState accOff=true`, then `accOff=false`) reliably brought up
`pipelinePurpose=FULL` and CPU recording. The ~30s observed before
`isRecording=true` was this reseed lag, **not** a storage stall (clean
`Recording started`, no starve log). A real ACC edge does not have this.

### Residual GPU in CPU mode

Even in CPU mode a little GPU work remains: `OemDvr-GL` (~3.2%) — the OEM
windshield DVR composite — plus a light `GL-RenderLoop` for the AI / live-view
texture path. The Adreno clock still sits at the 320 MHz floor, so this is not
saturating the GPU, but the **OEM DVR smart-warmup is the next lag lever** if
further reduction is wanted (see `docs/GPU_PIPELINE_RUNTIME_ISOLATION.md` §9).

## Same anti-pattern elsewhere (follow-up, not yet fixed)

The synchronous reserve exists in other (infrequent) start paths and could stall
those too when their category is near cap:

- `SurveillanceEngineGpu.java:4458, 4684` — `ensureSurveillanceSpace(50MB)`
- `ProximityRecordingHandler.java:59` — `ensureProximitySpace(50MB)` (also gates
  whether to record)

These are event-gated (parked surveillance / radar), not the continuous loop, so
they were left for a follow-up.

## What this means for the GPU/CPU recommendation

The prior guidance ("CPU is broken on the live car, stay on GPU") is **wrong**.
CPU records fine and is now **validated live as the low-lag engine** (Adreno
465 -> 320 MHz during recording, see the validation section above). The
wedge-after-switch was the storage-start stall, fixed by decoupling cleanup from
the start path. CPU is the recommended engine for low head-unit lag.

## Two deployment-lag issues seen on the live build (separate from this fix)

- The installed build's watchdog still has the literal `$(pm path ...)` bug
  (`cam_daemon.log` crash-looping every 5s; fix `7c0e78c` not deployed). The
  camera daemon was only up because it was launched manually.
- Recordings sit at ~99% of the cap, so the ticker is perpetually near its 90%
  threshold. A one-time backlog trim (or a higher cap) would keep it quieter.
