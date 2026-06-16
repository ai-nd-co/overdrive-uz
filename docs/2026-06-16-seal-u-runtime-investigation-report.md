# June 16, 2026 Seal U Runtime Investigation Report

This report captures the full live-debugging session on the BYD Seal U DMi
(`overdrive`, `100.65.51.10:5555`) that covered:

- blind-spot optimization and validation
- app wake-launch / navigator automation
- ACC simulation for reproducible performance tests
- storage / retention cleanup lag
- OEM DVR warmup pressure
- daemon startup / duplicate-daemon reliability

It is the "what we actually did and proved" companion to the narrower runbooks:

- `docs/GPU_PIPELINE_RUNTIME_ISOLATION.md`
- `docs/RUNTIME_REINSTALL_TROUBLESHOOTING.md`
- `.claude/skills/overdrive-app/SKILL.md`

---

## 1. Executive summary

The main outcomes from this session were:

| Area | Outcome |
|---|---|
| Blind-spot pipeline | split into a lightweight `BLINDSPOT_ONLY` mode and validated live |
| Blind-spot placement | new `positionMode=auto` added and validated on the real car |
| Wake-launch | app-agnostic ACC-ON launcher added and validated with Yandex Navigator |
| UI lag diagnostics | `/api/performance/ui-debug*` endpoints added and validated |
| ACC simulation | temporary override added so fake ACC-ON tests can hold for minutes |
| Idle lag | major hidden culprit was storage cleanup against a broken retention state |
| Storage cleanup | fixed; live car converged from ~64.9 GB to ~15.3 GB recordings |
| Remaining hot path | full ACC-ON GPU recording pipeline, especially `GL-RenderLoop` and OEM DVR warmup |
| Daemon reliability | fixed a broken `acc_sentry` watchdog script path bug and hardened duplicate-daemon prevention |

---

## 2. Blind-spot work

### What changed

- blind-spot can now cold-start a lightweight pipeline purpose:
  - `pipelinePurpose=BLINDSPOT_ONLY`
  - `fullPipelineReady=false`
  - `recorderRenderActive=false`
- the heavy recorder/compositor path stays off until real recording or
  surveillance needs it
- blind-spot geometry gained `positionMode=auto`

### Real-car validation

From a clean baseline:

- `recording.mode = NONE`
- `POST /api/stopall`
- `POST /api/bs/enable`

we observed:

| Field | Live value |
|---|---|
| `pipelinePurpose` | `BLINDSPOT_ONLY` |
| `fullPipelineReady` | `false` |
| `recorderRenderActive` | `false` |
| GPU clock | `320 MHz` |

### Car-specific nuance

On this car:

- `odAvailable=false`
- stitched side views `7/8` fall back to plain side views `4/2`

The first auto-position implementation only reacted to `7/8`, so it failed
live. We fixed it to follow the **semantic side** instead.

### Auto-position validation

With `positionMode=auto` and top-row geometry:

| Side | Geometry `x` | Geometry `y` |
|---|---:|---:|
| left | `24` | `24` |
| right | `1032` | `24` |

This proved:

- left signal -> overlay moves left
- right signal -> overlay moves right
- row stays fixed

---

## 3. Wake-launch / navigator automation

### What changed

OverDrive can now launch a selected external app on ACC ON.

Config / API:

- `GET /api/settings/launcher-apps`
- `GET /api/settings/wake-launch`
- `POST /api/settings/wake-launch`
- `POST /api/settings/wake-launch/test`

### Why it matters

This is app-agnostic. It is not hardcoded to Yandex.

### Live validation

The picker discovered launcher activities including:

| App | Package | Activity |
|---|---|---|
| Yandex Navigator | `ru.yandex.yandexnavi` | `ru.yandex.yandexnavi.core.NavigatorActivity` |
| 2GIS | `ru.dublgis.dgismobile` | `ru.dublgis.dgismobile.GrymMobileActivity` |

Saved live config:

```json
{
  "enabled": true,
  "packageName": "ru.yandex.yandexnavi",
  "activityName": "ru.yandex.yandexnavi.core.NavigatorActivity",
  "appLabel": "Навигатор"
}
```

Validated through:

- manual `wake-launch/test`
- daemon ACC-edge path (`setAccState`)

Daemon log proof:

```text
Wake-launch started (acc-on): ru.yandex.yandexnavi/ru.yandex.yandexnavi.core.NavigatorActivity
```

---

## 4. UI / lag debugging tools added

### New endpoints

