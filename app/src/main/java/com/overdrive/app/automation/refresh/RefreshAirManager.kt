package com.overdrive.app.automation.refresh

import com.overdrive.app.config.UnifiedConfigManager
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide facade for Refresh Air. The daemon (ACC-on edge), the REST API
 * (`/api/automation/refresh-air[/restore]`), and the JS `vehicle.refreshAir()` primitive all go
 * through here.
 *
 * Config lives in the unified config `refreshAir` section:
 *   - `onWakeEnabled` (default false): auto-run the vent on each real ACC-ON edge.
 *   - `dryRun` (default true): log intended actions without touching the car.
 *   - the rest (`ventSeconds`, `windowPercent`, `openWindows`, `ventSunPanels`, `climatePreset`, …)
 *     map to [RefreshAirConfig].
 *
 * Model: ACC-OFF captures the parked glass snapshot ([onAccOff]); ACC-ON vents + closes glass back +
 * applies the climate preset ([onAccOn]). No lock gate, no crash recovery (owner's choice).
 *
 * Concurrency: exactly ONE [RefreshAir] instance (synchronized init); a single [inFlight] gate
 * serializes EVERY entrypoint (ACC-OFF snapshot, ACC-ON vent, manual close) so they can't overlap.
 */
object RefreshAirManager {

    private const val SNAPSHOT_PATH = "/data/local/tmp/overdrive/refresh_air_snapshot.json"
    const val SECTION = "refreshAir"

    @Volatile private var snapshotFile: File = File(SNAPSHOT_PATH)
    @Volatile private var vehicleFactory: () -> RefreshAirVehicle = { SdkRefreshAirVehicle() }
    @Volatile private var orchestrator: RefreshAir? = null

    private val inFlight = AtomicBoolean(false)
    private val worker by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "refresh-air").apply { isDaemon = true } }
    }

    /** Test seam: inject a fake vehicle + snapshot file. */
    @Synchronized
    fun configureForTest(vehicle: RefreshAirVehicle, file: File) {
        vehicleFactory = { vehicle }; snapshotFile = file; orchestrator = null; inFlight.set(false)
    }

    @Synchronized
    private fun engine(): RefreshAir =
        orchestrator ?: RefreshAir(vehicleFactory(), snapshotFile, ::dlog).also { orchestrator = it }

    /** Authoritative: true once an op is ACQUIRED (queued or running), until it finishes. */
    fun isRunning(): Boolean = inFlight.get()
    fun hasParkedSnapshot(): Boolean = snapshotFile.exists()
    fun lastResultJson(): String = orchestrator?.lastResult?.toJson() ?: JSONObject().put("step", "Idle").toString()

    private fun section(): JSONObject = try { UnifiedConfigManager.getRefreshAir() } catch (t: Throwable) { JSONObject() }
    fun dryRunConfigured(): Boolean = section().optBoolean("dryRun", true)
    fun onWakeEnabled(): Boolean = section().optBoolean("onWakeEnabled", false)
    fun snapshotOnPark(): Boolean = section().optBoolean("snapshotOnPark", true)

    private fun doRun(dryRunOverride: Boolean?): RefreshAirResult =
        engine().run(RefreshAirConfig.fromJson(section()), dryRunOverride ?: dryRunConfigured())

    /** Manual lever (REST/operator): close glass back to the parked snapshot. Blocks; gated. */
    fun restoreLast(dryRun: Boolean = false): RefreshAirResult {
        if (!inFlight.compareAndSet(false, true)) {
            return RefreshAirResult(false, dryRun, "Busy", detail = "another Refresh Air operation is already in flight")
        }
        return try { engine().closeGlassToParked(dryRun) } finally { inFlight.set(false) }
    }

    /**
     * Fire-and-forget on the dedicated worker. Returns false (REJECTED) if an op is already in flight
     * — the gate is taken BEFORE enqueue, so a second ACC/JS/REST call on the same wake can't queue a
     * back-to-back vent (it's visible to [isRunning] immediately and released in the worker `finally`).
     */
    fun runAsync(dryRunOverride: Boolean? = null): Boolean {
        if (!inFlight.compareAndSet(false, true)) { dlog("run rejected — another operation already in flight"); return false }
        return try {
            worker.execute { try { doRun(dryRunOverride) } finally { inFlight.set(false) } }
            true
        } catch (t: Throwable) {
            inFlight.set(false); dlog("refresh-air submit failed: ${t.message}"); false
        }
    }

    /** ACC-ON edge hook: vent only if armed (`onWakeEnabled`); honors the configured dry-run flag. */
    fun onAccOn() {
        if (!onWakeEnabled()) return
        dlog("ACC-ON: Refresh Air armed — venting (dryRun=${dryRunConfigured()})")
        runAsync(null)
    }

    /**
     * ACC-OFF edge hook: capture + persist the parked glass snapshot, then (per config.closeGlassOnPark)
     * shut all glass. Always runs (not gated by `onWakeEnabled`) so there's always a current close-back
     * target. Honors the configured dry-run flag for the shut. Fired on the worker so it never blocks
     * the daemon's ACC-off path. Rejected if an op is already in flight.
     */
    fun onAccOff() {
        if (!snapshotOnPark()) { dlog("ACC-OFF snapshot disabled by config (snapshotOnPark=false)"); return }
        if (!inFlight.compareAndSet(false, true)) { dlog("ACC-OFF snapshot skipped — operation in flight"); return }
        try {
            worker.execute {
                try { engine().snapshotParked(RefreshAirConfig.fromJson(section()), dryRunConfigured()) }
                finally { inFlight.set(false) }
            }
        } catch (t: Throwable) { inFlight.set(false); dlog("ACC-OFF snapshot submit failed: ${t.message}") }
    }

    /** Daemon-style logging, matching AutoServiceBridge's idiom (CameraDaemon.log is the canonical sink). */
    private fun dlog(msg: String) {
        try {
            val cls = Class.forName("com.overdrive.app.daemon.CameraDaemon")
            cls.getMethod("log", String::class.java).invoke(null, "RefreshAir: $msg")
        } catch (_: Throwable) {
            println("RefreshAir: $msg")
        }
    }
}
