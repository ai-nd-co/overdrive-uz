package com.overdrive.app.automation.refresh

import com.overdrive.app.automation.refresh.RefreshAirVehicle.Companion.UNKNOWN
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The parked-glass snapshot: window + sunroof + sunshade positions captured on the ACC-OFF edge and
 * persisted to disk, so the next ACC-ON vent knows where to close the glass back to.
 *
 * Deliberately GLASS-ONLY. The old design also stored AC state + an actuation "plan" to constrain a
 * runtime-captured snapshot through a crash-recovery path; that machinery is gone. The snapshot is now
 * just "where the glass was when you parked" — captured at ACC-off, read at ACC-on, overwritten at the
 * next ACC-off, never auto-cleared. Climate is no longer restored from here (a fixed preset is applied
 * after the vent instead).
 *
 * A field that couldn't be read is [UNKNOWN]; an UNKNOWN window is left untouched on close-back (we
 * never guess a value back onto the bus). Persisted to a plain JSON file under `/data/local/tmp` so it
 * survives an app uninstall (the daemon is a shell `app_process`, not a normal Android app context).
 */
data class RefreshSnapshot(
    val windows: IntArray,   // [LF, RF, LR, RR] parked percents (close-back targets)
    val sunroof: Int,
    val sunshade: Int,
    val takenAt: Long,
) {
    fun toJson(): String = JSONObject().apply {
        put("windows", JSONArray().apply { windows.forEach { put(it) } })
        put("sunroof", sunroof)
        put("sunshade", sunshade)
        put("takenAt", takenAt)
    }.toString()

    /** True when nothing readable came back — a blank capture must NOT clobber a good parked snapshot. */
    fun isBlank(): Boolean = windows.all { it == UNKNOWN } && sunroof == UNKNOWN && sunshade == UNKNOWN

    companion object {
        /** Capture the current glass positions (pure read — no actuation). */
        fun capture(vehicle: RefreshAirVehicle, at: Long): RefreshSnapshot {
            val s = vehicle.readState()
            return RefreshSnapshot(windows = s.windows.copyOf(), sunroof = s.sunroof, sunshade = s.sunshade, takenAt = at)
        }

        fun fromJson(s: String): RefreshSnapshot? = try {
            val o = JSONObject(s)
            val a = o.optJSONArray("windows") ?: JSONArray()
            RefreshSnapshot(
                windows = IntArray(a.length()) { a.getInt(it) },
                sunroof = o.optInt("sunroof", UNKNOWN),
                sunshade = o.optInt("sunshade", UNKNOWN),
                takenAt = o.optLong("takenAt", 0L),
            )
        } catch (t: Throwable) {
            null
        }

        /** Synchronous write. */
        fun persist(file: File, snap: RefreshSnapshot): Boolean = try {
            file.parentFile?.mkdirs()
            file.writeText(snap.toJson())
            true
        } catch (t: Throwable) {
            false
        }

        fun load(file: File): RefreshSnapshot? =
            try { if (file.isFile) fromJson(file.readText()) else null } catch (t: Throwable) { null }
    }
}
