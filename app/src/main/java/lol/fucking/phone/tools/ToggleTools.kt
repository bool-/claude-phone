package lol.fucking.phone.tools

import android.content.Context
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.shell.ShellBridge.DeviceSetting
import lol.fucking.phone.shell.ShellBridge.ToggleResult
import org.json.JSONObject
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------
// Settings Android doesn't let apps change themselves, flipped by the Shizuku shell service.
// The current state is read app-side, so "is Wi-Fi on?" works without Shizuku.
// ---------------------------------------------------------------------------------------------

private val TOGGLE_STATES = listOf("on", "off", "toggle", "status")
private val TOGGLE_ALIASES = mapOf("enable" to "on", "disable" to "off", "true" to "on", "false" to "off",
    "switch" to "toggle", "check" to "status", "state" to "status")

private fun shizukuDown(what: String, panel: String?) =
    "Shizuku isn't running, so Claude Phone can't switch $what itself. Tell the user to start Shizuku " +
        "(Android stops it on every reboot)" +
        (panel?.let { ", or open the $it panel with open_settings_panel so they can flip it" } ?: "") + "."

private fun toggleFailed(what: String, reason: String) =
    "The phone refused to change $what ($reason). Tell the user it didn't work."

/** Fire-and-forget work that must outlive the tool call (airplane mode after the reply). */
private val toggleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** One on/off setting: read app-side, set through the shell service. */
internal abstract class ShizukuToggleTool(
    app: Context,
    name: String,
    description: String,
    /** Spoken name: "Wi-Fi", "Bluetooth". */
    private val label: String,
    private val setting: DeviceSetting,
    /** open_settings_panel value to suggest when Shizuku is down, or null. */
    private val panel: String?,
) : BaseTool(app) {
    override val spec = ToolSpec(
        name = name,
        description = description,
        inputSchema = Schema.obj(
            "state" to Schema.string("on, off, toggle, or status to just report it.", TOGGLE_STATES),
            required = listOf("state"),
        ),
    )

    /** Current state, or null when it can't be read. */
    protected abstract fun read(context: Context): Boolean?

    /** How long a change may take to show up in [read]. */
    protected open val settleMs: Long = 4_000

    override fun chipFor(input: JSONObject): String = when (input.str("state")?.lowercase()) {
        "on", "enable" -> "Turning on $label"
        "off", "disable" -> "Turning off $label"
        "status" -> "Checking $label"
        else -> label
    }

    protected fun stateText(on: Boolean) = "$label is ${if (on) "on" else "off"}."

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val state = input.choice("state", TOGGLE_STATES, TOGGLE_ALIASES) ?: "status"
        val current = read(ctx.context)
        if (state == "status") {
            return if (current == null) fail("Couldn't read whether $label is on.", label)
            else ok(stateText(current), "$label ${if (current) "on" else "off"}")
        }
        val target = when (state) {
            "on" -> true
            "off" -> false
            else -> !(current ?: false)
        }
        if (current == target) return ok("$label was already ${if (target) "on" else "off"}.", "$label ${if (target) "on" else "off"}")
        return change(ctx, target)
    }

    protected open suspend fun change(ctx: ToolContext, target: Boolean): ToolResult {
        when (val r = ctx.shell.setDeviceSetting(setting, target)) {
            ToggleResult.NotConnected -> return fail(shizukuDown(label, panel), "Needs Shizuku")
            is ToggleResult.Failed -> return fail(toggleFailed(label, r.reason), "$label not changed")
            ToggleResult.Done -> Unit
        }
        val deadline = System.currentTimeMillis() + settleMs
        var now = read(ctx.context)
        while (now != target && System.currentTimeMillis() < deadline) {
            delay(200)
            now = read(ctx.context)
        }
        val word = if (target) "on" else "off"
        return when (now) {
            target -> ok("$label is $word.", "$label $word")
            null -> ok("Asked the phone to turn $label $word.", "$label $word")
            else -> ok("Asked the phone to turn $label $word; it's still switching.", "$label $word")
        }
    }
}

internal class WifiTool(app: Context) : ShizukuToggleTool(
    app, "wifi",
    "Turns Wi-Fi on or off, toggles it, or reports whether it's on. Needs Shizuku running; works on the lock screen.",
    "Wi-Fi", DeviceSetting.WIFI, "wifi",
) {
    override fun read(context: Context): Boolean? =
        runCatching { context.getSystemService(WifiManager::class.java)?.isWifiEnabled }.getOrNull()
}

internal class BluetoothTool(app: Context) : ShizukuToggleTool(
    app, "bluetooth",
    "Turns Bluetooth on or off, toggles it, or reports whether it's on. Needs Shizuku running; works on the lock screen.",
    "Bluetooth", DeviceSetting.BLUETOOTH, "bluetooth",
) {
    override fun read(context: Context): Boolean? = globalInt(context, Settings.Global.BLUETOOTH_ON)?.let { it != 0 }
}

internal class AirplaneModeTool(app: Context) : ShizukuToggleTool(
    app, "airplane_mode",
    "Turns airplane mode on or off, toggles it, or reports whether it's on. Turning it on cuts the " +
        "connection Claude needs, so it switches on a few seconds after your reply: confirm in a few " +
        "words. Needs Shizuku running; works on the lock screen.",
    "Airplane mode", DeviceSetting.AIRPLANE_MODE, "airplane_mode",
) {
    override fun read(context: Context): Boolean? = globalInt(context, Settings.Global.AIRPLANE_MODE_ON)?.let { it != 0 }

    override suspend fun change(ctx: ToolContext, target: Boolean): ToolResult {
        if (!target) return super.change(ctx, false)
        // Airplane mode drops the network, and with it the reply that confirms it: switch after it.
        if (!ctx.shell.isConnected()) return fail(shizukuDown("airplane mode", "airplane_mode"), "Needs Shizuku")
        val shell = ctx.shell
        toggleScope.launch {
            delay(AIRPLANE_DELAY_MS)
            val r = shell.setDeviceSetting(DeviceSetting.AIRPLANE_MODE, true)
            if (r != ToggleResult.Done) debugLog("airplane mode on failed: $r")
        }
        return ok("Airplane mode turns on in a few seconds, right after you answer.", "Airplane mode on")
    }

    private companion object {
        const val AIRPLANE_DELAY_MS = 6_000L
    }
}

