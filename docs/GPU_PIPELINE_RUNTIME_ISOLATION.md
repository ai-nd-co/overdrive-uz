# OverDrive GPU Pipeline Runtime Isolation

Live runtime notes from the June 16, 2026 daemon-isolation session on the BYD
Seal U DMi (`overdrive`, `100.65.51.10:5555`).

This document answers a narrow question:

> **Which live process or state transition is actually responsible for GPU-heavy lag?**

It is intentionally separate from the older historical lag write-up in
`docs/LAG_AND_GPU_INVESTIGATION.md`, which mixes earlier SD-card, recording,
and architecture findings.

## Repo follow-up (2026-06-16)

The current repo now includes a mitigation based on the findings below:

- blind-spot can start a **blind-spot-only** pipeline purpose
- the heavy recorder path can remain off until recording/surveillance truly
  needs it
- runtime status now exposes:
  - `pipelinePurpose`
  - `fullPipelineReady`
  - `recorderRenderActive`

So the observations in this document are still useful, but the intended runtime
shape has changed: blind-spot should no longer need to imply a full recorder
pipeline by design.

### Live validation update (2026-06-16, Seal U)

The new blind-spot path was validated on the live car after deployment:

- from `recording.mode=NONE` + `stopall`, `POST /api/bs/enable` now cold-started
  into:
  - `pipelinePurpose=BLINDSPOT_ONLY`
  - `fullPipelineReady=false`
  - `recorderRenderActive=false`
- with the lane armed but hidden, GPU stayed at the low floor:
  - GPU clock `320 MHz`
  - `/api/performance.gpu.source = "frequency-ratio"`
- a real fallback bug was found and fixed during validation:
  - on this car `odAvailable=false`
  - stitched views `7/8` fall back to plain side views `4/2`
  - auto-position originally only reacted to `7/8`
  - it now follows the semantic side correctly even on the `4/2` fallback
- auto-position was then re-validated live:
  - left/debug side -> `x=24`
  - right/debug side -> `x=1032`
  - row stayed top (`y=24`)

---

## 1. The debugging rule that mattered most

When doing live process isolation on the car, there are two daemons that must be
treated as **remote-debugging critical infrastructure**:

| Process | Why it must survive |
|---|---|
| `tailscaled` | Keeps the car reachable over Tailscale |
| `adbd` | Keeps wireless ADB alive |

Do **not** kill them during process-isolation experiments.

---

## 2. What we tested

### Hypothesis matrix

| Suspect | Why it was plausible | Result |
|---|---|---|
| `sentry_daemon` | Duplicate sentry daemons existed earlier and could have been wasting resources | **Not the GPU eater** |
| idle `byd_cam_daemon` | Main OverDrive daemon; owns the pano/camera stack | **CPU-heavy but not GPU-heavy by itself** |
| pano pipeline running (`pipelineRunning=true`) | Owns active panoramic camera processing | **Yes — this is the GPU-heavy state** |

---

## 3. Safe commands used

All commands below assume Git Bash on Windows:

```bash
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'
CAR='-s 100.65.51.10:5555'
```

### 3.1 Critical remote path sanity check

```bash
adb $CAR shell 'ps -A | grep -E "adbd|tailscaled" | sed -n "1,10p"'
```

### 3.2 Process / GPU snapshot

```bash
adb $CAR shell '
ps -A | grep -E "byd_cam_daemon|mm-qcamera-daemon|surfaceflinger|sentry_daemon|acc_sentry_daemon" | sed -n "1,20p"
echo ---
cat /sys/class/kgsl/kgsl-3d0/gpuclk 2>/dev/null
echo ---
top -n 1 -b | grep -E "byd_cam_daemon|mm-qcamera-daemon|surfaceflinger|sentry_daemon|acc_sentry_daemon" | sed -n "1,12p"
'
```

### 3.3 Start only `byd_cam_daemon` manually

```bash
adb $CAR shell '
APK=$(pm path com.overdrive.app 2>/dev/null | head -n 1 | sed "s/^package://")
LIB=$(dirname "$APK")/lib/arm64
OUT=/storage/emulated/0/Android/data/com.overdrive.app/files
rm -f /data/local/tmp/camera_daemon.disabled /data/local/tmp/camera_daemon.lock /data/local/tmp/cam_manual_measure.log 2>/dev/null
CLASSPATH=/system/framework/bmmcamera.jar:$APK \
app_process -Djava.library.path=$LIB:/system/lib64:/vendor/lib64:/product/lib64:/odm/lib64 \
  /system/bin --nice-name=byd_cam_daemon \
  com.overdrive.app.daemon.CameraDaemon $OUT $LIB \
  > /data/local/tmp/cam_manual_measure.log 2>&1 &
'
```

