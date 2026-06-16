# OverDrive Runtime / Reinstall Troubleshooting

_Live notes from the June 15-16, 2026 recovery session on the BYD Seal U DMi.
This is the practical runbook for "the app was uninstalled / reinstalled / rebooted,
Tailscale is weird, daemons are weird, what is actually true right now?"_

---

## 1. Proven runtime facts

- **Tailscale on the car is independent of the APK.**
  It runs as a shell-owned process from `/data/local/tmp/.tailscale`, so it can
  survive an APK uninstall. A reboot kills it unless something starts it again.

- **OverDrive daemons can survive an APK uninstall too.**
  `sentry_daemon`, `acc_sentry_daemon`, and watchdog shells in
  `/data/local/tmp/start_*.sh` can keep running after the APK is removed.

- **APK reinstall changes the app's `/data/app/com.overdrive.app-...` path.**
  Any watchdog script that hardcodes the old install path will crash-loop after
  reinstall with:

  - `ClassNotFoundException: com.overdrive.app.daemon.CameraDaemon`
  - exit code `134`

- **Uninstall / reinstall resets the app-local Wireless ADB keypair.**
  OverDrive stores its own keypair in app storage, so a reinstall forces the
  one-time authorization prompt again. If the prompt is not permanently allowed,
  self-activation loops.

- **Do not trust a cached Tailscale IP blindly after a reboot/relogin.**
  Use the node name (`overdrive`) and query the local Tailscale client for the
  current state first.

---

## 2. Tailscale discovery commands

### Windows host

If `tailscale.exe` is not on `PATH`, use the explicit install path:

```powershell
& 'C:\Program Files\Tailscale\tailscale.exe' status
& 'C:\Program Files\Tailscale\tailscale.exe' status --json
& 'C:\Program Files\Tailscale\tailscale.exe' ping overdrive
```

What to trust:

- `HostName`: `overdrive`
- `DNSName`: `overdrive.tail028802.ts.net.`
- `TailscaleIPs`: current tailnet IPs
- `Online`: whether the node is actually up

During the live session, this was the authoritative source for whether the car
was reachable. It was more reliable than assuming the last-seen IP.

### Basic network reachability

```powershell
ping 100.65.51.10 -n 2
adb connect 100.65.51.10:5555
adb devices -l
```

Notes:

- `ping` success only proves the tailnet path.
- `adb connect` can still fail if Wireless ADB is off or stuck, even when
  Tailscale is healthy.

### False-negative shell pattern after daemon relaunch

One recurring trap during this session:

- the `adb shell` that launched `byd_cam_daemon` sometimes returned an odd
  status or dropped before the trailing `ps` / `log` checks finished
- **that did not mean the daemon launch failed**

The safe interpretation is:

> a dropped post-launch shell is inconclusive; always reconnect and verify the
> process/log state before retrying or killing anything

Use this verification sequence after any background relaunch:

```powershell
adb -s 100.65.51.10:5555 get-state
adb -s 100.65.51.10:5555 shell ps -A | grep -E 'byd_cam_daemon|adbd|tailscaled'
adb -s 100.65.51.10:5555 shell sed -n '1,80p' /data/local/tmp/cam_manual_validate.log
adb -s 100.65.51.10:5555 shell curl -s http://127.0.0.1:8080/status
```

If `byd_cam_daemon` is running and the log starts with:

- `=== CAMERA DAEMON STARTING ===`

then the launch worked, even if the original shell looked broken.

---

## 3. Safe live inspection commands

### HTTP API from the host

```powershell
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/status' | ConvertTo-Json -Depth 6
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/recording/mode' | ConvertTo-Json
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/settings/quality' | ConvertTo-Json -Depth 6
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/settings/unified' | ConvertTo-Json -Depth 8
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/oem-dashcam/config' | ConvertTo-Json -Depth 6
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/performance' | ConvertTo-Json -Depth 4
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/performance/status' | ConvertTo-Json
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/stream/status' | ConvertTo-Json
Invoke-RestMethod -Uri 'http://100.65.51.10:8080/api/surveillance/status' | ConvertTo-Json -Depth 6
```

