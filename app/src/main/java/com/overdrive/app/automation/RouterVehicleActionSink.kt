package com.overdrive.app.automation

import com.overdrive.app.byd.routing.VehicleCommandRouter

/**
 * Android adapter: maps automation action names to VehicleCommandRouter commands, so JS
 * scenarios inherit the router's PIN gate, rate limiting, and cloud/SDK dual-path. Trunk
 * commands are never mapped here (defense in depth on top of ScriptHost's trunk block).
 */
class RouterVehicleActionSink(
    private val router: VehicleCommandRouter = VehicleCommandRouter.getInstance(),
    private val defaultTempC: Double = 23.0,
) : VehicleActionSink {

    override fun execute(action: String, args: Map<String, Any?>): ActionResult {
        if (action.contains("trunk", ignoreCase = true)) {
            return ActionResult(false, "trunk actions are not allowed")
        }
        // Refresh Air is an orchestration (snapshot/restore + closed loops), not a single router
        // command, so it bypasses VehicleCommandRouter and runs on its own worker. We only reach here
        // when the engine is Live (dry-run is short-circuited upstream in ScriptHost.vehicleCall), so
        // start a real (live) vent.
        if (action == "refresh-air") {
            return try {
                val accepted = com.overdrive.app.automation.refresh.RefreshAirManager.runAsync(false)
                ActionResult(accepted, if (accepted) "refresh-air started" else "refresh-air rejected (already in flight)")
            } catch (e: Exception) {
                ActionResult(false, "refresh-air error: ${e.message}")
            }
        }
        val cmd: VehicleCommandRouter.VehicleCommand = when (action) {
            "lock" -> VehicleCommandRouter.LockCommand()
            "unlock" -> VehicleCommandRouter.UnlockCommand()
            "windows-close-all" -> VehicleCommandRouter.CloseAllWindowsCommand()
            "flash" -> VehicleCommandRouter.FlashLightsCommand()
            "climate-on" -> VehicleCommandRouter.ClimateOnCommand((args["tempC"] as? Number)?.toDouble() ?: defaultTempC)
            "climate-off" -> VehicleCommandRouter.ClimateOffCommand()
            "sunroof" -> VehicleCommandRouter.SunroofCommand(panelCommand(args["action"]) ?: return ActionResult(false, "sunroof needs action open|close|stop"))
            "sunshade" -> VehicleCommandRouter.SunshadeCommand(panelCommand(args["action"]) ?: return ActionResult(false, "sunshade needs action open|close|stop"))
            "climate-temp" -> {
                val t = (args["tempC"] as? Number)?.toDouble()
                if (t == null || !t.isFinite() || t < 16.0 || t > 33.0) return ActionResult(false, "climate-temp needs 16..33 C")
                VehicleCommandRouter.ClimateSetTempCommand(0, t)
            }
            "climate-fan" -> {
                val l = (args["level"] as? Number)?.toDouble()
                if (l == null || !l.isFinite() || l < 0.0 || l > 7.0 || l != Math.floor(l)) {
                    return ActionResult(false, "climate-fan needs integer level 0..7")
                }
                VehicleCommandRouter.ClimateSetFanCommand(l.toInt())
            }
            "lights" -> {
                val raw = args["on"]
                val on = when {
                    !args.containsKey("on") -> true        // omitted -> on
                    raw is Boolean -> raw
                    else -> return ActionResult(false, "lights needs a boolean")
                }
                VehicleCommandRouter.LightsCommand(on)
            }
            else -> return ActionResult(false, "unknown action: $action")
        }
        return try {
            val res = router.execute(cmd)
            val ok = res.outcome == VehicleCommandRouter.Outcome.SUCCESS
            ActionResult(ok, "${res.pathString()}:${res.outcome} ${res.displayMessage ?: ""}".trim())
        } catch (e: Exception) {
            ActionResult(false, "router error: ${e.message}")
        }
    }

    /**
     * Map an open/close/stop action to the BYD panel command int (1/2/3). Accepts only real
     * strings (JS String/ConsString are CharSequence); a non-string arg returns null -> rejected,
     * so e.g. a number whose text form is "open" cannot actuate.
     */
    private fun panelCommand(v: Any?): Int? = when ((v as? CharSequence)?.toString()?.lowercase()) {
        "open" -> 1
        "close" -> 2
        "stop" -> 3
        else -> null
    }
}