### 3.3a If the launching shell drops, do NOT panic

During live validation, the shell that launched `byd_cam_daemon` sometimes
returned early or disconnected before any trailing verification command ran.
That pattern alone is **not** evidence of failure.

Use this immediate follow-up instead:

```bash
adb $CAR get-state
adb $CAR shell 'ps -A | grep -E "byd_cam_daemon|adbd|tailscaled"'
adb $CAR shell 'sed -n "1,80p" /data/local/tmp/cam_manual_validate.log 2>/dev/null || true'
adb $CAR shell 'curl -s http://127.0.0.1:8080/status | head -c 900; echo'
```

If the process is present and the log begins with `=== CAMERA DAEMON STARTING ===`,
the launch succeeded.

### 3.4 Force the pano pipeline on (without recording)

```bash
adb $CAR shell 'curl -s -X POST http://127.0.0.1:8080/api/bs/enable'
adb $CAR shell 'curl -s http://127.0.0.1:8080/api/bs/state'
adb $CAR shell 'curl -s http://127.0.0.1:8080/status'
```

### 3.5 Capture performance API snapshot

```bash
adb $CAR shell '
curl -s -X POST http://127.0.0.1:8080/api/performance/connect \
  -H "Content-Type: application/json" \
  -d "{\"clientId\":\"gpu-isolation\"}" >/dev/null
curl -s http://127.0.0.1:8080/api/performance
curl -s -X POST http://127.0.0.1:8080/api/performance/disconnect \
  -H "Content-Type: application/json" \
  -d "{\"clientId\":\"gpu-isolation\"}" >/dev/null
'
```

### 3.6 Return to low-GPU baseline

```bash
adb $CAR shell '
curl -s -X POST http://127.0.0.1:8080/api/bs/disable >/dev/null 2>&1 || true
touch /data/local/tmp/camera_daemon.disabled 2>/dev/null
for p in /proc/[0-9]*; do
  pid=${p##*/}
  cmd=$(tr "\000" " " < "$p/cmdline" 2>/dev/null)
  case "$cmd" in
    *byd_cam_daemon*|*start_cam_daemon.sh*) kill -9 "$pid" 2>/dev/null ;;
  esac
done
'
```

---

## 4. What we observed

### 4.1 `sentry_daemon` is not the GPU eater

At one point, `byd_cam_daemon` was already absent and only `sentry_daemon`
remained from the OverDrive side. In that state:

- GPU clock was `320000000` (`320 MHz`)
- killing `sentry_daemon` did **not** materially lower GPU further

**Conclusion:** `sentry_daemon` is not the GPU-heavy component.

---

### 4.2 Idle `byd_cam_daemon` is CPU-heavy, but not GPU-heavy

After starting only `byd_cam_daemon`, but before forcing the pano pipeline:

- `byd_cam_daemon` appeared and consumed significant CPU
  - live `top`: around `237%`
  - `/api/performance.cpu.app`: around `295.4`
- but GPU stayed low:
  - GPU clock: `320 MHz`
  - `/api/performance.gpu.usage`: `49.2`
  - `/api/performance.gpu.source`: `frequency-ratio`
- runtime state stayed idle:
  - `pipelineRunning=false`
  - `gpuSurveillance=false`
  - `viewing=[]`
  - `active=[]`

**Conclusion:** the daemon process existing is not enough to explain GPU lag.

---

### 4.3 The real GPU jump happens when the pano pipeline starts

To isolate the actual expensive transition, we used:

```bash
curl -s -X POST http://127.0.0.1:8080/api/bs/enable
```

This route cold-starts the pano pipeline asynchronously before arming the blind-spot
lane (`StreamingApiHandler.handleBsEnable()` calls `ensurePanoStartedNonBlocking(...)`).

Observed live immediately after:

- `/status.recordingStatus.pipelineRunning = true`
- `/status.gpuSurveillance = true`
- `/status.viewing = [1,2,3,4]`
- `/status.active = [1,2,3,4]`
- `/api/performance.gpu` jumped to:
  - `usage = 92.3`
  - `freqMhz = 600`
  - `source = "frequency-ratio"`

