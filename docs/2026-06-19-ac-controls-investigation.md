# AC / Climate controls — why they're confusing, and how to simplify (2026-06-19)

Question raised: the AC controls are confusing — "enable one and it disables another"; what's the point
of on/off/warm if climate is supposed to be automatic? This documents how BYD's climate actually behaves
and recommends collapsing the surface to an "Auto Climate" model.

## VERIFIED on the Seal U DMi (2026-06-20, live device probe) — READ THIS FIRST
Dumped every no-arg `BYDAutoAcDevice` getter on the actual car
(`/api/debug/autoservice/probe-getters?class=Ac&mode=all` → 47 live getters). This **supersedes the
Song+ assumptions below** for this vehicle.

**The big one: AC power, fan, and cooling are THREE separate controls.**
- `getAcStartState` (0/1) — AC system on/off. **NOT cooling.** (`setAcPower` = start/stop.)
- `getAcWindLevel` (0–7) — fan/blower. (`setAcFanLevel`.)
- **`getAcCompressorMode` — the COMPRESSOR = the actual cooling.** Separate control
  (`getAcCompressorManualSign=1` = manual). **Turning the AC on and the fan up does NOT cool** — the
  compressor has to be engaged. This is the root of the owner's "I select max cooling but feel no cold air."

**There is NO `getAcAutoMode` getter on this car.** "AUTO" is the control-mode machine
(`getAcControlMode` + `getAcTemperatureControlMode`). The `AC_AUTO_MODE_SET` (1324355606) write **FAILS**
on the Seal U (no matching toggle) — do NOT use it; it's why Refresh Air's "preset auto" always failed and
why AUTO behaved weirdly. The Song+ "AUTO owns fan/airflow/recirc" model does NOT map cleanly here.

**Dual-zone temperature:** `setAcTemperature(zone, temp, 0, 1)` — zone **0=driver, 1=passenger**. Setting
only zone 0 **strands the passenger at the lowest temp and breaks the dual-zone sync** (owner-confirmed).
Set BOTH zones. Read via `getTemprature(zone)` (needs an int arg → not callable via the no-arg debug getter).

**Seat ventilation (FRONT seats only; no rear):** hardware EXISTS — owner toggles it in the BYD
"Сиденья/Seats" view. `hasFeature("SEAT_VENTILATING")=0` is a FALSE NEGATIVE. State reads via
`seatCool[]/seatHeat[]` (0=off,1=low,2=high; raw SDK 1/2/3). **Control is UNRESOLVED locally:** bare
`setSeatVentilatingState(pos,level)` method fails AND `sendSetCommand(settingDevice,
SET_DRIVER/PASSENGER_SEAT_VENTILATING_STATE, val)` fails. Cloud `VENTILATIONHEATING` works but the OWNER
FORBIDS cloud (it corrupts the tablet HVAC). → Needs proper RE of exactly what the official Seats view
calls. **Do NOT claim seat-vent control is fixed.**

**Other live readbacks:** `getAcCycleMode` (0/1 fresh/recirc), `getAcWindMode` (1; `getAcWindModeNum=2`),
`getAcMaxCoolingState`, `getAcVentilationState`, `getAcOnlineState`, `getTemperatureUnit` (1=°C). Rear AC
getters all return `65535` (unavailable — no rear climate). Inside cabin temp via `getTemprature(1)`.

## CONTROL PRIMITIVES — what actually works (cracked live 2026-06-20)
Driven each setter live via the generalized debug endpoint
`GET /api/debug/autoservice/sdk-remote-control?class=<Dev>&method=<m>&arg=<csv ints>&confirm=YES`
(also reads int-arg getters). Findings:

| Goal | WORKS (verified) | Notes |
|---|---|---|
| AC on/off | `class=Ac method=start arg=0` / `stop arg=0` | `start`/`stop` take an int; stop cascades compressor+fan off |
| **Cooling** | **`class=Ac method=setAcMaxCoolingState arg=1`** | the ONLY int-API compressor trigger: `getAcCompressorMode` 0→1 = cold air. A manual temp set cancels it. |
| **Seat ventilation** | **`class=Setting method=setSeatVentilatingState arg=<pos>,<sdk>`** | pos 1=driver/2=passenger; sdk 1=off,2=low,3=high. `seatCool[]` confirms. **Works!** old code's bug was returning the false `hasFeature` flag. |
| AC fan | (collector `setAcFanLevel` — sendSetCommand path) | raw `setAcWindLevel(int)` is REJECTED — needs a `BYDAutoEventValue` object |
| **NOT settable via int API** | `setAcCompressorMode`, `setAcWindLevel`, `setAcTemperatureControlMode` | these need a `BYDAutoEventValue` object the int endpoint can't build |
| **Dual-zone temperature** | ⚠️ per-zone messy, but **SYNC cracked** | `setAcTemperature(arg1,temp,0,1)`: **arg1=0 → zone A** (writes T(1), strands the other to 17), **arg1=2 → zone B** (writes T(2), leaves A alone). To **sync both** to X: call `(0,X,0,1)` THEN `(2,X,0,1)` → both land on X (verified 22/26/24). Side-effect: setting a temp **starts the AC** (startState 0→1). Independent per-zone is flaky; sync is reliable. NOTE: **max-cool overrides both setpoints to 17** while engaged, so synced-comfort-temp and max-cool can't coexist. |
| AUTO | ❌ for cooling | no `setAcAutoMode`; `setACAutoAir`/`setACAutoWindLevel` (Setting) accept calls but do NOT engage the compressor |