### Shell inspection when Wireless ADB is available

```powershell
adb -s 100.65.51.10:5555 shell ps -A -o PID,PPID,NAME,ARGS | grep -E 'cam_daemon|sentry_daemon|acc_sentry_daemon|tailscaled|surfaceflinger|mm-qcamera'
adb -s 100.65.51.10:5555 shell top -n 1 | grep -E 'cam_daemon|sentry_daemon|acc_sentry_daemon|tailscaled|surfaceflinger|mm-qcamera'
adb -s 100.65.51.10:5555 shell sed -n '1,220p' /data/local/tmp/start_cam_daemon.sh
adb -s 100.65.51.10:5555 shell sed -n '1,220p' /data/local/tmp/start_acc_sentry.sh
adb -s 100.65.51.10:5555 shell dumpsys package com.overdrive.app | grep -E 'versionCode=|versionName=|codePath=|legacyNativeLibraryDir='
```

### Critical remote-debugging daemons

For live runtime experiments, protect these processes:

- `adbd`
- `tailscaled`

Those two are the remote access path. OverDrive process-isolation work should
target only app-owned/watchdog daemons unless the task is specifically about the
transport itself.

---

## 4. Safe cleanup that preserves Tailscale

When the APK is gone but old OverDrive daemons are still running, clean up only
the OverDrive pieces. Do **not** touch `tailscaled`.

This was the safe cleanup command used during the live session:

```powershell
adb -s 100.65.51.10:5555 shell sh -c '
MY_PID=$$;
for pat in "start_cam_daemon.sh" "com.overdrive.app.daemon.SentryDaemon" "sentry_daemon" "start_acc_sentry.sh" "acc_sentry_daemon"; do
  ps -A -o PID,ARGS | grep -F "$pat" | grep -v grep | awk "{print \$1}" | while read pid; do
    if [ -n "$pid" ] && [ "$pid" != "$MY_PID" ]; then kill -9 "$pid" 2>/dev/null; fi;
  done;
done;
rm -f /data/local/tmp/cam_watchdog.pid /data/local/tmp/acc_sentry_daemon.lock /data/local/tmp/sentry_daemon.pid 2>/dev/null;
echo overdrive-orphans-stopped'
```

After that, only these core processes were left:

- `tailscaled`
- `surfaceflinger`
- `mm-qcamera-daemon`

That was the clean baseline before reinstall.

---

## 5. Reinstall-specific failure pattern

### Symptom

After reinstall, the app package exists and the UI launches, but:

- `CameraDaemon` crash-loops
- `/status` may be unreachable or partially alive
- the watchdog log shows repeated exit `134`

### Root cause

`/data/local/tmp/start_cam_daemon.sh` and
`/data/local/tmp/start_acc_sentry.sh` were generated with a hardcoded old APK
path such as:

```sh
/data/app/com.overdrive.app-5u1tqkpvo5DSIjFTZej2wg==/base.apk
```

After reinstall, Android used a different install dir, for example:

```text
/data/app/com.overdrive.app-AWqCAKxb8OPCFR823WwuuA==/base.apk
```

So the old watchdogs kept launching against a dead path and aborted immediately.

### Fix in repo

Commit:

- `ae312b7` `fix(daemon): resolve current apk path in watchdog scripts`

The watchdog scripts now resolve the APK path dynamically with:

```sh
pm path com.overdrive.app
```

and derive the current native lib dir from that at launch time.

This fix needs to be deployed to the car in a fresh build to fully remove the
reinstall-path fragility.

### June 16 follow-up: `acc_sentry` watchdog literal-substitution failure

We later hit a second real watchdog-path bug on the live car. The exported
`acc_sentry` log showed:

```text
APK path unavailable (resolved='$(pm path com.overdrive.app 2>/dev/null | head -n 1 | sed 's/^package://')') — retrying in 5s...
```

That proves the generated watchdog script contained a **literal**
`$(pm path ...)` instead of a real command substitution.

Root cause:

- the watchdog script templates in `DaemonLauncher.kt` emitted:
  - `APK_PATH="\$(pm path ...)"`
  instead of:
  - `APK_PATH="$(pm path ...)"`

Affected templates:

- `start_acc_sentry.sh`
- `start_telegram.sh`
- `start_cam_daemon.sh`

Fix now in repo:

- `7c0e78c` `fix(daemons): restore watchdog apk path resolution`

So after reinstall, the current intended watchdog behavior is:

- resolve the package path dynamically
- survive `/data/app/com.overdrive.app-...` changes
- and not wedge forever on a literal `$(pm path ...)`

### Another live install nuance

On the flaky remote link, `adb install -r` can fail with a transport-corrupted
streamed APK, for example:

- `INSTALL_PARSE_FAILED_NOT_APK`

When that happens, do **not** assume the APK is bad. Prefer:

```powershell
adb -s 100.65.51.10:5555 push app\build\outputs\apk\debug\app-arm64-v8a-debug.apk /data/local/tmp/overdrive-debug.apk
adb -s 100.65.51.10:5555 shell pm install -r /data/local/tmp/overdrive-debug.apk
```

After every successful install, re-resolve the package path:

```powershell
adb -s 100.65.51.10:5555 shell pm path com.overdrive.app
```

because Android will usually assign a new `/data/app/com.overdrive.app-...`
directory.

---

## 6. Wireless ADB self-activation behavior

### Symptom

The app is alive, but no daemons attach, and Android keeps surfacing
`UsbDebuggingActivity`.

From logcat:

- repeated `Received public key: ...`
- `alwaysAllow = false`
- `lastConnectionTime = 0`

### Meaning

The app's own stored ADB keypair was recreated after reinstall, and Android is
still treating it as untrusted. The app keeps trying to self-activate over
loopback Wireless ADB, but it does not yet have a persistent authorization.

### Expected operator action

On the car:

1. open the prompt
2. tick **Always allow**
3. tap **Allow**

If you only tap `Allow` without `Always allow`, the loop may return later.

---

## 7. Live recording findings from June 16, 2026

### Stable, working path

With:

- `recordingEngine = GPU`
- `mode = CONTINUOUS`
- `acc = true`
- `gear = P`

### Dashboard / GPU follow-up deployed live

Commit:

- `dc478c6` `feat(dashboard): add live system health and reduce blind-spot gpu load`

Live deployment/result:

- A release build was attempted first, but local signing env vars were not set,
  so the release package could not be signed on this shell.
- The currently installed app on the car was verified to be signed with the
  **Android debug certificate**, so a `debug` APK was built and upgraded
  in-place successfully with:

```bash
adb -s 100.65.51.10:5555 install -r app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

- Installed package after upgrade:
  - `versionCode=2`
  - `versionName=1.0.1`

### Important runtime nuance after install

The package upgrade succeeded, but the long-lived shell daemons did **not**
automatically switch to the new code:

- `byd_cam_daemon` was still the pre-upgrade process until restarted
- the watchdog scripts in `/data/local/tmp/start_*.sh` were still stale on disk

For live validation, the camera daemon was relaunched manually from the current
APK path:

```bash
APK=/data/app/com.overdrive.app-X3g7eGlsWLRZM5CKsTGs5w==/base.apk
LIB=/data/app/com.overdrive.app-X3g7eGlsWLRZM5CKsTGs5w==/lib/arm64
OUT=/storage/emulated/0/Android/data/com.overdrive.app/files

CLASSPATH=/system/framework/bmmcamera.jar:$APK \
app_process -Djava.library.path=$LIB:/system/lib64:/vendor/lib64:/product/lib64:/odm/lib64 \
  /system/bin --nice-name=byd_cam_daemon \
  com.overdrive.app.daemon.CameraDaemon $OUT $LIB