**Conclusion:** this is the GPU-heavy state. The expensive thing is not the daemon
shell or the control process — it is the active pano/camera pipeline.

---

## 5. What we proved about blind-spot rendering

The hidden-lane render gating patch is working.

With blind-spot armed but not visible:

```json
{
  "enabled": true,
  "running": true,
  "visible": false,
  "panoPipelineRunning": true,
  "laneArmed": true,
  "renderingActive": false
}
```

That means:

- blind-spot lane is **armed**
- overlay is **hidden**
- PASS 1C blind-spot rendering is **not currently active**

So the hidden blind-spot lane itself is no longer the always-on GPU sink.

---

## 6. ACC-ON simulation caveat (June 16, 2026)

When the physical car is still ACC OFF, the localhost TCP debug command:

```bash
printf '{"cmd":"setAccState","accOff":false}\n' | nc 127.0.0.1 19876
```

is useful, but only with an important limitation:

> it can fire the daemon's ACC-ON side-effect chain, but it does **not**
> override the later hardware truth probe forever.

### What we reproduced live

Two distinct behaviors showed up:

| Case | What happened |
|---|---|
| plain `setAccState(accOff=false)` while `lastDispatchedAccIsOff` already remembered `ON` | `CameraDaemon.onAccStateChanged(false)` short-circuited as a duplicate, refreshed `AccMonitor`, and **did not** re-run the full recording-mode side effects |
| forced `OFF -> ON` edge | full ACC-ON chain ran, `pipelinePurpose=FULL` came up, then ~3s later `RecordingModeManager` hardware re-sync flipped the system back to ACC OFF because the real car was still off |

### The split-brain symptom

This produced a very specific inconsistent state:

- top-level `/status.acc = true`
- `/status.recordingStatus.accOn = false`

That means:

- `AccMonitor` believed ACC was ON
- but `RecordingModeManager` had not been reseeded yet

The practical effect is that a naive one-shot ACC-ON simulation can look
"successful" from the top-level status field while recording still does not
activate.

### Exact live proof

After a plain `setAccState(accOff=false)` run:

```text
TCP received: {"cmd":"setAccState","accOff":false}
onAccStateChanged: no-op (already ON, duplicate IPC / heartbeat)
ACC state updated via IPC: accOn=true, sentryMode=false
```

and `/status` simultaneously showed:

```json
"acc": true,
"recordingStatus": {
  "accOn": false,
  "configuredMode": "CONTINUOUS",
  "modeActive": false
}
```

After a forced `OFF -> ON` edge:

```text
ACC state changed: ON (exiting sentry)
RecordingModeManager: ACC state changed: ON (mode=CONTINUOUS, wasOn=false, modeActive=false)
...
HW probe disagrees with AccMonitor (ipc=true, hw=false, level=0) — write-through
RecordingModeManager: ACC state changed: OFF (mode=CONTINUOUS, wasOn=true, modeActive=false)
```

### What this means for future lag measurements

If the goal is:

> "measure sustained ACC-ON pressure while the real car is parked / ACC OFF"

then the current debug command is only good for:

- a **short transient measurement window** immediately after the forced edge
- validating that wake-launch and other ACC-ON side effects fire

It is **not** enough for a long-running fake-drive benchmark, because the
hardware re-sync path wins.

### Recommended measurement pattern

Use this sequence when the real car is physically ACC OFF:

```bash
# 1. Force a clean edge
printf '{"cmd":"setAccState","accOff":true}\n'  | nc 127.0.0.1 19876
sleep 1
printf '{"cmd":"setAccState","accOff":false}\n' | nc 127.0.0.1 19876

# 2. Sample immediately (1-2s window)
curl -s "http://127.0.0.1:8080/api/performance/ui-debug-window?ms=1500"
curl -s "http://127.0.0.1:8080/status"
```

Use that to answer:

- did the full ACC-ON chain run?
- how hot did the pipeline get in the first second?

Do **not** assume the system will stay in that simulated state for minutes
unless we add a dedicated debug override in code.

### Follow-up: debug override implemented and validated

The repo now contains that dedicated override.

#### Command surface

```bash
# Default temporary override (120s) + forced redispatch
printf '{"cmd":"setAccState","accOff":false}\n' | nc 127.0.0.1 19876

# Optional custom TTL
printf '{"cmd":"setAccState","accOff":false,"ttlMs":180000}\n' | nc 127.0.0.1 19876

# Clear immediately and return to hardware truth
printf '{"cmd":"clearAccOverride"}\n' | nc 127.0.0.1 19876
```

