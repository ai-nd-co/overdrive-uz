package com.overdrive.app.ui.fragment.settings

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.overdrive.app.R
import com.overdrive.app.util.DaemonHttpClient
import org.json.JSONObject
import java.io.BufferedReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Settings → Refresh Air pane.
 *
 * Native Material-3 mirror of the daemon's `refreshAir` automation config
 * (UnifiedConfigManager "refreshAir" section + nested `climatePreset`). All
 * reads / writes hit the in-process daemon over `http://127.0.0.1:8080`:
 *
 *   GET  /api/automation/refresh-air/config   -> full refreshAir config section
 *   POST /api/automation/refresh-air/config   -> shallow section-merge + persist
 *   GET  /api/automation/refresh-air          -> live status (running, snapshot, last step)
 *   POST /api/automation/refresh-air          -> start a run ({dryRun?})
 *   POST /api/automation/refresh-air/restore  -> close glass back to parked ({dryRun?})
 *
 * Auth: every call goes through [DaemonHttpClient], which attaches the
 * `byd_session` JWT cookie (same path the WebView shell uses) and forces
 * Proxy.NO_PROXY so daemon traffic never routes through sing-box.
 *
 * Threading: all HTTP is off the looper on a single-thread executor; UI is
 * posted back on [mainHandler] behind `isAdded` guards. A [populating] flag
 * suppresses the control-change listeners while LOAD applies server state so
 * the initial populate doesn't echo a save back per control.
 *
 * Robustness: every network call is in try/catch and degrades to null/"".
 * The status card shows "daemon offline" when the daemon is unreachable; the
 * page never crashes if the daemon is down.
 */
class SettingsRefreshAirFragment : Fragment(R.layout.fragment_settings_refresh_air) {

    // Status (read-only)
    private lateinit var tvStatusArmed: TextView
    private lateinit var tvStatusMode: TextView
    private lateinit var tvStatusSnapshot: TextView
    private lateinit var tvStatusLast: TextView

    // Trigger
    private lateinit var swEnable: MaterialSwitch
    private lateinit var swDryRun: MaterialSwitch
    private lateinit var swSnapshotOnPark: MaterialSwitch
    private lateinit var swCloseOnPark: MaterialSwitch

    // Vent
    private lateinit var swOpenWindows: MaterialSwitch
    private lateinit var swOpenRoof: MaterialSwitch
    private lateinit var swMaxCool: MaterialSwitch
    private lateinit var sliderWindowPct: Slider
    private lateinit var tvWindowPctValue: TextView
    private lateinit var sliderVentSeconds: Slider
    private lateinit var tvVentSecondsValue: TextView

    // Comfort
    private lateinit var swComfortAc: MaterialSwitch
    private lateinit var sliderComfortTemp: Slider
    private lateinit var tvComfortTempValue: TextView
    private lateinit var rowDriverSeat: View
    private lateinit var tvDriverSeat: TextView
    private lateinit var rowPassengerSeat: View
    private lateinit var tvPassengerSeat: TextView

    // Actions
    private lateinit var btnTestDryRun: MaterialButton
    private lateinit var btnRunLive: MaterialButton
    private lateinit var btnCloseToParked: MaterialButton

    /**
     * The full climatePreset object is sent as one unit on every sub-field
     * change (the server shallow-merges at section level only, so a partial
     * climatePreset would drop the omitted seat/temp/AC keys). We track the
     * current values here so a seat-dialog or temp-slider change can rebuild
     * the whole 4-field object.
     */
    private var comfortAcOn = true
    private var comfortTempC = 24
    private var driverSeatLevel = 0
    private var passengerSeatLevel = 0

    /**
     * True while LOAD is applying server state to the controls. Listeners
     * check this and skip the save so the initial populate doesn't fire a
     * POST per control.
     */
    private var populating = false

    private var io: ExecutorService? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Status
        tvStatusArmed = view.findViewById(R.id.rowStatusArmed)
        tvStatusMode = view.findViewById(R.id.rowStatusMode)
        tvStatusSnapshot = view.findViewById(R.id.rowStatusSnapshot)
        tvStatusLast = view.findViewById(R.id.rowStatusLast)

        // Trigger
        swEnable = view.findViewById(R.id.swEnable)
        swDryRun = view.findViewById(R.id.swDryRun)
        swSnapshotOnPark = view.findViewById(R.id.swSnapshotOnPark)
        swCloseOnPark = view.findViewById(R.id.swCloseOnPark)

