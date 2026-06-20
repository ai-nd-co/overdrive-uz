package com.overdrive.app.automation

import com.overdrive.app.byd.BydDataCollector
import com.overdrive.app.byd.BydFeatureIds
import com.overdrive.app.monitor.AccMonitor
import java.io.File

/** Live vehicle state exposed to JS as `state`. soc is omitted until first observed. */
class DaemonStateProvider : StateProvider {
    override fun snapshot(): Map<String, Any?> = buildMap {
        put("accOn", runCatching { AccMonitor.isAccOn() }.getOrDefault(false))
        put("sentry", runCatching { AccMonitor.isInSentryMode() }.getOrDefault(false))
        put("charging", Automation.isCharging())
        runCatching { com.overdrive.app.power.SocCutoffMonitor.getLastSocPercent() }
            .getOrNull()?.let { put("soc", it) }
        // Debug rain/outside-sensor probe — only when the flag file exists, so normal snapshots stay
        // lean. A JS scenario can `log('PROBE ' + state.sensors)` to record which signals read live.
        // A value of -1 (call failed) or -10011 (BYD HAL "no such feature") means NOT supported here.
        if (PROBE_FLAG.exists()) put("sensors", probeSensorsString())
    }

    private fun probeSensorsString(): String = runCatching {
        val c = BydDataCollector.getInstance()
        val d = runCatching { c.data }.getOrNull()
        val p = StringBuilder()
        fun add(label: String, v: Int) { p.append(label).append('=').append(v).append(' ') }
        add("wiperFront/body", c.probeFeature("bodywork", BydFeatureIds.WIPER_FRONT_LEVEL))
        add("wiperFront/setting", c.probeFeature("setting", BydFeatureIds.WIPER_FRONT_LEVEL))
        add("wiperRear/body", c.probeFeature("bodywork", BydFeatureIds.WIPER_REAR_AREA_STATE))
        add("rainCloseWindow/body", c.probeFeature("bodywork", BydFeatureIds.BODY_CLOSE_WINDOW_FOR_RAIN))
        add("allowRainyRoof/body", c.probeFeature("bodywork", BydFeatureIds.BODY_CONVERTIBLE_ALLOW_RAINY))
        add("adasHeavyRain/adas", c.probeFeature("adas", BydFeatureIds.ADAS_HEAVY_RAIN))
        add("aqsOutside/ac", c.probeFeature("ac", BydFeatureIds.AC_AQS_OUTSIDE))
        add("airQualityOutside/ac", c.probeFeature("ac", BydFeatureIds.AC_AIRQUALITY_OUTSIDE))
        if (d != null) { p.append("outsideTempC=").append(d.outsideTempC).append(' ').append("pm25Outside=").append(d.pm25Outside) }
        p.toString().trim()
    }.getOrElse { "probe error: ${it.message}" }

    private companion object { val PROBE_FLAG = File("/data/local/tmp/overdrive/probe_sensors") }
}

/** Append-only audit log, capped by size (trims oldest half when exceeded). Fail-safe. */
class FileAuditLog(private val file: File, private val maxBytes: Long = 256 * 1024) : AuditLog {
    override fun record(entry: AuditEntry) {
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText("${entry.ts}\t${entry.kind}\t${entry.detail}\n")
            if (file.length() > maxBytes) {
                val lines = file.readLines()
                file.writeText(lines.takeLast(lines.size / 2).joinToString("\n", postfix = "\n"))
            }
        }
    }
}

/** Routes notify(...) to a caller-supplied sink (daemon log / telegram). */
class LogNotifier(private val sink: (String) -> Unit) : Notifier {
    override fun notify(message: String) = sink("[automation] $message")
}
