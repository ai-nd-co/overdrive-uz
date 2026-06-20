package com.overdrive.app.automation.refresh

/**
 * One read of the glass positions the parked snapshot needs. A field that can't be read is
 * [RefreshAirVehicle.UNKNOWN] and is left untouched on close-back (we never guess a value back onto
 * the bus). [windows] is indexed by area: windows[0]=LF(1) .. windows[3]=RR(4).
 */
data class RefreshReadout(
    val windows: IntArray,   // [LF, RF, LR, RR], each 0..100 or UNKNOWN
    val sunroof: Int,
    val sunshade: Int,
)

/**
 * The vehicle seam the [RefreshAir] orchestrator drives — a thin, Android-free interface so the
 * orchestration logic is unit-testable on the plain JVM with a fake, and the one real implementation
 * ([SdkRefreshAirVehicle]) is the only place that touches the BYD SDK.
 *
 * Conventions:
 *  - areas: 1=LF, 2=RF, 3=LR, 4=RR, 5=Sunroof, 6=Sunshade.
 *  - percent reads return 0..100, or [UNKNOWN] when the SDK can't resolve the value.
 *  - panel commands: 1=open, 2=close, 3=stop, 4=half (matches BydDataCollector's incoming enum).
 *  - every actuator returns true only on a confirmed-OK SDK reply.
 */
interface RefreshAirVehicle {

    fun readState(): RefreshReadout
    fun windowPercent(area: Int): Int
    fun sunroofPercent(): Int
    fun sunshadePercent(): Int

    /** Closed-loop: drive a window (areas 1..4) toward [percent]; the impl runs its own poll/stall loop. */
    fun moveWindowToPercent(area: Int, percent: Int): Boolean
    /** Sunroof (5) / sunshade (6) discrete command — no percent target on this car. */
    fun sunPanelCommand(area: Int, command: Int): Boolean

    // --- climate (vent flush + the post-vent preset) ---
    fun setAcPower(on: Boolean): Boolean
    /** AUTO = automatic blower level (NOT temperature control). NOTE: proven non-functional on the Seal U. */
    fun setAcAutoMode(on: Boolean): Boolean
    fun setAcCycleMode(mode: Int): Boolean
    fun setAcFanLevel(level: Int): Boolean
    fun setAcTemperature(tempCelsius: Int): Boolean
    /** MAX cooling — the ONLY proven way to engage the compressor (real cold air) on this car. */
    fun setAcMaxCooling(on: Boolean): Boolean
    /** Seat ventilation/cooling. position: 1=driver, 2=passenger; level: 0=off,1=low,2=high (front only). */
    fun setSeatVentilation(position: Int, level: Int): Boolean

    companion object {
        /** Sentinel for an unreadable percent (mirrors byd-sentry's SENTINEL contract). */
        const val UNKNOWN = -1
    }
}