| Endpoint | Purpose |
|---|---|
| `GET /api/performance/ui-debug` | one-shot foreground UI/render snapshot |
| `GET /api/performance/ui-debug-window?ms=2000` | short-window sampler for jank / FPS / camera-frame delta |

### What they report

- foreground package/activity
- `dumpsys gfxinfo` summary for the foreground app
- one-shot `surfaceflinger` CPU
- current pipeline state:
  - `pipelinePurpose`
  - `fullPipelineReady`
  - `recorderRenderActive`
  - `cameraFpsActual`

### Important interpretation

If the foreground app did not render any frames during the sample window, the
API now says so explicitly:

```json
"gfxinfo": {
  "hasFrameSamples": false,
  "reason": "no_recent_frames"
}
```

This avoids misreading Android’s sentinel percentile values as real jank.

---

## 5. ACC simulation for reproducible performance tests

### Original problem

A plain:

```bash
printf '{"cmd":"setAccState","accOff":false}\n' | nc 127.0.0.1 19876
```

was not reliable enough for long fake-drive tests because:

- it could short-circuit as a duplicate
- hardware truth probes could flip the state back OFF within seconds

### Fix

We added a temporary debug ACC override.

Commands:

```bash
# default 120s
printf '{"cmd":"setAccState","accOff":false}\n' | nc 127.0.0.1 19876

# custom ttl
printf '{"cmd":"setAccState","accOff":false,"ttlMs":180000}\n' | nc 127.0.0.1 19876

# clear immediately
printf '{"cmd":"clearAccOverride"}\n' | nc 127.0.0.1 19876
```

Status surface:

```json
"accDebugOverride": {
  "active": true,
  "accOn": true,
  "remainingMs": 109827,
  "source": "tcp:setAccState"
}
```

### Live result

With the real car still physically ACC OFF:

- simulated ACC ON stayed active for at least ~70 seconds
- `/status.acc = true`
- `/status.recordingStatus.accOn = true`
- `pipelinePurpose = FULL`

Clearing the override returned the daemon to:

- `acc=false`
- `pipelinePurpose=IDLE`
- GPU `320 MHz`

---

## 6. What really caused the hidden idle lag

### Clean idle profiling method

After the ACC override landed, we could finally sample a true daemon-idle state:

- simulated `ACC ON`
- `recording.mode = NONE`
- `pipelinePurpose = IDLE`
- `isRecording = false`

### Initial surprising result

5-second thread delta:

| Thread | CPU delta over 5s |
|---|---:|
| `StorageCleanupAsync` | `992 ticks` |
| `HeapTaskDaemon` | `57 ticks` |
| `BydDataPoll` | `4 ticks` |
| `GearPoll` | `3 ticks` |

That was the strongest idle-lag clue of the whole session.

### Why it happened

Live storage state:

| Metric | Value |
|---|---:|
| recordings total | `64.1 GB` |
| configured recordings cap | `15.3 GB` |
| free space | `6.1 GB` |

Actual recordings composition:

| Type | Count | Approx bytes |
|---|---:|---:|
| `cam_*.mp4` | `173` | `4,513,471,959` |
| `dvr_*.mp4` | `1709` | `49,763,031,422` |

The key bug:

- storage accounting already counted `dvr_*.mp4`
- but the reaper only selected `cam*` anchors

So cleanup woke constantly but could not converge.

### Fixes

| Commit | Purpose |
|---|---|
| `00b6e4c` | keep `PerformanceMonitor` on-demand instead of always-on |
| `0bd40ed` | allow recordings cleanup to reap `dvr_*.mp4` |
| `2d72afd` | make over-limit cleanup single-flight per category |

### Live convergence result

| Metric | Before | After |
|---|---:|---:|
| normal recordings count | `2119` | `401` |
| normal recordings size | `64.92 GB` | `15.31 GB` |
| available space | `4.14 GB` | `44.46 GB` |
| recordings usage | `405%` | `95%` |

And the idle thread delta dropped to:

| Thread | CPU delta over 5s |
|---|---:|
| `StorageCleanupAsync` | `98 ticks` |

That proved the idle storage cleanup storm was a real, major lag source.

---

## 7. Remaining hot path after storage was fixed

Once storage converged, the clean idle profile became much quieter.

### Clean synthetic idle after convergence

| Thread | CPU delta over 5s |
|---|---:|
| `labels_h2.mv.db` | `13 ticks` |
| `rdings_h2.mv.db` | `13 ticks` |
| `ve_soc_h2.mv.db` | `7 ticks` |
| `HeapTaskDaemon` | `7 ticks` |
| `GearPoll` | `5 ticks` |
| `BydDataPoll` | `3 ticks` |