        // Vent
        swOpenWindows = view.findViewById(R.id.swOpenWindows)
        swOpenRoof = view.findViewById(R.id.swOpenRoof)
        swMaxCool = view.findViewById(R.id.swMaxCool)
        sliderWindowPct = view.findViewById(R.id.sliderWindowPct)
        tvWindowPctValue = view.findViewById(R.id.tvWindowPctValue)
        sliderVentSeconds = view.findViewById(R.id.sliderVentSeconds)
        tvVentSecondsValue = view.findViewById(R.id.tvVentSecondsValue)

        // Comfort
        swComfortAc = view.findViewById(R.id.swComfortAc)
        sliderComfortTemp = view.findViewById(R.id.sliderComfortTemp)
        tvComfortTempValue = view.findViewById(R.id.tvComfortTempValue)
        rowDriverSeat = view.findViewById(R.id.rowDriverSeat)
        tvDriverSeat = view.findViewById(R.id.tvDriverSeat)
        rowPassengerSeat = view.findViewById(R.id.rowPassengerSeat)
        tvPassengerSeat = view.findViewById(R.id.tvPassengerSeat)

        // Actions
        btnTestDryRun = view.findViewById(R.id.btnTestDryRun)
        btnRunLive = view.findViewById(R.id.btnRunLive)
        btnCloseToParked = view.findViewById(R.id.btnCloseToParked)

