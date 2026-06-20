package com.overdrive.app.automation.refresh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RefreshAirTest {

    /**
     * Stateful fake: window/sun moves update internal position so verify/retry + interlock awaits
     * behave like the real closed loop.
     *  - [stickAt]: once a window reaches this %, it freezes (stalled window).
     *  - [dropRestoreMoves]: drop the first N closing moves (daemon dropping a write).
     *  - [blank]: all reads return UNKNOWN (no glass data).
     *  - [seatVentOk]: setSeatVentilation result (false = unsupported trim).
     * Sun commands: OPEN(1)->100, CLOSE(2)->0, HALF(4)->50.
     */
    private class FakeVehicle(
        windows: IntArray = intArrayOf(0, 0, 0, 0),
        sunroof: Int = 0, sunshade: Int = 0,
        private val stickAt: Int? = null,
        private var dropRestoreMoves: Int = 0,
        private val blank: Boolean = false,
        private val seatVentOk: Boolean = true,
        private val rejectRedundantSunClose: Boolean = false,
    ) : RefreshAirVehicle {
        val calls = mutableListOf<String>()
        private val cur = windows.copyOf()
        private var roof = sunroof
        private var shade = sunshade
        private val U = RefreshAirVehicle.UNKNOWN

        override fun readState() =
            if (blank) RefreshReadout(intArrayOf(U, U, U, U), U, U)
            else RefreshReadout(cur.copyOf(), roof, shade)
        override fun windowPercent(area: Int) = if (blank) U else if (area in 1..4) cur[area - 1] else U
        override fun sunroofPercent() = if (blank) U else roof
        override fun sunshadePercent() = if (blank) U else shade
        override fun moveWindowToPercent(area: Int, percent: Int): Boolean {
            calls += "win$area=$percent"
            if (area !in 1..4) return false
            val closing = percent < cur[area - 1]
            if (closing && dropRestoreMoves > 0) { dropRestoreMoves--; return true }
            if (cur[area - 1] != stickAt) cur[area - 1] = percent
            return true
        }
        override fun sunPanelCommand(area: Int, command: Int): Boolean {
            calls += "sun$area:$command"
            val pos0 = if (area == 5) roof else shade
            if (command == 2 && pos0 <= 0 && rejectRedundantSunClose) return false
            val pos = when (command) { 1 -> 100; 2 -> 0; 4 -> 50; else -> -2 }
            if (pos >= 0) { if (area == 5) roof = pos else shade = pos }
            return true
        }
        override fun setAcPower(on: Boolean): Boolean { calls += "acPower=$on"; return true }
        override fun setAcAutoMode(on: Boolean): Boolean { calls += "auto=$on"; return true }
        override fun setAcCycleMode(mode: Int): Boolean { calls += "cycle=$mode"; return true }
        override fun setAcFanLevel(level: Int): Boolean { calls += "fan=$level"; return true }
        override fun setAcTemperature(tempCelsius: Int): Boolean { calls += "temp=$tempCelsius"; return true }
        override fun setAcMaxCooling(on: Boolean): Boolean { calls += "maxCool=$on"; return true }
        override fun setSeatVentilation(position: Int, level: Int): Boolean { calls += "seat=$position:$level"; return seatVentOk }
    }

    private fun tmp() = File.createTempFile("refresh_air_snap", ".json").apply { delete() }
    private fun orchestrator(v: RefreshAirVehicle, file: File) =
        RefreshAir(v, file, { }, clock = { 1_000L }, sleep = { })
    private fun cfg(extra: RefreshAirConfig.() -> RefreshAirConfig = { this }) =
        RefreshAirConfig(ventSeconds = 1).extra()

    // ---- ACC-OFF: snapshot parked glass ----

    @Test fun accOff_snapshotsPreParkPositions_thenShutsAllGlass() {
        // Window 1 cracked at 50 + window 3 at 30 when parking. Snapshot must record the PRE-park
        // positions (so the next vent can restore them), then shut everything to 0.
        val v = FakeVehicle(windows = intArrayOf(50, 0, 30, 0), sunroof = 0, sunshade = 0)
        val file = tmp()
        val r = orchestrator(v, file).snapshotParked(cfg(), dryRun = false)
        assertTrue("ok: ${r.detail}", r.ok)
        val saved = RefreshSnapshot.load(file)!!
        assertEquals("snapshot is PRE-park (50)", 50, saved.windows[0])
        assertEquals(30, saved.windows[2])
        assertTrue("shut window 1", v.calls.contains("win1=0"))
        assertTrue("shut window 3", v.calls.contains("win3=0"))
    }

    @Test fun accOff_snapshotOnly_whenCloseDisabled() {
        val v = FakeVehicle(windows = intArrayOf(50, 0, 0, 0))
        val file = tmp()
        val r = orchestrator(v, file).snapshotParked(cfg { copy(closeGlassOnPark = false) }, dryRun = false)
        assertTrue(r.ok)
        assertTrue("no actuation when close-on-park disabled", v.calls.isEmpty())
        assertEquals(50, RefreshSnapshot.load(file)!!.windows[0])
    }

    @Test fun accOff_blankGlass_doesNotClobber_norShut() {
        val file = tmp()
        RefreshSnapshot.persist(file, RefreshSnapshot(intArrayOf(30, 0, 0, 0), 0, 0, 1_000L))
        val v = FakeVehicle(blank = true)
        val r = orchestrator(v, file).snapshotParked(cfg(), dryRun = false)
        assertTrue(r.ok)
        assertTrue("blank read → no shut", v.calls.isEmpty())
        assertEquals("prior snapshot preserved", 30, RefreshSnapshot.load(file)!!.windows[0])
    }

    // ---- ACC-ON: vent -> close back -> preset ----

    private fun parked(file: File, windows: IntArray = intArrayOf(0, 0, 0, 0), sunroof: Int = 0, sunshade: Int = 0) =
        RefreshSnapshot.persist(file, RefreshSnapshot(windows, sunroof, sunshade, 1_000L))

    @Test fun accOn_maxCoolDuringVent_thenComfortRestore() {
        val v = FakeVehicle(windows = intArrayOf(0, 0, 0, 0))
        val file = tmp(); parked(file)
        val preset = ClimatePreset(acOn = true, comfortTempC = 24, driverSeatVentLevel = 1, passengerSeatVentLevel = 2)
        val r = orchestrator(v, file).run(cfg { copy(ventMaxCool = true, climatePreset = preset) }, dryRun = false)
        assertTrue("ok: ${r.detail}", r.ok); assertFalse(r.closeIncomplete); assertTrue(r.glassMoved)
        // vent open then close back
        assertTrue(v.calls.contains("win1=50")); assertTrue(v.calls.contains("win1=0"))
        val maxc = v.calls.indexOf("maxCool=true")     // engaged during the open vent (flush)
        val closeBack = v.calls.indexOf("win1=0")      // close-back marker
        val temp = v.calls.indexOf("temp=24")          // synced comfort restored after
        val ds = v.calls.indexOf("seat=1:1"); val ps = v.calls.indexOf("seat=2:2")
        assertTrue("max-cool engaged during vent", maxc >= 0)
        assertTrue("max-cool BEFORE close-back (during the open vent)", maxc < closeBack)
        assertTrue("comfort temp restored after", temp >= 0); assertTrue("temp AFTER close-back", temp > closeBack)
        assertTrue("driver seat", ds >= 0); assertTrue("passenger seat", ps >= 0)
        // ends at the synced comfort temp, NOT max-cool: no max-cool re-engaged after the comfort temp
        assertTrue("no max-cool after comfort", v.calls.withIndex().none { (i, c) -> c == "maxCool=true" && i > temp })
        assertTrue("no AUTO set", v.calls.none { it.startsWith("auto=") })
    }

    @Test fun accOn_noParkedSnapshot_fallbackCapturesCurrentGlass() {
        val v = FakeVehicle(windows = intArrayOf(20, 0, 0, 0))  // parked at 20, no file
        val file = tmp()
        val r = orchestrator(v, file).run(cfg(), dryRun = false)
        assertTrue(r.ok)
        assertTrue("opened to 50", v.calls.contains("win1=50"))
        assertTrue("closed back to fallback-captured 20", v.calls.contains("win1=20"))
    }

    @Test fun accOn_doesNotBlockWhenSnapshotPresent() {
        val v = FakeVehicle()
        val file = tmp(); parked(file)
        val r = orchestrator(v, file).run(cfg(), dryRun = false)
        assertTrue("a present parked snapshot must NOT block the run", r.ok)
        assertFalse("Blocked", r.step == "Blocked")
    }

    @Test fun closeBack_windowSelfHealsAfterDroppedClose() {
        val v = FakeVehicle(windows = intArrayOf(0, 0, 0, 0), dropRestoreMoves = 1)
        val file = tmp(); parked(file)
        val r = orchestrator(v, file).run(cfg(), dryRun = false)
        assertTrue("self-healed: ${r.detail}", r.ok); assertFalse(r.closeIncomplete)
    }

    @Test fun closeBack_stalledWindow_reportsCloseIncomplete() {
        val v = FakeVehicle(windows = intArrayOf(0, 0, 0, 0), stickAt = 50)
        val file = tmp(); parked(file)
        val r = orchestrator(v, file).run(cfg(), dryRun = false)
        assertTrue("close-back incomplete", r.closeIncomplete)
        assertFalse(r.ok)
    }

    @Test fun sunPanels_interlock_shadeBeforeRoof_open_roofBeforeShade_close() {
        val v = FakeVehicle(sunroof = 0, sunshade = 0)
        val file = tmp(); parked(file, sunroof = 0, sunshade = 0)
        val r = orchestrator(v, file).run(cfg { copy(ventSunPanels = true) }, dryRun = false)
        assertTrue("ok: ${r.detail}", r.ok)
        val shadeOpen = v.calls.indexOf("sun6:1"); val roofOpen = v.calls.indexOf("sun5:4")
        assertTrue(shadeOpen >= 0); assertTrue(roofOpen >= 0); assertTrue("shade before roof", shadeOpen < roofOpen)
        val roofClose = v.calls.indexOf("sun5:2"); val shadeClose = v.calls.indexOf("sun6:2")
        assertTrue(roofClose >= 0); assertTrue(shadeClose >= 0); assertTrue("roof before shade", roofClose < shadeClose)
    }

    @Test fun seatVentUnsupported_isNonFatal() {
        val v = FakeVehicle(seatVentOk = false)
        val file = tmp(); parked(file)
        val preset = ClimatePreset(comfortTempC = 24, driverSeatVentLevel = 1)
        val r = orchestrator(v, file).run(cfg { copy(climatePreset = preset) }, dryRun = false)
        assertTrue("attempted the seat command", v.calls.contains("seat=1:1"))
        assertTrue("completed (not Error)", r.step.startsWith("Done"))
        assertTrue("rest of preset still applied", v.calls.contains("temp=24"))
    }

    @Test fun accOn_blankGlass_noSnapshot_abortsWithoutActuation() {
        // No parked snapshot + fallback capture is blank → no usable close-back target → must abort
        // before opening anything (never open glass we can't close back).
        val v = FakeVehicle(blank = true)
        val r = orchestrator(v, tmp()).run(cfg(), dryRun = false)
        assertFalse(r.ok); assertEquals("Aborted", r.step)
        assertFalse("no glass actuation", v.calls.any { it.startsWith("win") || it.startsWith("sun") })
    }

    @Test fun dryRun_touchesNothing() {
        val v = FakeVehicle()
        val file = tmp(); parked(file)
        val r = orchestrator(v, file).run(cfg { copy(ventSunPanels = true) }, dryRun = true)
        assertTrue(r.ok); assertTrue(r.dryRun)
        assertTrue("dry-run must not actuate", v.calls.isEmpty())
    }

    // ---- manual close lever ----

    @Test fun manualRestore_closesGlassToParked_noPreset_noVent() {
        val v = FakeVehicle(windows = intArrayOf(50, 50, 50, 50))  // currently open
        val file = tmp(); parked(file)  // parked = all closed
        val r = orchestrator(v, file).closeGlassToParked(dryRun = false)
        assertTrue("closed: ${r.detail}", r.ok)
        assertTrue(v.calls.contains("win1=0"))
        assertFalse("no preset on manual close", v.calls.any { it.startsWith("maxCool") || it.startsWith("seat") || it.startsWith("temp") })
    }

    @Test fun manualRestore_idempotent_alreadyClosed() {
        // Recovery-of-already-closed regression: sun panels read closed + firmware rejects redundant CLOSE.
        val v = FakeVehicle(windows = intArrayOf(0, 0, 0, 0), sunroof = 0, sunshade = 0, rejectRedundantSunClose = true)
        val file = tmp(); parked(file)
        val r = orchestrator(v, file).closeGlassToParked(dryRun = false)
        assertTrue("idempotent close ok: ${r.detail}", r.ok)
        assertFalse(r.closeIncomplete)
        assertFalse("no sun CLOSE issued (already closed)", v.calls.any { it == "sun5:2" || it == "sun6:2" })
    }
}