#### Runtime visibility

`/status` now reports:

```json
"accDebugOverride": {
  "active": true,
  "accOn": true,
  "remainingMs": 109827,
  "source": "tcp:setAccState"
}
```

This makes it obvious whether the daemon is still in the simulated state or has
returned to real hardware truth.

#### What changed in behavior

- `RecordingModeManager.queryAccStateFromHardware()` now respects the temporary
  debug override instead of immediately writing the physical ACC-OFF state back
  into `AccMonitor`
- `AccMonitor.probeAccState()` also respects the same override, so daemon-side
  watchdogs and recovery probes no longer undo the simulation from another path
- the TCP `setAccState` command forces redispatch even when
  `lastDispatchedAccIsOff` would otherwise treat the target state as a duplicate

#### Live validation (real car, physical ACC still OFF)

After a plain simulated ACC ON and a 70-second wait:

| Signal | Live value |
|---|---|
| `/status.acc` | `true` |
| `/status.recordingStatus.accOn` | `true` |
| `pipelineRunning` | `true` |
| `pipelinePurpose` | `FULL` |
| `fullPipelineReady` | `true` |
| `recorderRenderActive` | `true` |
| override remaining | ~44s at the 70s sample |

This proves the simulated ACC-ON state now stays in effect long enough for
real soak measurements.

#### Immediate post-clear validation

After:

```bash
printf '{"cmd":"clearAccOverride"}\n' | nc 127.0.0.1 19876
```

and a short wait, the car returned to:

- `acc=false`
- `recordingStatus.accOn=false`
- `pipelinePurpose=IDLE`
- GPU clock `320 MHz`

So the override does not wedge the daemon into a fake forever-ON state.

---

## 7. Sustained simulated ACC-ON measurements (June 16, 2026)

With the new temporary override active and the real car still parked:

### ACC ON only

| Metric | Live value |
|---|---|
| `pipelinePurpose` | `FULL` |
| `recorderRenderActive` | `true` |
| `cpu.app` | `153.9` |
| `gpu.freqMhz` | `465` |
| `gpu.usage` | `71.5` (`frequency-ratio`) |
| `ui foreground` | `ru.yandex.yandexnavi` |
| `gfxinfo.hasFrameSamples` | `false` |

Interpretation:

- the simulated ACC-ON path does keep the full OverDrive pipeline hot
- daemon CPU remains materially elevated
- in the sampled 2-second window, Yandex did **not** produce foreground UI
  frame samples, so this snapshot cannot yet prove foreground-app jank

### ACC ON + blind-spot debug preview visible

Blind-spot state reported:

```json
{
  "enabled": true,
  "running": true,
  "visible": true,
  "laneArmed": true,
  "renderingActive": false,
  "pipelinePurpose": "FULL",
  "recorderRenderActive": true,
  "triggerSource": "debug"
}
```

And the matching sample was:

| Metric | ACC ON only | ACC ON + BS preview |
|---|---:|---:|
| `cpu.app` | `153.9` | `164.3` |
| `gpu.freqMhz` | `465` | `465` |
| `gpu.usage` | `71.5` | `71.5` |

### Important note

The visible blind-spot preview did **not** materially increase the already-hot
full-pipeline sample in this run.

However, there is a follow-up inconsistency worth auditing:

> `visible=true` and `laneArmed=true`, but `renderingActive=false`

That suggests `renderingActive` may currently mean
"extra PASS 1C blind-spot work is active" rather than
"the user can see the native blind-spot card". Keep that in mind when
interpreting the state payload.

---

## 8. Idle daemon lag finding: `StorageCleanupAsync` dominates parked-idle CPU

After the ACC override landed, we finally got a clean daemon-idle sample:

- simulated `ACC ON`
- `recording.mode = NONE`
- `pipelinePurpose = IDLE`
- `isRecording = false`

In that state, the 5-second thread-delta sample showed:

| Thread | CPU delta over 5s |
|---|---:|
| `StorageCleanupA` (`StorageCleanupAsync`) | `992 ticks` |
| `HeapTaskDaemon` | `57 ticks` |
| `BydDataPoll` | `4 ticks` |
| `GearPoll` | `3 ticks` |

This is the strongest parked-idle daemon finding so far:

> the main steady background CPU consumer was **storage cleanup**, not the
> camera/blind-spot path and not the lightweight telemetry pollers.

### Why cleanup stays busy

Live storage state on the car:

| Metric | Value |
|---|---:|
| recordings total | `64.1 GB` |
| recordings cap | `15.3 GB` |
| free space | `6.1 GB` |

And the actual file mix inside `/storage/C49E-18FF/Overdrive/recordings`:

| Type | Count | Approx bytes |
|---|---:|---:|
| `cam_*.mp4` | `173` | `4,513,471,959` |
| `dvr_*.mp4` | `1709` | `49,763,031,422` |

### Root cause in code

`StorageManager` size accounting already treats `dvr_*.mp4` as part of the
recordings category through `auxiliaryPrefixesForCategory("recordings")`.

But the main reaper loop in `ensureSpace("recordings", ...)` was still filtering
anchors with:

- `name.startsWith("cam")`

instead of the category-aware helper that also accepts `dvr_`.

That means:

1. cleanup sees the recordings dir as massively over limit
2. async cleanup wakes repeatedly
3. but the biggest class of files (`dvr_*.mp4`) is not eligible for deletion
4. so cleanup burns CPU / I/O without converging

### Fix prepared in repo

The repo now has a fix that makes the recordings cleanup path treat `dvr_*.mp4`
as real recordings for:

- candidate selection
- file counting

Commit:

- `0bd40ed` `fix(storage): reap dvr recordings in retention cleanup`

### Important deployment note

That fix is logically correct, but deploying it will allow the cleaner to begin
deleting old `dvr_*.mp4` files until the recordings directory converges toward
the configured cap.

Treat that as an intentional retention-policy change on the live car, not a
purely observational debug patch.

### Smaller safe companion fix

We also found and fixed a lower-risk inconsistency:

- `PerformanceMonitor` was designed as on-demand
- but `CameraDaemon` still started it unconditionally at daemon boot

Commit:

- `00b6e4c` `fix(debug): keep performance monitor on-demand`

That fix was deployed first because it carries no retention / deletion risk.

### Live deployment follow-up (June 16, 2026)

After the user explicitly confirmed that the configured retention cap is valid,
the recordings-retention fix was deployed to the live car, followed by a
single-flight cleanup hardening pass.

Deployed commits:

- `0bd40ed` `fix(storage): reap dvr recordings in retention cleanup`
- `2d72afd` `fix(storage): make over-limit cleanup single-flight`

Observed result on the car:

| Metric | Before | After |
|---|---:|---:|
| normal recordings count | `2119` | `401` |
| normal recordings size | `64.92 GB` | `15.31 GB` |
| available space | `4.14 GB` | `44.46 GB` |
| recordings usage | `405%` | `95%` |

And the daemon returned to a clean idle state:

| Signal | Live value |
|---|---|
| `pipelinePurpose` | `IDLE` |
| `pipelineRunning` | `false` |
| `acc` | `false` |

The 5-second idle thread delta after convergence showed:

| Thread | CPU delta over 5s |
|---|---:|
| `StorageCleanupAsync` | `98 ticks` |

This is dramatically lower than the earlier pathological sample:

- before retention convergence: `StorageCleanupAsync ≈ 992 ticks / 5s`
- after convergence + single-flight: `StorageCleanupAsync ≈ 98 ticks / 5s`

Interpretation:

- the storage-retention bug was real
- once `dvr_*.mp4` became reapable, cleanup could finally converge
- the single-flight guard now prevents same-category over-limit protection from
  piling up duplicate work

### Post-convergence daemon behavior

After convergence, a **fresh daemon relaunch** gave a much cleaner profile.

#### Clean synthetic idle

With:

- simulated `ACC ON`
- `recording.mode = NONE`
- `pipelinePurpose = IDLE`
- `isRecording = false`

the 5-second thread delta was:

| Thread | CPU delta over 5s |
|---|---:|
| `labels_h2.mv.db` | `13 ticks` |
| `rdings_h2.mv.db` | `13 ticks` |
| `ve_soc_h2.mv.db` | `7 ticks` |
| `HeapTaskDaemon` | `7 ticks` |
| `GearPoll` | `5 ticks` |
| `BydDataPoll` | `3 ticks` |

`StorageCleanupAsync` was no longer the dominant consumer in this clean idle
shape. That means the earlier huge idle numbers were mostly the daemon chewing
through the over-limit backlog, not a permanently hot background design.

#### Simulated ACC ON + CONTINUOUS after cleanup

With storage already converged, the hot profile shifted back to the expected
camera/recorder stack:

| Thread | Typical CPU delta over 5s |
|---|---:|
| `GL-RenderLoop` | `127-161 ticks` |
| `OemDvr-GL` | `51-80 ticks` |
| `GpuEncoderDrain` | `31-34 ticks` |
| `MediaCodec_loop` | `21-23 ticks` |
| `StorageCleanup` | `~8 ticks` on a non-tick window |

This is the key refinement:

> once storage is under control, the remaining hot path during simulated
> driving is again the **GPU recording pipeline**, not cleanup.

#### Remaining cleanup nuance

Even after convergence, the periodic ticker still logs:

```text
Periodic cleanup: recordings at 15,9 GB/16,0 GB
```

roughly every 30 seconds because the recordings dir is still above the 90%
early-warning threshold. That means:

- cleanup is no longer runaway
- but it still performs periodic scans near the cap

The single-flight guard prevents duplicate same-category scans from piling up,
but the 90% threshold itself can still create small recurring bursts until
usage drifts lower.

---

## 9. OEM DVR warmup remains a major ACC-ON cost

After the storage issue was fixed, we ran a cleaner A/B on the live car with
simulated ACC ON:

| Scenario | Key threads over 5s |
|---|---|
| OEM config `recordingMode=smart` | `GL-RenderLoop 137`, `OemDvr-GL 54`, `GpuEncoderDrain 32/31`, `MediaCodec_loop 23/22` |
| OEM recording disabled | `GL-RenderLoop` disappeared from the top sample, `OemDvr-GL` disappeared, only light DB / binder / poll threads remained |

### Why that happens

In `OemDashcamApiHandler`, the current `smart` policy effectively keeps the OEM
pipeline warm whenever:

- `recordingMode = smart`
- `accOn = true`

even if the pano path is not actively writing a clip yet.

That means the current behavior is closer to:

> "keep OEM DVR warm for all ACC ON time"

than:

> "follow actual pano recording and active OEM viewing"

This is now the strongest likely **next optimization lever** once the daemon
startup issue is out of the way.

---

## 10. Daemon reliability findings that matter for lag work

Late in the same session we hit a user-visible daemon failure while the tablet
felt laggy:

- app showed one daemon down
- `acc_sentry_daemon` watchdog was crash-looping

The exported log proved the generated watchdog script had a literal:

```text
'$(pm path com.overdrive.app ...)'
```

instead of a real shell command substitution. That made the watchdog believe
the APK path was permanently missing.

Fix now in repo:

- `7c0e78c` `fix(daemons): restore watchdog apk path resolution`

We also audited duplicate-daemon prevention and hardened the weak spots:

- `SentryDaemon` now has a real file-lock singleton
- `DaemonLauncher` now has single-flight launch guards for:
  - `SentryDaemon`
  - `TelegramBotDaemon`

Fix now in repo:

- `a5a27ac` `fix(daemons): harden singleton launch guards`

This matters for performance work because a duplicate-daemon state can make the
tablet look "mysteriously" hot even when the GPU pipeline findings are
otherwise correct.

---

## 11. What is currently visible as the lagging cause

The live runtime picture is now:

| State | GPU impact | Interpretation |
|---|---|---|
| `sentry_daemon` only | low | not the issue |
| `byd_cam_daemon` idle, `pipelineRunning=false` | low GPU, high CPU | daemon exists but pano pipeline is not active |
| `pipelineRunning=true`, `viewing=[1,2,3,4]` | high | **this is the lagging state** |

So the currently visible lagging cause is:

> **the pano pipeline being alive**, not merely the presence of background daemons.

---

## 12. Caveat about the GPU number itself

The GPU number shown in `/api/performance` is still often:

```json
"source":"frequency-ratio"
```

So values like:

- `49.2 @ 320 MHz`
- `71.5 @ 465 MHz`
- `92.3 @ 600 MHz`

should be interpreted as **governor-frequency ratio**, not guaranteed true busy-time.

That said, the before/after direction still matters:

- `320 MHz` idle floor
- `600 MHz` after pano pipeline start

is strong enough to identify the expensive runtime transition.

---

## 13. Practical next step

The next bug to chase is no longer "which daemon exists?" but:

> **what code path keeps `pipelineRunning=true` when the user expects the pano
> pipeline to be off?**

That is now the highest-value lag investigation target.

For the broader chronology of this session, including wake-launch, ACC override,
storage retention convergence, and daemon hardening, see:

- `docs/2026-06-16-seal-u-runtime-investigation-report.md`
