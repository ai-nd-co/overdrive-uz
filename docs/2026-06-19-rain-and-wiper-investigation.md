# Rain detection & wiper control — Seal U investigation (2026-06-19)

Goal: can Overdrive tell if it's raining (to decide whether to open the roof/windows in Refresh Air),
and can it control the wipers (no wiper widget exists in the DiLink UI)?

## Method — probe via the JS automation engine
The JS `state` object normally exposes only `accOn/sentry/charging/soc`. To investigate sensors without
guessing, a **read-only, flag-gated probe** was added:
- `BydDataCollector.probeFeature(deviceName, featureId)` → `BydDeviceHelper.callGetSingle(dev, id)`
  (a pure GET; returns the live int, or `-1` call-failed / `-10011` BYD HAL "no such feature").
- `DaemonStateProvider`: when `/data/local/tmp/overdrive/probe_sensors` exists, `state.sensors` becomes a
  formatted string of candidate rain/outside reads.
- A one-line scenario logs it: `on('schedule.tick', c => log('PROBE ' + state.sensors))`; read back via
  `GET /api/automation/audit`.

Candidate feature IDs are catalogued in `BYD/firmware/analysis/byd-event-ids.json`; the numeric fallback
in `BydFeatureIds` IS the on-car id.

## Findings — what reads live (parked, dry)
```
wiperFront/body=1   wiperFront/setting=1   wiperRear/body=0
rainCloseWindow/body=65535   allowRainyRoof/body=-10011   adasHeavyRain/adas=-10011
aqsOutside/ac=-10011   airQualityOutside/ac=-10011   outsideTempC=NaN   pm25Outside=unavailable
```

| Signal | Event ID | Result | Verdict |
|---|---|---|---|
| `WIPER_FRONT_LEVEL` | `0x13300010` | **`1` (live)** | ✅ usable rain proxy (read) |
| `WIPER_REAR_AREA_STATE` | `0x4750000A` | `0` (live) | ✅ readable |
| `BODYWORK_CLOSE_WINDOW_FOR_RAIN` | `0x48E0002B` | `65535` (0xFFFF) | ⚠️ id resolves but returns the no-data sentinel while dry — may populate during an active rain event |
| `CONVERTIBLE_…ALLOW_RAINY` | `0x04C001AC` | `-10011` | ❌ not on this car (convertible-only) |
| `ADAS_HEAVY_RAIN_DOWNGRADE…` | `0x2CB000CE` | `-10011` | ❌ not exposed via ADAS device |
| `AC_AQS_LEVEL_OUTSIDE` / `AC_AIR_QUALITY…OUTSIDE` | `0x35B0000B`/`0x35B00015` | `-10011` | ❌ not exposed |
| `outsideTempC` / `pm25Outside` | — | NaN / unavailable | ❌ not populated (parked/asleep) |

**Conclusion:** the dedicated rain / ADAS / air-quality signals are NOT exposed on the Seal U. The only
solid live rain signal is the **front wiper level**. Reactive protection still exists (firmware refuses
roof-open in rain + `verifyRoofMoved`).

### Calibration still needed
`WIPER_FRONT_LEVEL` reads `1` while parked + dry. The rain-active value (wipers running) is unknown.
Calibrate by either: (a) running the front wipers and re-reading `state.sensors`, or (b) reading during
real rain. Then the rain gate is `wiperFront > <dry baseline>` ⇒ climate-only (same fail-safe as the
lock gate).

## Wiper control — feasible (read AND write)
There is no wiper widget in DiLink, but the HAL write surface exists:
- **Permission:** `BYDAUTO_WIPER_SET` (+ `BYDAUTO_SENSOR_SET`) declared in the Overdrive manifest and in
  `PermissionGranter` (daemon grants them).
- **SET ids:** `SENSOR_WIPER_SPEED_SET` (`0x1D80002D`, sensor device), `SET_AUTO_RAIN_WIPER_SWITCH_SET`
  (`0x1E00003C`), `SETTING_FRONT_WIPER_VOICE_CONTROL_SET` (`0x4C10F040`),
  `SETTING_FRONT_WIPER_CLEAN_VOICE_CTRL_SET` (`0x4C10F046`, washer+wipe).
- **Mechanism:** `BydDeviceHelper.sendSetCommand(device, id, value)` (same path as AC/sunroof).

**Caveats:**
- ⚠️ **Dry-wipe scratches the glass** — never repeatedly dry-wipe to test. Use the washer+wipe command
  (sprays fluid first), wet the glass, or a single brief pulse.
- **Unvalidated on-car** — a catalog SET ≠ a working SET until proven (model-gating/refusal possible).
  Proof = command it, then read back `WIPER_FRONT_LEVEL` and confirm it changed (this also calibrates the
  read scale in one shot).

## Next steps
1. Validate wiper write safely (washer+wipe command) + read-back → confirms control AND calibrates the
   wiper level scale.
2. Wire the rain gate into `RefreshAir.resolveGlassPlan`: rain (wiper active) ⇒ climate-only.
3. (Optional) expose a wiper control / "wipe" action once write is proven.

## Probe teardown
To stop the probe: delete the scenario (`DELETE /api/automation/scenario?name=probe.js`), disable the
engine (`POST /api/automation/state {"enabled":false}`), and remove the flag
(`rm /data/local/tmp/overdrive/probe_sensors`). The `probeFeature` accessor + `state.sensors` hook stay
in the code (read-only, flag-gated) for future investigation.