**→ Refresh Air climate (rewritten 2026-06-20) uses ONLY the proven path:** `setAcPower(true)` →
`setAcMaxCooling(true)` (compressor) → per-seat `setSeatVentilation`. No temp / AUTO / cycle.

## What Overdrive exposes today
| Control | Path | Notes |
|---|---|---|
| Climate ON/OFF | `setAcPower` → `acDevice.start(0)`/`stop(0)`; cloud `OPENAIR`/`CLOSEAIR` | `stop` cascades compressor + fan OFF |
| Temperature | `setAcTemperature` (17–33 °C) | whole degrees |
| Fan level | `setAcFanLevel` (1–7) | manual level |
| Airflow mode | `setAcWindMode` | face/feet/defrost split (SDK; limited UI) |
| Recirc / fresh | `setAcCycleMode` | recirc vs outside air (SDK) |
| Defrost F/R | `setFrontDefrost` / `setRearDefrost` | forces compressor + airflow |
| (not exposed) | AUTO (`AC_AUTO_MODE_SET`), AC MAX | the modes that actually drive the others |

Router commands: `ClimateOn/Off`, `ClimateSetTemp`, `ClimateSetFan`. UI: a "Climate" tab.

## Why "enable one disables another" — it's a state machine, not independent toggles
BYD climate is a **mode machine**; the manual toggles fight the automatic modes:

1. **Power (start/stop).** Turning the AC OFF (`stop`) cascades the **compressor and fan off**. So "off"
   isn't a neutral toggle — it tears the whole system down.
2. **AUTO owns fan + airflow + recirc.** When AUTO is on, the system sets fan speed / airflow / recirc
   itself to reach the target temp. So:
   - Setting a **manual fan level drops AUTO** (you took over).
   - If AUTO is still on, it **overrides** your manual fan back to whatever it wants (the "I set the fan
     and it changed itself" effect).
   This is the core of the confusion.
3. **AC MAX is an override macro.** It forces compressor on, recirc on, ~17 °C, fan max — and **overrides
   your setpoint**. Any manual change to temp / fresh-air / compressor turns MAX back off.
4. **Defrost** forces the compressor on and a specific airflow, overriding your fan/mode.
5. **Historical bug (fixed):** `setAcPower` used to toggle `AC_AUTO_MODE_SET`, so "off" only disabled
   AUTO while the AC kept running in manual — exactly this confusion. Now it uses `start/stop`
   (`BydDataCollector.java:4129`).

None of this is Overdrive's invention — it's the BYD HVAC firmware. Overdrive just surfaces the raw
setters, which makes the fighting visible.

## The user's instinct is right: it should mostly be automatic
On the physical car you press **AUTO**, set a **temperature**, and the system handles fan/recirc/airflow.
The manual fan/mode/recirc toggles exist for override but they're what conflict with AUTO. Exposing them
as co-equal switches is what feels broken.

### Recommendation — collapse to "Auto Climate"
- **Primary control = ON/OFF + target temperature.** ON ⇒ set temp **and enable AUTO** (one action);
  the car drives fan/recirc/airflow. This is the mental model that matches the dashboard AUTO button.
- **Demote manual fan / airflow / recirc / defrost to an "Advanced" section**, clearly labelled
  "overrides AUTO." Touching them drops AUTO by design — make that explicit instead of surprising.
- **Expose AUTO + MAX state as read-backs** so the UI can show "AUTO on" vs "manual," removing the
  "why did my setting change" mystery.

## Knock-on: Refresh Air has the "fan stuck at max" gap
Refresh Air sets `setAcFanLevel(7)` during the vent and restores the **captured fan level** — but it
does **not** capture/restore AUTO. If AUTO was on pre-vent, the captured "fan level" was just AUTO's
momentary output; restoring it as a manual level **turns AUTO off and can leave the fan stuck on manual**
(byd-sentry hit exactly this and fixed it by re-pressing AUTO on restore). Overdrive's `RefreshAir` has
no AUTO capture/restore yet → same latent issue.
- **Fix:** capture AUTO state in the snapshot; on restore, if AUTO was on, re-press AUTO (momentary set)
  so the system reclaims the fan, instead of restoring a frozen manual level.

## Caveats / validation status on the Seal U
- The interaction model in this middle section is **proven on the Song+** (byd-sentry,
  `BYD/reports/ac-control-interaction-model.md`). **The Seal U differs** — see the VERIFIED section at the
  top: there is **no `getAcAutoMode`**, cooling is the **separate compressor** (`getAcCompressorMode`), and
  `AC_AUTO_MODE_SET` fails. So the "AUTO owns everything" Song+ model does NOT hold cleanly here.
- DONE (2026-06-20): full no-arg AC getter dump via `/api/debug/autoservice/probe-getters?class=Ac&mode=all`.
- STILL TODO: read the per-zone setpoints `getTemprature(0/1)` (needs an arg-capable getter probe), and pin
  down the working LOCAL seat-ventilation + compressor/cooling SET path (the official "Seats"/AC app uses
  one we haven't reproduced; cloud is forbidden by the owner).

## Suggested next steps (in order)
1. Probe the Seal U AC state ids (AUTO / MAX / compressor / cycle / fan / setpoint) to confirm the model.
2. Rework the Climate UI to the "Auto Climate" model (temp + on/off primary; manual = advanced).
3. Fix the Refresh Air AUTO-restore gap.
