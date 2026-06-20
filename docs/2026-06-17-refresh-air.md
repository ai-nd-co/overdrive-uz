# Refresh Air (Overdrive / Seal U)

> ⚠️ **SUPERSEDED (2026-06-20) — much of the design below is the ORIGINAL build and no longer matches the code.**
> The feature was REFACTORED and then the climate was rewritten from live on-car findings. Current reality:
> - **Model:** ACC-OFF snapshots glass (no lock gate, no cloud-glass, no climate-only downgrade, no crash
>   recovery — all removed). ACC-ON opens glass → vent → close back to the parked snapshot → climate preset.
> - **Climate (rewritten):** `setAcPower(true)` → **`setAcMaxCooling(true)`** (the only proven compressor/
>   cooling trigger) → per-seat `setSeatVentilation(1/2, level)`. **No temperature, no AUTO, no fresh-air
>   cycle** — proven un-settable via the available API (see `docs/2026-06-19-ac-controls-investigation.md`,
>   the VERIFIED + CONTROL PRIMITIVES sections). `ClimatePreset = {acOn, maxCool, driverSeatVentLevel,
>   passengerSeatVentLevel}`.
> - **Shut-on-park:** the CAR FIRMWARE closes windows on lock; our SDK can't (motors unpowered after ACC-off).
> - **ACC edge:** accessory (power level 1) is treated as OFF — the vent fires only on FULL ignition (level ≥2).
> The sections below are kept for history only; trust the code + the AC-controls doc over them.

A byd-sentry-style "vent the cabin" automation, ported to Overdrive: snapshot current state, crack the
windows (+ optionally roof) and run cool air, hold, then put everything back. Auto-runs on the real
ACC-ON edge (opt-in) or fires via REST / a JS scenario.

> Status: implemented, audited (5 Codex rounds), unit-tested (12/12), and **validated live on the
> owner's Seal U** (2026-06-19). Last updated 2026-06-19.

## Design

Same shape as `apps/byd-sentry` `RefreshAir.kt`, but a different actuation transport:

| | byd-sentry (Song+) | Overdrive (Seal U) |
|---|---|---|
| Transport | raw `bus.setInt(device,event,value)` | BYD **SDK** via `BydDataCollector` |
| Windows to % | manual CTRL+STOP poll loop | `moveWindowToPercent` (SDK closed-loop w/ stall) |
| Sun panels | percent setters | discrete commands only (open/close/stop/half) |
| Sun-panel read | percent read | `windowOpenPercent[4]=roof, [5]=shade` (the reliable source; `sunroofPosition`/`sunshadePercent` fields are dead for the shade) |
| Snapshot store | app SharedPreferences | JSON file in `/data/local/tmp` (daemon is a shell process) |
| Lock state | local HAL `getInt` | **BYD cloud only** (local door-lock HAL blocked for user-UID) |
| AC setpoint | readable, restored | **not readable** — setpoint changes are not auto-restored |

### Files
- `automation/refresh/RefreshAirVehicle.kt` — vehicle seam (interface) + `RefreshReadout`, `LockState`, `CloudGlass`.
- `automation/refresh/SdkRefreshAirVehicle.kt` — the only impl that touches `BydDataCollector` + `BydCloudDataProvider`.
- `automation/refresh/RefreshSnapshot.kt` — capture / persist (file) / restore data + the persisted **effective plan**.
- `automation/refresh/RefreshAir.kt` — orchestrator (`RefreshAirConfig`, `run`, `restore`, `restoreFromFile`).
- `automation/refresh/RefreshAirManager.kt` — process-wide facade (config, in-flight gate, ACC hook, recovery).
- Wiring: `RouterVehicleActionSink` (`refresh-air` action), `ScriptEngine` (`vehicle.refreshAir()`),
  `AutomationApiHandler` (`/api/automation/refresh-air[/restore]`), `CameraDaemon` (ACC-ON hook + startup recovery),
  `UnifiedConfigManager` (`refreshAir` section).
- Tests: `automation/refresh/RefreshAirTest.kt` (JVM, fake vehicle, no car).

## Safety model

1. **Snapshot-first.** Capture pre-vent state, resolve the lock gate, derive the **effective plan**
   (exactly which actuators may move), persist snapshot+plan to disk. Refuse to actuate if the snapshot
   can't be saved.
2. **Lock gate (alarm-safe).** Glass moves ONLY when the car is **CONFIRMED unlocked** (cloud lock
   state). LOCKED / UNKNOWN / cloud-stale ⇒ downgrade to climate-only. Cloud lock is the only source —
   the local door-lock HAL returns INVALID for user-UID on this firmware family.
3. **Dry-run** logs every intended action and touches nothing.
4. **Plan-only restore.** Restore (and dead-daemon recovery) act on the persisted plan ONLY, so a
   climate-only/locked run can never have recovery reopen glass it never moved. Restore can only ever
   CLOSE glass.
5. **Recovery.** A kept snapshot blocks a new live run until restored; `CameraDaemon` runs
   `RefreshAirManager.recoverIfNeeded()` at startup; `POST …/refresh-air/restore` is the manual path.