```

That manual daemon is what served the validated API responses below.

### Verified live after daemon relaunch

The new dashboard asset was confirmed to be served by the car HTTP API:

- `dash-health-card`
- `dashboard.card_system_health`
- `../shared/performance-lite.js?v=1`

The new performance payload was confirmed live:

```json
"gpu":{"usage":49.2,"freqMhz":320,"tempC":48.3,"source":"frequency-ratio"}
```

The new blind-spot state payload was confirmed live:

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

### Meaning of the hidden-lane test

This was the key result:

- blind-spot lane **armed**
- overlay **hidden**
- `renderingActive=false`

So the blind-spot PASS 1C draw really is being skipped while invisible.

### Remaining GPU finding

Even with the hidden blind-spot renderer gated off, the live car still showed:

- `panoPipelineRunning=true`
- GPU clock around `465 MHz`
- performance API `gpu.usage=71.5` with `source="frequency-ratio"`

So the remaining GPU question is now narrower:

> The hidden blind-spot lane itself is no longer rendering, but the pano
> pipeline / camera path still stays alive and keeps the GPU governor elevated.

That is the next runtime bottleneck to investigate.

---

## 8. GPU / lag runtime isolation findings from June 16, 2026

A separate focused playbook now exists:

- `docs/GPU_PIPELINE_RUNTIME_ISOLATION.md`

Short version of what was proven live:

### What we tried

1. kept `adbd` and `tailscaled` alive
2. killed `sentry_daemon`
3. started only `byd_cam_daemon`
4. forced the pano pipeline on via `/api/bs/enable`
5. returned to baseline by disabling BS and stopping `byd_cam_daemon`

### Result

| Step | Result |
|---|---|
| kill `sentry_daemon` | GPU stayed low |
| start idle `byd_cam_daemon` | CPU rose, GPU stayed low |
| force pano pipeline start | GPU clock and load jumped hard |

### Current visible lagging cause

The currently visible lagging state is:

- `pipelineRunning=true`
- `viewing=[1,2,3,4]`
- high GPU clock / high performance monitor GPU ratio

So the active lagging cause is currently understood as:

> **the pano pipeline being alive**, not merely the presence of control daemons.

the car was successfully put into:

- `isRecording = true`
- `pipelineRunning = true`
- `modeActive = true`
- `wedged = false`

So **parked recording with ACC on in `CONTINUOUS` does work** on the live car.

### CPU engine failure reproduced live — CORRECTED 2026-06-16: this is a storage-start stall, not a CPU bug

> **Update (2026-06-16 evening):** the state below was re-investigated and is NOT
> a CPU-engine fault. CPU recording works (reproduced live at 16 FPS). The
> `isRecording=false` / ~2.2 fps window is the daemon sampled during a ~20s
> synchronous `ensureRecordingsSpace` stall on the recording-start path
> (recordings near the 16 GB retention cap). The GPU↔CPU switch forces a fresh
> start that re-triggers it. Fixed in repo by decoupling cleanup from the start
> path. See `docs/2026-06-16-cpu-engine-vs-storage-start-stall.md`. The original
> observations are kept below for the record.

Switching to:

- `recordingEngine = CPU`
- `mode = CONTINUOUS`
- `acc = true`
- `gear = P`

consistently produced:

- `configuredMode = CONTINUOUS`
- `pipelineRunning = true`
- `modeActive = true`
- `isRecording = false`
- `wedged = false`
- `cameraFpsActual ≈ 2.2`

Performance in that bad state was much worse:

- app CPU about `255–294%`
- app total memory about `248–262 MB`
- GPU stayed low (`320 MHz`) because the heavy path was off-GPU

This means:

- the installed build still has a **CPU-engine-specific runtime failure**
- it is **not** just the old cold-start ordering bug

### GPU/CPU comparison from live performance API

Working `GPU` recording state:

- app CPU about `53–84%`
- app memory about `141–155 MB`
- GPU about `465 MHz`

Broken `CPU` state:

- app CPU about `255–294%`
- app memory about `248–262 MB`
- `cameraFpsActual ≈ 2.2`

---

## 8. Runtime mode/state quirks seen live

Two non-ideal behaviors were observed:

### 1. Mode change can be asynchronous

Immediately after `POST /api/recording/mode`, a `GET /api/recording/mode` could
briefly report the old value before converging.

So mode changes should be verified after a short delay, not assumed instantly.

### 2. State machine can recover on same-mode reselect

When the system was in an inactive/wedged state, posting the **same mode** again
was able to trigger recovery. Example:

```powershell
Invoke-RestMethod -Method Post `
  -Uri 'http://100.65.51.10:8080/api/recording/mode' `
  -ContentType 'application/json' `
  -Body '{"mode":"CONTINUOUS"}'
```

