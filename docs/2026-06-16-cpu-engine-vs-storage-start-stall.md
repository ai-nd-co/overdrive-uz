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

Status: code complete, compiles (`:app:compileDebugSources`, JDK 17 JBR).
**Not yet deployed / live-validated** — needs a build on the car to confirm the
wedge is gone after a fresh start / engine switch.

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
CPU records fine. The wedge-after-switch is the storage-start stall above and is
fixed in repo. Once deployed and validated, CPU is usable as the low-lag engine.
Until the fix is on the car, the operational workaround is simply: after a fresh
start or an engine switch, wait ~25s past the storage stall before judging
whether recording started.

## Two deployment-lag issues seen on the live build (separate from this fix)

- The installed build's watchdog still has the literal `$(pm path ...)` bug
  (`cam_daemon.log` crash-looping every 5s; fix `7c0e78c` not deployed). The
  camera daemon was only up because it was launched manually.
- Recordings sit at ~99% of the cap, so the ticker is perpetually near its 90%
  threshold. A one-time backlog trim (or a higher cap) would keep it quieter.