6. **Single-flight.** One `RefreshAir` instance (synchronized) + a manager `inFlight` gate taken
   before enqueue ⇒ ACC-ON + JS + REST can't queue back-to-back vents.

## Window handling (the dropped-write fix)

The daemon **drops near-simultaneous window writes** (only the last sticks). So:
- **Open:** crack each readable window via `moveWindowToPercent`, with `windowStartGapMs` (350 ms)
  between commands. A window whose position is unreadable is skipped (no direction guess).
- **Restore:** command (gapped) → wait `windowSettleMs` → **read back & verify** each window →
  **retry stragglers** up to `windowRestoreRetries` (2). A window that still won't reach target counts
  a fail and **keeps the snapshot**. (On-car 2026-06-19: rear-left window's close was dropped on the
  first pass; the retry/verify path catches and re-commands it.)

## Sun-panel interlock (shade ↔ roof)

Firmware interlock (matches byd-sentry's Song+ finding, re-confirmed on the Seal U 2026-06-19): **the
roof cannot open under a closed shade.**
- **Open:** sunshade OPEN first → `awaitShadeOpen` (poll `sunshadePercent` ≥ `shadeOpenThreshold`,
  bounded by `shadeSettleMs`) → **only on a CONFIRMED-open shade** → roof HALF → `verifyRoofMoved`.
  If the shade never confirms open, the roof is **not** commanded (it would be a no-op that left an
  unverified state — the exact "roof ignored" failure seen on first try).
- **Restore:** roof CLOSE → `awaitRoofClosed` → shade CLOSE → `awaitShadeClosed`. **Close-only**, both
  verified.
- **Gating:** sun panels are planned only when BOTH roof and shade read **closed** at capture (so
  restore is a verifiable return to the exact pre-vent state). Opt-in (`ventSunPanels`, default OFF).

## Climate
AC on + fan to `fanLevel`; opt-in fresh-air (`freshAir`/`freshAirCycleMode`, unverified cycle value)
and a cooler `ventTempC` (⚠️ **not auto-restored** — the setpoint isn't readable on this car). Restore
order: cycle/fan first, AC power last.

## Config — unified config `refreshAir` section
| key | default | note |
|---|---|---|
| `onWakeEnabled` | `false` | auto-run on each real ACC-ON edge |
| `dryRun` | `true` | log intended actions, touch nothing |
| `windowsRequireUnlocked` | `true` | **lock gate**: glass only on a CONFIRMED-unlocked car |
| `ventSeconds` | `30` | hold duration |
| `windowPercent` | `50` | window crack target |
| `fanLevel` | `7` | max blower |
| `openWindows` | `true` | |
| `climate` | `true` | AC on + fan max |
| `freshAir` | `false` | recirc off — cycle-mode value unverified |
| `ventTempC` | (unset) | cooler setpoint — NOT auto-restored |
| `ventSunPanels` | `false` | shade-then-roof vent (close-only restore) |

Change config via `POST /api/settings/unified {"section":"refreshAir","data":{…}}` (don't hand-edit the
JSON file — the daemon caches it).

## API
- `GET  /api/automation/refresh-air` → `{running, onWakeEnabled, dryRunConfigured, pendingSnapshot, last{…}}`
- `POST /api/automation/refresh-air {dryRun?}` → start a run (omit `dryRun` = use config; `false` = LIVE); 409 if in flight
- `POST /api/automation/refresh-air/restore {dryRun?}` → restore the kept/recovery snapshot
- JS: `vehicle.refreshAir()` (actuates only when the automation engine is Live)
- ACC-ON auto-trigger: native hook (`RefreshAirManager.onAccOn()`), gated by `onWakeEnabled`

## On-car validation (2026-06-19)
- Live ACC-ON run **opened all 4 windows + roof + climate, then restored** — full end-to-end success.
- Found + fixed: (1) rear-left window dropped-close → gap+verify+retry; (2) roof didn't open because the
  shade wasn't opened first → strict shade→roof interlock with a confirmed-open gate.
- Lock gate proven: while LOCKED, a (dry-run) vent planned **climate-only, no glass** (`glassMoved:false`).

## Rain awareness
No **proactive** rain gate yet. Reactive protection: the firmware refuses roof-open in rain, and
`verifyRoofMoved` detects "roof commanded but didn't move." The wiper-level read is the validated rain
proxy for a future gate — see `2026-06-19-rain-and-wiper-investigation.md`.

## Current deployed state (2026-06-19)
- Build hash `7BB92lkl…` running (manually launched daemon, unsupervised — re-arm in-app for a watchdog).
- `refreshAir`: `onWakeEnabled=true`, `dryRun=false`, `windowsRequireUnlocked=false` (gate off for owner
  testing), `ventSunPanels=true`. **Note:** gate is OFF — re-enable `windowsRequireUnlocked=true` to
  return to alarm-safe behavior.
- Recovery snapshot: `/data/local/tmp/overdrive/refresh_air_snapshot.json` (kept only if a restore failed).