This is consistent with the `RecordingModeManager.setMode()` "user recovery
reselect" path in code.

### 3. CPU failures can confuse the runtime state

During bad CPU transitions, the live status could temporarily show logically
inconsistent combinations such as:

- `configuredMode = NONE`
- `pipelineRunning = true`
- `modeActive = true`
- `wedged = true`

That indicates the runtime mode/state synchronization is not fully robust in the
bad CPU path.

---

## 9. Recommended live operating mode until CPU fix lands

If the immediate goal is reliable use on the car:

- either engine records; use `CPU` for the low-lag path (corrected 2026-06-16 —
  CPU is not broken, see §7)
- use `mode = CONTINUOUS` if you want recording while parked with ACC still on
- after changing engine or mode, **wait ~25s** before judging: a fresh start /
  engine switch can sit in the storage-start stall (`isRecording=false`) for
  ~20s on a build without the decoupling fix, then recovers
- verify with `/status`; if it still hasn't started, try a same-mode reselect

---

## 10. Next repo-side targets

After this live session, the next fixes to pursue are:

1. ~~**CPU runtime reinit / engine-switch bug**~~ — **DONE / corrected
   2026-06-16.** This was the storage-start stall, not a CPU bug. Fixed in repo
   by decoupling cleanup from the recording-start path
   (`StorageManager.requestRecordingsCleanup()`); needs deploy + live revalidation.
   See `docs/2026-06-16-cpu-engine-vs-storage-start-stall.md`.
2. **Mode/state synchronization hardening**
   - especially around `NONE`, `CONTINUOUS`, and recovery reselect.
3. **Deploy the dynamic watchdog-path fix**
   - `ae312b7` (and `7c0e78c` — the watchdog still ran the literal `$(pm path)`
     on the live build) must be in the next installed build.
4. **Decouple the surveillance/proximity start paths too** (same anti-pattern:
   `SurveillanceEngineGpu` / `ProximityRecordingHandler` still reserve space
   synchronously on their start paths).

---

## 11. Daemon duplicate-prevention follow-up

This same reconnect/reinstall cycle also exposed why duplicate-daemon hardening
matters on this tablet.

### What was already strong

These daemons already had a robust singleton model:

- `byd_cam_daemon`
- `acc_sentry_daemon`

Both already used:

- watchdog cleanup
- file-lock singleton protection

### What was weaker

- `SentryDaemon` only used runtime/socket-style "already running" checks
- `TelegramBotDaemon` had a daemon-side lock, but the launcher still had a
  launch-race window

### Fix now in repo

- `a5a27ac` `fix(daemons): harden singleton launch guards`

What it changed:

- `SentryDaemon` now uses `/data/local/tmp/sentry_daemon.lock`
- `DaemonLauncher` now has single-flight launch guards for:
  - `SentryDaemon`
  - `TelegramBotDaemon`

Practical meaning:

> on future reconnect / health-check / boot races, duplicate app-side daemon
> instances should be structurally prevented instead of merely being unlikely
