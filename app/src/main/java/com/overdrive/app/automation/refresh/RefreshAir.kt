package com.overdrive.app.automation.refresh

import com.overdrive.app.automation.refresh.RefreshAirVehicle.Companion.UNKNOWN
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tunables for the Refresh Air vent. The model (owner's spec, June 2026):
 *  - ACC-OFF: snapshot the parked glass positions (see [RefreshAir.snapshotParked]).
 *  - ACC-ON: open windows (+opt sunroof) for a fresh-air flush, hold, close glass back to the parked
 *    snapshot, then apply [climatePreset]. No lock gate, no crash recovery (owner's choice).
 */
data class RefreshAirConfig(
    val windowPercent: Int = 50,
    val ventSeconds: Int = 30,
    val fanLevel: Int = 7,            // flush blower level while windows are open (7 = max)
    val ventMaxCool: Boolean = true,  // engage MAX COOLING during the open vent (cold settles low, hot escapes up/out)
    val openWindows: Boolean = true,
    val ventSunPanels: Boolean = false, // half-open sunroof during the flush (shade-then-roof interlock)
    val closeGlassOnPark: Boolean = true, // ACC-OFF: after snapshotting, shut all windows + roof
    val climatePreset: ClimatePreset = ClimatePreset(),
    // --- timing ---
    val windowSettleMs: Long = 7_000,
    val windowVerifyTolerance: Int = 8,
    val windowStartGapMs: Long = 350,    // gap between window commands — the daemon DROPS near-simultaneous writes
    val windowRestoreRetries: Int = 2,
    val shadeSettleMs: Long = 4_500,
    val shadeOpenThreshold: Int = 35,
    val roofAfterShadeDelayMs: Long = 1_500,
    val roofOpenSettleMs: Long = 1_500,
    val roofCloseSettleMs: Long = 5_000,
    val shadeCloseSettleMs: Long = 9_000,   // shade closes slower than the roof; give the read-back more time
    val acSettleMs: Long = 300,
    val pollMs: Long = 250,
) {
    companion object {
        fun fromJson(o: JSONObject?): RefreshAirConfig {
            val d = RefreshAirConfig()
            if (o == null) return d
            return d.copy(
                windowPercent = o.optInt("windowPercent", d.windowPercent).coerceIn(0, 100),
                ventSeconds = o.optInt("ventSeconds", d.ventSeconds).coerceIn(1, 600),
                fanLevel = o.optInt("fanLevel", d.fanLevel).coerceIn(1, 7),
                ventMaxCool = o.optBoolean("ventMaxCool", d.ventMaxCool),
                openWindows = o.optBoolean("openWindows", d.openWindows),
                ventSunPanels = o.optBoolean("ventSunPanels", d.ventSunPanels),
                closeGlassOnPark = o.optBoolean("closeGlassOnPark", d.closeGlassOnPark),
                climatePreset = ClimatePreset.fromJson(o.optJSONObject("climatePreset")),
            )
        }
    }
}

/**
 * The COMFORT climate restored AFTER the vent + cool-down (owner's model 2026-06-20): max cooling runs
 * DURING the open vent (`RefreshAirConfig.ventMaxCool` — cold settles low, hot escapes up/out the open
 * glass); then this preset RESTORES comfort. Primitives PROVEN on the Seal U (see
 * docs/2026-06-19-ac-controls-investigation.md):
 *   - AC on (start), then a SYNCED comfort temperature: `setAcTemperature(0,X)` then `(2,X)` sets BOTH
 *     zones to X (cracked dual-zone sync) — this also CANCELS max cooling, leaving a comfortable synced
 *     setpoint rather than the 17/17 max-cool blast. Per-zone-independent temps aren't reliably settable;
 *     SYNC is. (`comfortTempC = null` → leave temperature untouched.)
 *   - Per-seat ventilation via `setSeatVentilatingState` (driver=1 / passenger=2; 0=off,1=low,2=high).
 */
data class ClimatePreset(
    val acOn: Boolean = true,
    val comfortTempC: Int? = 24,            // synced setpoint for BOTH zones after the cool-down (null = leave alone)
    val driverSeatVentLevel: Int = 0,       // 0=off, 1=low, 2=high
    val passengerSeatVentLevel: Int = 0,    // 0=off, 1=low, 2=high
) {
    companion object {
        fun fromJson(o: JSONObject?): ClimatePreset {
            val d = ClimatePreset()
            if (o == null) return d
            return d.copy(
                acOn = o.optBoolean("acOn", d.acOn),
                comfortTempC = if (o.has("comfortTempC") && !o.isNull("comfortTempC")) o.optInt("comfortTempC").coerceIn(17, 33) else d.comfortTempC,
                driverSeatVentLevel = o.optInt("driverSeatVentLevel", d.driverSeatVentLevel).coerceIn(0, 2),
                passengerSeatVentLevel = o.optInt("passengerSeatVentLevel", d.passengerSeatVentLevel).coerceIn(0, 2),
            )
        }
    }
}

/** Outcome of one Refresh Air operation, surfaced to the REST/JS callers and the audit log. */
data class RefreshAirResult(
    val ok: Boolean,
    val dryRun: Boolean,
    val step: String,
    val actuationFails: Int = 0,
    val closeIncomplete: Boolean = false,  // glass didn't fully close back to the parked snapshot
    val glassMoved: Boolean = false,
    val detail: String = "",
) {
    fun toJson(): String = JSONObject().apply {
        put("ok", ok); put("dryRun", dryRun); put("step", step)
        put("actuationFails", actuationFails); put("closeIncomplete", closeIncomplete)
        put("glassMoved", glassMoved); put("detail", detail)
    }.toString()
}

/**
 * Refresh Air orchestrator (Seal U). Three entry points, all serialized by the [running] gate:
 *  - [snapshotParked] — ACC-OFF: read + persist the parked glass positions (no actuation).
 *  - [run] — ACC-ON: open glass for a flush, hold, close back to the parked snapshot, apply the preset.
 *  - [closeGlassToParked] — manual lever: just drive glass back to the parked snapshot (no vent/preset).
 *
 * No lock gate and no crash recovery (owner's choice). Glass actuation keeps the proven robustness:
 * windows gapped+verified+retried; sun panels shade→roof open / roof→shade close (idempotent).
 */
class RefreshAir(
    private val vehicle: RefreshAirVehicle,
    private val snapshotFile: File,
    private val log: (String) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val running = AtomicBoolean(false)
    @Volatile var lastResult: RefreshAirResult? = null; private set
    fun isRunning(): Boolean = running.get()
    fun hasParkedSnapshot(): Boolean = snapshotFile.exists()

    private var fails = 0

    /** Confirmed-OK actuation with logging + dry-run short-circuit + failure accounting. */
    private fun act(desc: String, dryRun: Boolean, op: () -> Boolean): Boolean {
        if (dryRun) { log("[dry-run] $desc"); return true }
        val ok = try { op() } catch (t: Throwable) { log("$desc -> EXC ${t.message}"); false }
        if (ok) log("$desc -> OK") else { fails++; log("$desc -> FAIL") }
        return ok
    }

    /** Like [act], but a failure is logged and NOT counted — for best-effort steps that may be
     *  unsupported on this car (e.g. AC AUTO) and must not mark the whole run as failed. */
    private fun actSoft(desc: String, dryRun: Boolean, op: () -> Boolean): Boolean {
        if (dryRun) { log("[dry-run] $desc"); return true }
        val ok = try { op() } catch (t: Throwable) { false }
        log("$desc -> ${if (ok) "OK" else "skipped (unsupported on this car)"}")
        return ok
    }

    /**
     * ACC-OFF: capture + persist the parked glass positions, then (if [RefreshAirConfig.closeGlassOnPark])
     * shut all windows + roof. The snapshot is captured BEFORE the shut, so the next ACC-ON vent closes
     * glass back to your pre-park positions (restoring e.g. a cracked window). A blank read is skipped
     * entirely (don't clobber a good snapshot, and don't shut glass on untrustworthy reads).
     */
    fun snapshotParked(config: RefreshAirConfig = RefreshAirConfig(), dryRun: Boolean = false): RefreshAirResult {
        if (!running.compareAndSet(false, true)) {
            return RefreshAirResult(false, dryRun, "Busy", detail = "a Refresh Air operation is in progress")
        }
        fails = 0
        try {
            val snap = RefreshSnapshot.capture(vehicle, clock())
            if (snap.isBlank()) {
                return done(RefreshAirResult(true, dryRun, "Snapshot skipped", detail = "glass read blank — kept previous parked snapshot, no shut"))
            }
            val ok = RefreshSnapshot.persist(snapshotFile, snap)
            log("ACC-off parked snapshot ${if (ok) "saved" else "FAILED"}: windows=${snap.windows.toList()} sunroof=${snap.sunroof} sunshade=${snap.sunshade}")
            // Only shut glass once the restore target is durably saved — otherwise a failed persist would
            // shut glass with no pre-park snapshot to close back to on the next ACC-ON.
            if (config.closeGlassOnPark) {
                if (ok) { log("shutting all glass on park…"); closeAllGlass(config, dryRun) }
                else log("snapshot persist FAILED — NOT shutting glass (no restore target)")
            }
            return done(RefreshAirResult(
                ok = ok && fails == 0, dryRun = dryRun,
                step = if (config.closeGlassOnPark) "Parked + shut glass" else "Snapshot saved",
                actuationFails = fails,
                glassMoved = !dryRun && config.closeGlassOnPark,
                detail = if (config.closeGlassOnPark) "parked snapshot + shut all glass" else "parked glass snapshot",
            ))
        } catch (t: Throwable) {
            return done(RefreshAirResult(false, dryRun, "Error", actuationFails = fails, detail = t.message ?: ""))
        } finally {
            running.set(false)
        }
    }

    /** Shut all windows + roof + shade (drive every pane to closed). Reuses the verified close-back path. */
    private fun closeAllGlass(config: RefreshAirConfig, dryRun: Boolean): Int {
        val allClosed = RefreshSnapshot(intArrayOf(0, 0, 0, 0), 0, 0, clock())
        return closeGlassBack(allClosed, listOf(1, 2, 3, 4), includeSun = true, config = config, dryRun = dryRun)
    }

    /** ACC-ON: open glass → hold → close back to the parked snapshot → apply the climate preset. */
    fun run(config: RefreshAirConfig = RefreshAirConfig(), dryRun: Boolean): RefreshAirResult {
        if (!running.compareAndSet(false, true)) {
            return done(RefreshAirResult(false, dryRun, "Busy", detail = "a Refresh Air run is already in progress"))
        }
        fails = 0
        try {
            log("=== Refresh Air start (dryRun=$dryRun vent=${config.ventSeconds}s) ===")

            // Close-back target = the parked snapshot from the last ACC-OFF; fallback = live glass now.
            var target = RefreshSnapshot.load(snapshotFile)
            if (target == null || target.isBlank()) {
                target = RefreshSnapshot.capture(vehicle, clock())
                log("no parked snapshot — captured current glass as close-back target: windows=${target.windows.toList()} sunroof=${target.sunroof} sunshade=${target.sunshade}")
            } else {
                log("parked snapshot loaded: windows=${target.windows.toList()} sunroof=${target.sunroof} sunshade=${target.sunshade}")
            }

            // Safety: never open glass we can't close back. If even the fallback read is blank, abort
            // before any actuation (no usable close-back target).
            if (target.isBlank()) {
                return done(RefreshAirResult(false, dryRun, "Aborted",
                    detail = "glass unreadable — refusing to vent (no close-back target)"))
            }
            val tol = config.windowVerifyTolerance
            // Open ONLY panes that are readable now AND have a known parked close-back target — so every
            // opened pane can be driven back. (Guards a transient blank bulk read + valid per-area reads.)
            val openWindows = if (config.openWindows) (1..4).filter {
                vehicle.windowPercent(it) != UNKNOWN && target.windows.getOrElse(it - 1) { UNKNOWN } != UNKNOWN
            } else emptyList()
            val roofClosedNow = vehicle.sunroofPercent().let { it != UNKNOWN && it <= tol }
            val shadeClosedNow = vehicle.sunshadePercent().let { it != UNKNOWN && it <= tol }
            val roofTargetClosed = target.sunroof != UNKNOWN && target.sunroof <= tol
            val shadeTargetClosed = target.sunshade != UNKNOWN && target.sunshade <= tol
            val openSun = config.ventSunPanels && roofClosedNow && shadeClosedNow && roofTargetClosed && shadeTargetClosed
            if (config.ventSunPanels && !openSun) log("sun panels not both closed/readable (now + parked target) — skipping sun-panel vent")

            // 1. open windows (gapped — the daemon drops near-simultaneous window writes).
            for (area in openWindows) {
                openWindow(area, config.windowPercent, config, dryRun)
                if (!dryRun) sleep(config.windowStartGapMs)
            }
            // 2. (opt-in) sun panels: shade FIRST, confirm open, then roof.
            if (openSun) openSunPanels(config, dryRun)
            // 3. flush + COOL while the glass is open. Owner's model: with windows/roof open the hot air
            //    rises out and the MAX-COOL cold air settles low, so cooling during the vent isn't wasted.
            if (openWindows.isNotEmpty() || openSun) {
                act("flush ac power on", dryRun) { vehicle.setAcPower(true) }
                sleep(config.acSettleMs)
                if (config.ventMaxCool) act("flush MAX COOL (engage compressor)", dryRun) { vehicle.setAcMaxCooling(true) }
                else act("flush fan ${config.fanLevel}", dryRun) { vehicle.setAcFanLevel(config.fanLevel) }
            }
            // 4. hold while the cabin air refreshes + cools.
            log("venting for ${config.ventSeconds}s…")
            sleep(config.ventSeconds * 1000L)
            // 5. close glass back to the parked snapshot.
            val closeFails = closeGlassBack(target, openWindows, openSun, config, dryRun)
            // 6. RESTORE comfort (synced temp + seats) — this also cancels max cooling.
            applyClimatePreset(config.climatePreset, config, dryRun)

            return done(RefreshAirResult(
                ok = fails == 0, dryRun = dryRun,
                step = if (fails == 0) "Done" else "Done with $fails issue(s)",
                actuationFails = fails, closeIncomplete = closeFails > 0,
                glassMoved = !dryRun && (openWindows.isNotEmpty() || openSun),
                detail = if (closeFails > 0) "glass did not fully close back" else "vent + close-back + preset",
            ))
        } catch (t: Throwable) {
            return done(RefreshAirResult(false, dryRun, "Error", actuationFails = fails, detail = t.message ?: t.javaClass.simpleName))
        } finally {
            running.set(false)
        }
    }

    /** Manual lever: drive all glass back to the parked snapshot (no vent, no preset). */
    fun closeGlassToParked(dryRun: Boolean): RefreshAirResult {
        if (!running.compareAndSet(false, true)) {
            return RefreshAirResult(false, dryRun, "Busy", detail = "a Refresh Air operation is in progress")
        }
        fails = 0
        try {
            val target = RefreshSnapshot.load(snapshotFile)
                ?: return done(RefreshAirResult(true, dryRun, "Nothing to close", detail = "no parked snapshot present"))
            log("=== close glass to parked: windows=${target.windows.toList()} sunroof=${target.sunroof} sunshade=${target.sunshade} ===")
            val closeFails = closeGlassBack(target, listOf(1, 2, 3, 4), includeSun = true, config = RefreshAirConfig(), dryRun = dryRun)
            return done(RefreshAirResult(fails == 0, dryRun, if (closeFails == 0) "Closed" else "Close incomplete",
                actuationFails = fails, closeIncomplete = closeFails > 0, detail = "glass closed to parked"))
        } catch (t: Throwable) {
            return done(RefreshAirResult(false, dryRun, "Error", actuationFails = fails, detail = t.message ?: ""))
        } finally {
            running.set(false)
        }
    }

    private fun done(r: RefreshAirResult): RefreshAirResult {
        log("=== Refresh Air ${r.step} (fails=${r.actuationFails}) ===")
        lastResult = r
        return r
    }

    /** Open one window to target, only if its position is readable (else fail-safe skip — no guess). */
    private fun openWindow(area: Int, target: Int, config: RefreshAirConfig, dryRun: Boolean) {
        if (dryRun) { log("[dry-run] window $area -> $target%"); return }
        val cur = vehicle.windowPercent(area)
        if (cur == UNKNOWN) { log("window $area position unreadable — skipping open (fail-safe)"); return }
        if (kotlin.math.abs(cur - target) <= config.windowVerifyTolerance) { log("window $area already ~$target%"); return }
        act("window $area -> $target% (from $cur%)", dryRun) { vehicle.moveWindowToPercent(area, target) }
    }

    /** OPEN: sunshade FIRST (the roof won't open under a closed shade), confirm it read open, then roof. */
    private fun openSunPanels(config: RefreshAirConfig, dryRun: Boolean) {
        act("sunshade open (precondition)", dryRun) { vehicle.sunPanelCommand(SUNSHADE, OPEN) }
        if (!awaitShadeOpen(config, dryRun)) {
            if (!dryRun) { fails++; log("sunshade did not confirm open — NOT opening roof (interlock); leaving roof closed") }
            return
        }
        sleep(config.roofAfterShadeDelayMs)
        act("sunroof open (half)", dryRun) { vehicle.sunPanelCommand(SUNROOF, HALF) }
        verifyRoofMoved(config, dryRun)
    }

    /** RESTORE comfort after the vent + max-cool cool-down: AC on -> SYNCED comfort temp (both zones,
     *  which also cancels max cooling) -> per-seat ventilation. Synced temp is the cracked dual-zone path
     *  (vehicle.setAcTemperature writes zone 0 then zone 2). No AUTO/cycle — not settable on this car. */
    private fun applyClimatePreset(p: ClimatePreset, config: RefreshAirConfig, dryRun: Boolean) {
        log("restoring comfort: acOn=${p.acOn} comfortTemp=${p.comfortTempC} driverSeatVent=${p.driverSeatVentLevel} passengerSeatVent=${p.passengerSeatVentLevel}")
        if (p.acOn) { act("comfort ac power on", dryRun) { vehicle.setAcPower(true) }; sleep(config.acSettleMs) }
        // Synced comfort temp on BOTH zones — also cancels the max-cool blast, leaving a comfortable setpoint.
        p.comfortTempC?.let { t -> act("comfort temp ${t}C (synced both zones)", dryRun) { vehicle.setAcTemperature(t) }; sleep(config.acSettleMs) }
        if (p.driverSeatVentLevel > 0) { act("comfort driver seat cool L${p.driverSeatVentLevel}", dryRun) { vehicle.setSeatVentilation(1, p.driverSeatVentLevel) }; sleep(config.acSettleMs) }
        if (p.passengerSeatVentLevel > 0) { act("comfort passenger seat cool L${p.passengerSeatVentLevel}", dryRun) { vehicle.setSeatVentilation(2, p.passengerSeatVentLevel) }; sleep(config.acSettleMs) }
    }

    /**
     * Close glass back to [target]. Sun panels first (roof→shade, close-only, verified, idempotent),
     * then windows (gapped + verify + retry). Returns the number of glass actuations that didn't
     * verify (0 = fully closed back).
     */
    private fun closeGlassBack(target: RefreshSnapshot, windowAreas: List<Int>, includeSun: Boolean,
                               config: RefreshAirConfig, dryRun: Boolean): Int {
        val before = fails
        log("closing glass back to parked…")
        if (includeSun) {
            // Only act on a panel whose parked target is genuinely closed; close-only, judged by read-back.
            val roofClosed = target.sunroof != UNKNOWN && target.sunroof <= config.windowVerifyTolerance
            val shadeClosed = target.sunshade != UNKNOWN && target.sunshade <= config.windowVerifyTolerance
            if (roofClosed) {
                if (!closePanelVerified(SUNROOF, "sunroof", target.sunroof, config, dryRun)) {
                    if (!dryRun) { fails++; log("roof did not confirm closed — SKIPPING shade (interlock)") }
                } else if (shadeClosed) {
                    if (!closePanelVerified(SUNSHADE, "sunshade", target.sunshade, config, dryRun) && !dryRun) {
                        // The shade physically closes (owner-verified) but the read-back can lag past
                        // the verify window — log it, do NOT count it as a failure.
                        log("shade did not confirm closed within timeout (physically closes — not a failure)")
                    }
                }
            }
        }
        if (windowAreas.isNotEmpty()) restoreWindows(windowAreas, target, config, dryRun)
        return fails - before
    }

    /** Drive each window back to the target parked %, gapped, then verify + retry stragglers. */
    private fun restoreWindows(areas: List<Int>, target: RefreshSnapshot, config: RefreshAirConfig, dryRun: Boolean) {
        if (dryRun) {
            for (area in areas) log("[dry-run] close window $area -> ${target.windows.getOrElse(area - 1) { UNKNOWN }}%")
            return
        }
        val pending = LinkedHashMap<Int, Int>()  // area -> target%
        for (area in areas) {
            val pct = target.windows.getOrElse(area - 1) { UNKNOWN }
            if (pct == UNKNOWN) { log("window $area has no parked target — leaving as-is"); continue }
            val cur = vehicle.windowPercent(area)
            if (cur == UNKNOWN) { fails++; log("window $area unreadable at close-back — cannot verify"); continue }
            if (kotlin.math.abs(cur - pct) <= config.windowVerifyTolerance) continue
            act("close window $area -> $pct% (from $cur%)", dryRun) { vehicle.moveWindowToPercent(area, pct) }
            pending[area] = pct
            sleep(config.windowStartGapMs)
        }
        var attempt = 0
        while (pending.isNotEmpty()) {
            sleep(config.windowSettleMs)
            val straggler = LinkedHashMap<Int, Int>()
            for ((area, pct) in pending) {
                val v = vehicle.windowPercent(area)
                if (v != UNKNOWN && kotlin.math.abs(v - pct) <= config.windowVerifyTolerance) log("window $area verified at $v% (target $pct%)")
                else straggler[area] = pct
            }
            if (straggler.isEmpty()) break
            if (attempt >= config.windowRestoreRetries) {
                for ((area, pct) in straggler) { fails++; log("window $area did NOT reach $pct%") }
                break
            }
            attempt++
            log("window close-back retry $attempt for ${straggler.keys}")
            for ((area, pct) in straggler) {
                act("retry window $area -> $pct%", dryRun) { vehicle.moveWindowToPercent(area, pct) }
                sleep(config.windowStartGapMs)
            }
            pending.clear(); pending.putAll(straggler)
        }
    }

    /**
     * Close a sun panel idempotently. Skips the command if it already reads closed; otherwise commands
     * CLOSE and returns the READ-BACK result, NOT the command's boolean — a redundant CLOSE on an
     * already-closed panel is rejected by firmware but harmless and must not count as a failure.
     */
    private fun closePanelVerified(area: Int, label: String, capturedPct: Int, config: RefreshAirConfig, dryRun: Boolean): Boolean {
        if (dryRun) { log("[dry-run] close $label"); return true }
        val cur = if (area == SUNROOF) vehicle.sunroofPercent() else vehicle.sunshadePercent()
        if (cur != UNKNOWN && cur <= config.windowVerifyTolerance) { log("$label already closed ($cur%) — skip"); return true }
        val ok = try { vehicle.sunPanelCommand(area, CLOSE) } catch (t: Throwable) { false }
        log("close $label -> ${if (ok) "OK" else "refused (verifying read-back)"}")
        return if (area == SUNROOF) awaitRoofClosed(capturedPct, config) else awaitShadeClosed(capturedPct, config)
    }

    private fun awaitShadeOpen(config: RefreshAirConfig, dryRun: Boolean): Boolean {
        if (dryRun) return true
        val deadline = clock() + config.shadeSettleMs
        while (clock() < deadline) {
            val v = vehicle.sunshadePercent()
            if (v != UNKNOWN && v >= config.shadeOpenThreshold) { log("shade open ($v%) — clear to open the roof"); return true }
            sleep(config.pollMs)
        }
        log("shade did not read >= ${config.shadeOpenThreshold}% within ${config.shadeSettleMs}ms")
        return false
    }

    private fun verifyRoofMoved(config: RefreshAirConfig, dryRun: Boolean) {
        if (dryRun) return
        sleep(config.roofOpenSettleMs)
        val v = vehicle.sunroofPercent()
        if (v != UNKNOWN && v < 10) log("sunroof still reads $v% after open — refused/interlocked? (surfacing, not aborting)")
        else if (v != UNKNOWN) log("sunroof opening ($v%)")
    }

    private fun awaitRoofClosed(targetPct: Int, config: RefreshAirConfig): Boolean {
        val deadline = clock() + config.roofCloseSettleMs
        while (clock() < deadline) {
            val v = vehicle.sunroofPercent()
            if (v != UNKNOWN && v <= targetPct + config.windowVerifyTolerance) { log("roof at $v% — safe to close shade"); return true }
            sleep(config.pollMs)
        }
        log("roof did not reach <= ${targetPct + config.windowVerifyTolerance}% within ${config.roofCloseSettleMs}ms")
        return false
    }

    private fun awaitShadeClosed(targetPct: Int, config: RefreshAirConfig): Boolean {
        val deadline = clock() + config.shadeCloseSettleMs
        while (clock() < deadline) {
            val v = vehicle.sunshadePercent()
            if (v != UNKNOWN && v <= targetPct + config.windowVerifyTolerance) { log("shade at $v% — closed"); return true }
            sleep(config.pollMs)
        }
        log("shade did not reach <= ${targetPct + config.windowVerifyTolerance}% within ${config.shadeCloseSettleMs}ms")
        return false
    }

    companion object {
        private const val OPEN = 1
        private const val CLOSE = 2
        private const val HALF = 4
        private const val SUNROOF = 5
        private const val SUNSHADE = 6
    }
}