### Simulated `ACC ON + CONTINUOUS`

The hot profile returned to the expected recording path:

| Thread | Typical CPU delta over 5s |
|---|---:|
| `GL-RenderLoop` | `127-161 ticks` |
| `OemDvr-GL` | `51-80 ticks` |
| `GpuEncoderDrain` | `31-34 ticks` |
| `MediaCodec_loop` | `21-23 ticks` |

This means:

> after the storage fix, the remaining hot path is the live ACC-ON
> recording / OEM DVR path, not the old cleanup loop.

---

## 8. OEM DVR warmup finding

### What we tested

We compared simulated `ACC ON` with:

- user’s normal OEM config (`recordingMode=smart`)
- OEM recording disabled

### A/B result

| Scenario | Key threads over 5s |
|---|---|
| OEM `smart` | `GL-RenderLoop 137`, `OemDvr-GL 54`, `GpuEncoderDrain 32/31`, `MediaCodec_loop 23/22` |
| OEM recording off | no `GL-RenderLoop`, no `OemDvr-GL`; only light DB / binder / poll threads remained |

### Code-level explanation

In `OemDashcamApiHandler`, current `recordingMode=smart` behavior effectively
keeps OEM DVR warm for all ACC ON time:

- not only when pano is actually recording
- not only when OEM viewer is open

That looks broader than a user would expect from “smart”.

### Current recommendation

The next likely high-value optimization is:

> make OEM `smart` follow **actual recording / active viewing** more strictly,
> instead of warming the OEM path for all ACC ON time.

---

## 9. Daemon reliability findings

### 9.1 Broken `acc_sentry` watchdog startup

User symptom:

- app said one daemon was down
- surveillance / ACC sentry daemon failed to start

Live exported log showed:

```text
APK path unavailable (resolved='$(pm path com.overdrive.app 2>/dev/null | head -n 1 | sed 's/^package://')') — retrying in 5s...
```

This proved the generated shell script was treating command substitution as
literal text.

### Root cause

In `DaemonLauncher.kt`, the watchdog script templates for:

- `start_acc_sentry.sh`
- `start_telegram.sh`
- `start_cam_daemon.sh`

used:

```sh
APK_PATH="\$(pm path ...)"
```

instead of:

```sh
APK_PATH="$(pm path ...)"
```

### Fix

Commit:

- `7c0e78c` `fix(daemons): restore watchdog apk path resolution`

### 9.2 Duplicate-daemon hardening

We also audited duplicate-prevention layers.

| Daemon | Protection status before |
|---|---|
| `byd_cam_daemon` | strong |
| `acc_sentry_daemon` | strong |
| `telegram_bot_daemon` | medium |
| `sentry_daemon` | weak |

Main weak spot:

- `SentryDaemon` relied on runtime/socket detection
- it did **not** have the same real singleton file-lock used by camera and ACC
  sentry

### Fixes

Commit:

- `a5a27ac` `fix(daemons): harden singleton launch guards`

What it added:

- true file-lock singleton for `SentryDaemon`
- launcher-side single-flight guards for:
  - `SentryDaemon`
  - `TelegramBotDaemon`

So the intended shape is now:

> duplicate app-side daemon instances should be structurally prevented, not
> merely avoided by timing.

---

## 10. Current state at the end of the session

### Ready code

Important committed fixes from this phase:

| Commit | Purpose |
|---|---|
| `7c0e78c` | restore watchdog APK-path resolution |
| `a5a27ac` | harden daemon singleton launch guards |
| `08c3bc4` | add temporary ACC simulation override |
| `00b6e4c` | keep performance monitor on-demand |
| `0bd40ed` | reap `dvr_*.mp4` in recordings cleanup |
| `2d72afd` | single-flight over-limit cleanup |

### Still worth validating live after reconnect

Once the car is back online, the first live validation should be:

1. deploy the latest debug APK if needed
2. confirm `acc_sentry_daemon` watchdog starts cleanly
3. confirm only one instance each of:
   - `byd_cam_daemon`
   - `sentry_daemon`
   - `acc_sentry_daemon`
   - `telegram_bot_daemon`
4. then resume lag testing from the cleaner post-storage baseline

---

## 11. Recommended next focus

At this point the priority order is:

| Priority | Topic | Why |
|---|---|---|
| 1 | live validation of daemon fixes | current user-visible failure is daemon-down state |
| 2 | resume lag investigation from clean baseline | storage noise is mostly gone now |
| 3 | OEM DVR `smart` warmup policy | strongest remaining hot-path lever |

The storage problem was real and is now much less likely to hide the next
performance bottleneck.
