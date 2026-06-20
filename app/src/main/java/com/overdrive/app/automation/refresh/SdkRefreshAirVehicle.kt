package com.overdrive.app.automation.refresh

import com.overdrive.app.automation.refresh.RefreshAirVehicle.Companion.UNKNOWN
import com.overdrive.app.byd.BydDataCollector

/**
 * The only [RefreshAirVehicle] that touches the BYD SDK. Backed by [BydDataCollector] (the local-SDK
 * singleton the VehicleCommandRouter uses).
 *
 * Sun panels are read from `windowOpenPercent[4]=sunroof / [5]=sunshade` (the bodywork
 * getWindowOpenPercent path), NOT the dedicated sunroofPosition/sunshadePercent fields — on the Seal U
 * the latter return UNAVAILABLE for the shade, while wp[4]/wp[5] read 0..100 reliably.
 */
class SdkRefreshAirVehicle(
    private val collector: BydDataCollector = BydDataCollector.getInstance(),
) : RefreshAirVehicle {

    private fun pct(v: Int): Int = if (v in 0..100) v else UNKNOWN
    private fun wp(): IntArray? = try { collector.data?.windowOpenPercent } catch (t: Throwable) { null }
    private fun wpAt(idx: Int): Int { val a = wp() ?: return UNKNOWN; return if (idx < a.size) pct(a[idx]) else UNKNOWN }

    override fun readState(): RefreshReadout {
        val a = wp() ?: return RefreshReadout(IntArray(4) { UNKNOWN }, UNKNOWN, UNKNOWN)
        return RefreshReadout(
            windows = IntArray(4) { i -> if (i < a.size) pct(a[i]) else UNKNOWN },
            sunroof = if (a.size > 4) pct(a[4]) else UNKNOWN,
            sunshade = if (a.size > 5) pct(a[5]) else UNKNOWN,
        )
    }

    override fun windowPercent(area: Int): Int = if (area in 1..4) wpAt(area - 1) else UNKNOWN
    override fun sunroofPercent(): Int = wpAt(4)
    override fun sunshadePercent(): Int = wpAt(5)

    override fun moveWindowToPercent(area: Int, percent: Int): Boolean = collector.moveWindowToPercent(area, percent)
    override fun sunPanelCommand(area: Int, command: Int): Boolean = collector.setSunWindowCommand(area, command)

    override fun setAcPower(on: Boolean): Boolean = collector.setAcPower(on)
    override fun setAcAutoMode(on: Boolean): Boolean = collector.setAcAutoMode(on)
    override fun setAcCycleMode(mode: Int): Boolean = collector.setAcCycleMode(mode)
    override fun setAcFanLevel(level: Int): Boolean = collector.setAcFanLevel(level)
    override fun setAcMaxCooling(on: Boolean): Boolean = collector.setAcMaxCooling(on)
    override fun setAcTemperature(tempCelsius: Int): Boolean {
        // SYNC both zones (cracked live 2026-06-20): arg1=0 writes zone A (strands the other to 17),
        // arg1=2 writes zone B. Writing A THEN B to the same value lands BOTH on it — verified 22/26/24.
        // (arg1=1 also hits zone A, NOT the passenger — that was the original passenger-stranding bug.)
        val t = tempCelsius.toDouble()
        val a = collector.setAcTemperature(0, t)   // zone A (sets it; transiently strands zone B to 17)
        val b = collector.setAcTemperature(2, t)   // zone B (sets it; leaves zone A) -> both synced at t
        return a || b
    }

    // Local SDK, per-seat (driver=1 / passenger=2), 2 levels — drives the SET_*_SEAT_VENTILATING_STATE
    // feature directly. No cloud (owner's explicit choice). See BydDataCollector.setSeatVentilation.
    override fun setSeatVentilation(position: Int, level: Int): Boolean = collector.setSeatVentilation(position, level)
}