internal class AutoRotateTool(app: Context) : ShizukuToggleTool(
    app, "auto_rotate",
    "Turns screen auto-rotate on or off (\"lock the rotation\" = off), toggles it, or reports it. Needs Shizuku running.",
    "Auto-rotate", DeviceSetting.AUTO_ROTATE, "display",
) {
    override val settleMs = 1_500L
    override fun read(context: Context): Boolean? = systemInt(context, Settings.System.ACCELEROMETER_ROTATION)?.let { it != 0 }
}

internal class LocationServicesTool(app: Context) : ShizukuToggleTool(
    app, "location_services",
    "Turns the phone's location services (GPS) on or off, toggles them, or reports whether they're on. " +
        "Needs Shizuku running.",
    "Location", DeviceSetting.LOCATION, "location",
) {
    override val settleMs = 2_000L
    override fun read(context: Context): Boolean? =
        runCatching { context.getSystemService(LocationManager::class.java)?.isLocationEnabled }.getOrNull()
}

// ---------------------------------------------------------------------------------------------
// Brightness
// ---------------------------------------------------------------------------------------------

internal class BrightnessTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "brightness",
        description = "Sets the screen brightness: level_percent for an exact level (the brightness " +
            "slider's position, \"brightness to 30\"), change up or down for relative (about 20% per " +
            "step), or adaptive on/off for automatic brightness. Setting a level turns adaptive " +
            "brightness off. With nothing else given it reports the current level. Needs Shizuku running.",
        inputSchema = Schema.obj(
            "level_percent" to Schema.integer("Exact level, 0 to 100.", 0, 100),
            "change" to Schema.string("Relative change instead of a level.", listOf("up", "down")),
            "steps" to Schema.integer("For up/down: how many 20% steps. Default 1.", 1, 5),
            "adaptive" to Schema.boolean("True to turn adaptive (automatic) brightness on, false to turn it off."),
        ),
    )

    override fun chipFor(input: JSONObject): String {
        val level = runCatching { input.int("level_percent") }.getOrNull()
        return when {
            level != null -> "Brightness ${level.coerceIn(0, 100)}%"
            input.str("change") == "up" -> "Brightening the screen"
            input.str("change") == "down" -> "Dimming the screen"
            input.has("adaptive") -> "Adaptive brightness"
            else -> "Checking brightness"
        }
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val level = input.int("level_percent")
        val change = input.choice("change", listOf("up", "down"),
            mapOf("brighter" to "up", "increase" to "up", "dimmer" to "down", "decrease" to "down", "dim" to "down"))
        val adaptive = input.bool("adaptive")
        val shell = ctx.shell
        val isAuto = systemInt(ctx.context, Settings.System.SCREEN_BRIGHTNESS_MODE) ==
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC

        if (level == null && change == null && adaptive == null) {
            val now = shell.brightnessPercent()?.roundToInt()
            val text = buildString {
                append(if (now != null) "Brightness is at $now%" else "Brightness level is unknown")
                append(if (isAuto) ", with adaptive brightness on." else ", adaptive brightness off.")
            }
            return ok(text, now?.let { "Brightness $it%" } ?: "Brightness")
        }

        if (level == null && change == null) {
            val on = adaptive!!
            return when (val r = shell.setDeviceSetting(DeviceSetting.AUTO_BRIGHTNESS, on)) {
                ToggleResult.Done -> ok("Adaptive brightness is ${if (on) "on" else "off"}.", "Adaptive ${if (on) "on" else "off"}")
                ToggleResult.NotConnected -> fail(shizukuDown("brightness", "display"), "Needs Shizuku")
                is ToggleResult.Failed -> fail(toggleFailed("brightness", r.reason), "Brightness not changed")
            }
        }

        val target = if (level != null) {
            level.coerceIn(0, 100)
        } else {
            val current = shell.brightnessPercent()
                ?: return if (shell.isConnected()) fail("Couldn't read the current brightness.", "Brightness")
                else fail(shizukuDown("brightness", "display"), "Needs Shizuku")
            val step = 20 * (input.int("steps") ?: 1).coerceIn(1, 5)
            (current.roundToInt() + if (change == "up") step else -step).coerceIn(0, 100)
        }
        return when (val r = shell.setBrightnessPercent(target)) {
            ToggleResult.Done -> {
                val text = when (target) {
                    100 -> "Brightness is at maximum."
                    0 -> "Brightness is at minimum."
                    else -> "Brightness is at $target%."
                }
                ok(if (isAuto) "$text Adaptive brightness is off now." else text, "Brightness $target%")
            }
            ToggleResult.NotConnected -> fail(shizukuDown("brightness", "display"), "Needs Shizuku")
            is ToggleResult.Failed -> fail(toggleFailed("brightness", r.reason), "Brightness not changed")
        }
    }
}

private fun globalInt(context: Context, key: String): Int? =
    runCatching { Settings.Global.getInt(context.contentResolver, key) }.getOrNull()

private fun systemInt(context: Context, key: String): Int? =
    runCatching { Settings.System.getInt(context.contentResolver, key) }.getOrNull()