        wireControls()
        loadState()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        io?.shutdownNow()
        io = null
    }

    private fun executor(): ExecutorService =
        io ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "RefreshAirSettingsIO").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }.also { io = it }

    // -------------------------------------------------------------------
    // Wiring
    // -------------------------------------------------------------------

    private fun wireControls() {
        // Trigger switches → single-key config POSTs.
        swEnable.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("onWakeEnabled", checked)
        }
        swDryRun.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("dryRun", checked)
        }
        swSnapshotOnPark.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("snapshotOnPark", checked)
        }
        swCloseOnPark.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("closeGlassOnPark", checked)
        }

        // Vent switches.
        swOpenWindows.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("openWindows", checked)
        }
        swOpenRoof.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("ventSunPanels", checked)
        }
        swMaxCool.setOnCheckedChangeListener { _, checked ->
            if (!populating) saveKey("ventMaxCool", checked)
        }

        // Vent sliders. Update the live label on every change; persist only
        // when the user lifts (onStopTrackingTouch) to avoid a POST per step.
        sliderWindowPct.addOnChangeListener { _, value, _ ->
            tvWindowPctValue.text = "${value.toInt()}%"
        }
        sliderWindowPct.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                if (!populating) saveKey("windowPercent", slider.value.toInt())
            }
        })

        sliderVentSeconds.addOnChangeListener { _, value, _ ->
            tvVentSecondsValue.text = "${value.toInt()}s"
        }
        sliderVentSeconds.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                if (!populating) saveKey("ventSeconds", slider.value.toInt())
            }
        })

        // Comfort AC.
        swComfortAc.setOnCheckedChangeListener { _, checked ->
            comfortAcOn = checked
            if (!populating) saveClimatePreset()
        }

        // Comfort temp slider.
        sliderComfortTemp.addOnChangeListener { _, value, _ ->
            comfortTempC = value.toInt()
            tvComfortTempValue.text = "${value.toInt()}°C"
        }
        sliderComfortTemp.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                comfortTempC = slider.value.toInt()
                if (!populating) saveClimatePreset()
            }
        })

        // Seat-cooling drill rows → single-choice dialogs.
        rowDriverSeat.setOnClickListener { showSeatDialog(isDriver = true) }
        rowPassengerSeat.setOnClickListener { showSeatDialog(isDriver = false) }

        // Actions.
        btnTestDryRun.setOnClickListener { runRefresh(dryRun = true) }
        btnRunLive.setOnClickListener { confirmRunLive() }
        btnCloseToParked.setOnClickListener { restoreToParked() }
    }

    // -------------------------------------------------------------------
    // Load
    // -------------------------------------------------------------------

    private fun loadState() {
        executor().execute {
            val configBody = httpGet("/api/automation/refresh-air/config")
            val statusBody = httpGet("/api/automation/refresh-air")
            val config = parse(configBody)
            val status = parse(statusBody)
            mainHandler.post {
                if (!isAdded || view == null) return@post
                if (config != null) applyConfig(config)
                applyStatus(status, daemonReachable = configBody != null || statusBody != null)
            }
        }
    }

    /** Push server config into the controls with listeners suppressed. */
    private fun applyConfig(cfg: JSONObject) {
        populating = true
        try {
            swEnable.isChecked = cfg.optBoolean("onWakeEnabled", false)
            swDryRun.isChecked = cfg.optBoolean("dryRun", true)
            swSnapshotOnPark.isChecked = cfg.optBoolean("snapshotOnPark", true)
            swCloseOnPark.isChecked = cfg.optBoolean("closeGlassOnPark", false)

            swOpenWindows.isChecked = cfg.optBoolean("openWindows", true)
            swOpenRoof.isChecked = cfg.optBoolean("ventSunPanels", false)
            swMaxCool.isChecked = cfg.optBoolean("ventMaxCool", true)

            val windowPct = cfg.optInt("windowPercent", 50)
                .coerceIn(0, 100).let { it - (it % 5) }
            sliderWindowPct.value = windowPct.toFloat()
            tvWindowPctValue.text = "$windowPct%"

            val ventSecs = cfg.optInt("ventSeconds", 30)
                .coerceIn(5, 120).let { it - (it % 5) }.coerceAtLeast(5)
            sliderVentSeconds.value = ventSecs.toFloat()
            tvVentSecondsValue.text = "${ventSecs}s"

            val preset = cfg.optJSONObject("climatePreset")
            comfortAcOn = preset?.optBoolean("acOn", true) ?: true
            comfortTempC = (preset?.optInt("comfortTempC", 24) ?: 24).coerceIn(17, 33)
            driverSeatLevel = (preset?.optInt("driverSeatVentLevel", 0) ?: 0).coerceIn(0, 2)
            passengerSeatLevel = (preset?.optInt("passengerSeatVentLevel", 0) ?: 0).coerceIn(0, 2)

            swComfortAc.isChecked = comfortAcOn
            sliderComfortTemp.value = comfortTempC.toFloat()
            tvComfortTempValue.text = "${comfortTempC}°C"
            tvDriverSeat.text = seatLabel(driverSeatLevel)
            tvPassengerSeat.text = seatLabel(passengerSeatLevel)
        } finally {
            populating = false
        }
    }

    private fun applyStatus(status: JSONObject?, daemonReachable: Boolean) {
        if (!daemonReachable || status == null) {
            tvStatusArmed.text = "daemon offline"
            tvStatusMode.text = "--"
            tvStatusSnapshot.text = "--"
            tvStatusLast.text = "--"
            return
        }
        val running = status.optBoolean("running", false)
        val onWake = status.optBoolean("onWakeEnabled", false)
        val dryRun = status.optBoolean("dryRunConfigured", true)
        val snapshot = status.optBoolean("parkedSnapshot", false)
        val last = status.optJSONObject("last")
        val step = last?.optString("step")?.takeIf { it.isNotEmpty() } ?: "Idle"

        tvStatusArmed.text = when {
            running -> "Running"
            onWake -> "Armed"
            else -> "Off"
        }
        tvStatusMode.text = if (dryRun) "Dry-run" else "Live"
        tvStatusSnapshot.text = if (snapshot) "Captured" else "None"
        tvStatusLast.text = step
    }

    /** Refresh just the status card (after an action). */
    private fun refreshStatus() {
        executor().execute {
            val statusBody = httpGet("/api/automation/refresh-air")
            val status = parse(statusBody)
            mainHandler.post {
                if (!isAdded || view == null) return@post
                applyStatus(status, daemonReachable = statusBody != null)
            }
        }
    }

    // -------------------------------------------------------------------
    // Save
    // -------------------------------------------------------------------

    /** POST a single config key. Booleans for switches, ints for sliders. */
    private fun saveKey(key: String, value: Any) {
        val body = JSONObject().apply { put(key, value) }.toString()
        executor().execute { httpPost("/api/automation/refresh-air/config", body) }
    }

    /**
     * POST the WHOLE climatePreset object. The server shallow-merges at
     * section level, so a partial climatePreset would clobber the omitted
     * sub-fields — always send all four.
     */
    private fun saveClimatePreset() {
        val preset = JSONObject().apply {
            put("acOn", comfortAcOn)
            put("comfortTempC", comfortTempC)
            put("driverSeatVentLevel", driverSeatLevel)
            put("passengerSeatVentLevel", passengerSeatLevel)
        }
        val body = JSONObject().apply { put("climatePreset", preset) }.toString()
        executor().execute { httpPost("/api/automation/refresh-air/config", body) }
    }

    // -------------------------------------------------------------------
    // Seat dialog
    // -------------------------------------------------------------------

    private fun showSeatDialog(isDriver: Boolean) {
        val ctx = context ?: return
        val labels = arrayOf(seatLabel(0), seatLabel(1), seatLabel(2))
        val current = if (isDriver) driverSeatLevel else passengerSeatLevel
        val title = if (isDriver) "Driver seat cooling" else "Passenger seat cooling"

        MaterialAlertDialogBuilder(ctx)
            .setTitle(title)
            .setSingleChoiceItems(labels, current.coerceIn(0, 2)) { dialog, which ->
                if (isDriver) {
                    driverSeatLevel = which
                    tvDriverSeat.text = seatLabel(which)
                } else {
                    passengerSeatLevel = which
                    tvPassengerSeat.text = seatLabel(which)
                }
                saveClimatePreset()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 0 = Off, 1 = Low, 2 = High. */
    private fun seatLabel(level: Int): String = when (level) {
        2 -> "High"
        1 -> "Low"
        else -> "Off"
    }

    // -------------------------------------------------------------------
    // Actions
    // -------------------------------------------------------------------

    private fun runRefresh(dryRun: Boolean) {
        val body = JSONObject().apply { put("dryRun", dryRun) }.toString()
        executor().execute {
            val resp = httpPost("/api/automation/refresh-air", body)
            mainHandler.post {
                if (!isAdded) return@post
                toast(summarize(resp, if (dryRun) "Dry-run started" else "Live run started"))
                refreshStatus()
            }
        }
    }

    private fun confirmRunLive() {
        val ctx = context ?: return
        MaterialAlertDialogBuilder(ctx)
            .setTitle("Run Refresh Air now")
            .setMessage("This opens the windows/roof and runs the AC now. Continue?")
            .setPositiveButton("Run now") { _, _ -> runRefresh(dryRun = false) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun restoreToParked() {
        val body = JSONObject().apply { put("dryRun", false) }.toString()
        executor().execute {
            val resp = httpPost("/api/automation/refresh-air/restore", body)
            mainHandler.post {
                if (!isAdded) return@post
                toast(summarize(resp, "Closing glass to parked"))
                refreshStatus()
            }
        }
    }

    /** Build a short human line from a daemon response (falls back to default). */
    private fun summarize(resp: String?, default: String): String {
        if (resp == null) return "Daemon unreachable"
        val obj = parse(resp) ?: return default
        obj.optString("error").takeIf { it.isNotEmpty() }?.let { return "Error: $it" }
        obj.optString("step").takeIf { it.isNotEmpty() }?.let { return it }
        if (obj.has("started")) {
            val dry = obj.optBoolean("dryRun", false)
            return if (obj.optBoolean("started", false)) {
                if (dry) "Dry-run started" else "Live run started"
            } else "Run rejected (already in flight)"
        }
        return default
    }

    private fun toast(msg: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    // -------------------------------------------------------------------
    // HTTP (off the main thread; never throws)
    // -------------------------------------------------------------------

    /** GET [path] from the daemon. Returns the body, or null on any failure. */
    private fun httpGet(path: String): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = DaemonHttpClient.open(path, "GET", connectTimeoutMs = 5000, readTimeoutMs = 5000)
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "GET $path failed: ${t.message}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    /** POST [jsonBody] to [path]. Returns the body, or null on any failure. */
    private fun httpPost(path: String, jsonBody: String): String? {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = DaemonHttpClient.open(path, "POST", connectTimeoutMs = 5000, readTimeoutMs = 5000)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use(BufferedReader::readText)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "POST $path failed: ${t.message}")
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun parse(body: String?): JSONObject? =
        body?.let { try { JSONObject(it) } catch (_: Throwable) { null } }

    private companion object {
        private const val TAG = "SettingsRefreshAir"
    }
}
