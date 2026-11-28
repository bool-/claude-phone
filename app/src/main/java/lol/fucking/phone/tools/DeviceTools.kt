package lol.fucking.phone.tools

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.roundToInt

// ---------------------------------------------------------------------------------------------
// Flashlight
// ---------------------------------------------------------------------------------------------

internal class FlashlightTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "flashlight",
        description = "Turns the phone's flashlight (the back camera's flash) on, off, or toggles it. " +
            "Works on the lock screen.",
        inputSchema = Schema.obj(
            "state" to Schema.string("on, off, or toggle.", listOf("on", "off", "toggle")),
            required = listOf("state"),
        ),
    )

    override fun chipFor(input: JSONObject): String = when (input.str("state")?.lowercase()) {
        "on" -> "Turning on the flashlight"
        "off" -> "Turning off the flashlight"
        else -> "Flashlight"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val state = input.choice("state", listOf("on", "off", "toggle")) ?: "toggle"
        val cameras = ctx.context.getSystemService(CameraManager::class.java)
            ?: return fail("This phone has no camera service, so no flashlight.", "No flashlight")
        val id = torchCamera(cameras) ?: return fail("This phone has no camera flash.", "No flashlight")
        val turnOn = when (state) {
            "on" -> true
            "off" -> false
            else -> !(torchState(cameras, id) ?: false)
        }
        return try {
            cameras.setTorchMode(id, turnOn)
            ok(if (turnOn) "Flashlight on." else "Flashlight off.", if (turnOn) "Flashlight on" else "Flashlight off")
        } catch (e: CameraAccessException) {
            fail("The camera is in use by another app, so the flashlight can't change right now.", "Camera busy")
        }
    }

    private fun torchCamera(cameras: CameraManager): String? {
        val ids = cameras.cameraIdList
        fun hasFlash(id: String) = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        fun isBack(id: String) = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
        return ids.firstOrNull { hasFlash(it) && isBack(it) } ?: ids.firstOrNull { hasFlash(it) }
    }

    /** Current torch state: the callback reports it immediately on registration. Null if unknown. */
    private suspend fun torchState(cameras: CameraManager, id: String): Boolean? {
        var callback: CameraManager.TorchCallback? = null
        try {
            return withTimeoutOrNull(800) {
                suspendCancellableCoroutine<Boolean?> { cont ->
                    val done = AtomicBoolean(false)
                    fun finish(value: Boolean?) {
                        if (done.compareAndSet(false, true) && cont.isActive) cont.resume(value)
                    }
                    val cb = object : CameraManager.TorchCallback() {
                        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                            if (cameraId == id) finish(enabled)
                        }

                        override fun onTorchModeUnavailable(cameraId: String) {
                            if (cameraId == id) finish(null)
                        }
                    }
                    callback = cb
                    cameras.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
                }
            }
        } finally {
            callback?.let { runCatching { cameras.unregisterTorchCallback(it) } }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Volume, ringer, Do Not Disturb
// ---------------------------------------------------------------------------------------------

private val STREAMS = linkedMapOf(
    "media" to AudioManager.STREAM_MUSIC,
    "ring" to AudioManager.STREAM_RING,
    "notification" to AudioManager.STREAM_NOTIFICATION,
    "alarm" to AudioManager.STREAM_ALARM,
    "call" to AudioManager.STREAM_VOICE_CALL,
)
private val STREAM_ALIASES = mapOf("music" to "media", "ringer" to "ring", "ringtone" to "ring",
    "notifications" to "notification", "alarms" to "alarm", "in_call" to "call", "voice" to "call")

private const val DND_ACCESS =
    "Claude Phone doesn't have Do Not Disturb access. Tell the user to grant it in Claude Phone settings."

internal class SetVolumeTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "set_volume",
        description = "Sets a volume: media (music, videos, default), ring, notification, alarm or " +
            "call. Give level_percent for an exact level (\"volume to 50\") or change for relative " +
            "(\"turn it up\" = up, about 10% per step; mute/unmute). Returns the new level.",
        inputSchema = Schema.obj(
            "stream" to Schema.string("Which volume. Default media.", STREAMS.keys.toList()),
            "level_percent" to Schema.integer("Exact level, 0 to 100.", 0, 100),
            "change" to Schema.string("Relative change instead of a level.", listOf("up", "down", "mute", "unmute")),
            "steps" to Schema.integer("For up/down: how many 10% steps. Default 1 (\"way up\" = 3).", 1, 10),
        ),
    )

    override fun chipFor(input: JSONObject): String {
        val stream = input.str("stream")?.lowercase() ?: "media"
        val level = runCatching { input.int("level_percent") }.getOrNull()
        return when {
            level != null -> "Setting $stream volume to ${level.coerceIn(0, 100)}%"
            input.str("change") == "mute" -> "Muting $stream"
            else -> "Adjusting $stream volume"
        }
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val name = input.choice("stream", STREAMS.keys.toList(), STREAM_ALIASES) ?: "media"
        val stream = STREAMS.getValue(name)
        val level = input.int("level_percent")
        val change = input.choice("change", listOf("up", "down", "mute", "unmute"))
        if (level == null && change == null) throw BadInput("Give level_percent or change.")
        val audio = ctx.context.getSystemService(AudioManager::class.java)
            ?: return fail("Audio service unavailable.", "Volume")
        if (audio.isVolumeFixed) return fail("This phone's volume is fixed and can't be changed.", "Volume fixed")

        val max = audio.getStreamMaxVolume(stream)
        val min = audio.getStreamMinVolume(stream)
        val flags = AudioManager.FLAG_SHOW_UI
        try {
            when {
                change == "mute" -> audio.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, flags)
                change == "unmute" -> {
                    audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, flags)
                    if (audio.getStreamVolume(stream) <= min) audio.setStreamVolume(stream, maxOf(min, max / 3), flags)
                }
                level != null -> {
                    val index = (level.coerceIn(0, 100) / 100.0 * max).roundToInt().coerceIn(min, max)
                    audio.setStreamVolume(stream, index, flags)
                }
                else -> {
                    val steps = (input.int("steps") ?: 1).coerceIn(1, 10)
                    val step = ceil(max * 0.1).toInt().coerceAtLeast(1) * steps
                    val current = audio.getStreamVolume(stream)
                    val index = (if (change == "up") current + step else current - step).coerceIn(min, max)
                    if (audio.isStreamMute(stream) && change == "up") audio.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0)
                    audio.setStreamVolume(stream, index, flags)
                }
            }
        } catch (e: SecurityException) {
            // Silencing the ringer while Do Not Disturb is managed needs notification-policy access.
            return fail(DND_ACCESS, "Volume not changed")
        }

        val now = audio.getStreamVolume(stream)
        val percent = if (max == 0) 0 else (now * 100.0 / max).roundToInt()
        val label = name.replaceFirstChar { it.uppercase() }
        val text = when {
            audio.isStreamMute(stream) || now == 0 -> "$label volume is muted."
            percent >= 100 -> "$label volume is at maximum."
            else -> "$label volume is at $percent%."
        }
        return ok(text, if (now == 0) "$label muted" else "$label $percent%")
    }
}

internal class RingerModeTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "set_ringer_mode",
        description = "Puts the phone on ring, vibrate or silent (\"put my phone on vibrate\"). " +
            "Silent may need Do Not Disturb access; for real Do Not Disturb use do_not_disturb.",
        inputSchema = Schema.obj(
            "mode" to Schema.string("ring, vibrate or silent.", listOf("ring", "vibrate", "silent")),
            required = listOf("mode"),
        ),
    )

    override fun chipFor(input: JSONObject): String = when (input.str("mode")?.lowercase()) {
        "vibrate" -> "Vibrate on"
        "silent" -> "Silencing phone"
        else -> "Ringer on"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val mode = input.choice("mode", listOf("ring", "vibrate", "silent"), mapOf("normal" to "ring", "sound" to "ring", "mute" to "silent"))
            ?: throw BadInput("Missing required \"mode\".")
        val audio = ctx.context.getSystemService(AudioManager::class.java)
            ?: return fail("Audio service unavailable.", "Ringer")
        val target = when (mode) {
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent" -> AudioManager.RINGER_MODE_SILENT
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        try {
            audio.ringerMode = target
        } catch (e: SecurityException) {
            return fail(DND_ACCESS, "Ringer not changed")
        }
        if (audio.ringerMode != target) {
            return fail("The phone didn't switch to $mode; Do Not Disturb may be controlling it.", "Ringer not changed")
        }
        val text = when (mode) {
            "vibrate" -> "Phone is on vibrate."
            "silent" -> "Phone is on silent."
            else -> "Ringer is on."
        }
        return ok(text, text.removeSuffix("."))
    }
}

internal class DoNotDisturbTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "do_not_disturb",
        description = "Turns Do Not Disturb on (priority only: alarms and starred contacts still get " +
            "through), off, or reports whether it is on. Turning it off only ends the Do Not Disturb this " +
            "app started; a schedule like Bedtime may keep it on.",
        inputSchema = Schema.obj(
            "state" to Schema.string("on, off, or status.", listOf("on", "off", "status")),
            required = listOf("state"),
        ),
    )

    override fun chipFor(input: JSONObject): String = when (input.str("state")?.lowercase()) {
        "on" -> "Turning on Do Not Disturb"
        "off" -> "Turning off Do Not Disturb"
        else -> "Checking Do Not Disturb"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val state = input.choice("state", listOf("on", "off", "status"), mapOf("enable" to "on", "disable" to "off"))
            ?: "status"
        val nm = ctx.context.getSystemService(NotificationManager::class.java)
            ?: return fail("Notification service unavailable.", "Do Not Disturb")
        if (state == "status") return ok(describe(nm.currentInterruptionFilter), "Do Not Disturb")
        if (!nm.isNotificationPolicyAccessGranted) return fail(DND_ACCESS, "Needs DND access")

        val target = if (state == "on") NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL
        nm.setInterruptionFilter(target)
        var now = nm.currentInterruptionFilter
        for (attempt in 1..6) {
            if ((state == "on") == (now != NotificationManager.INTERRUPTION_FILTER_ALL)) break
            delay(100)
            now = nm.currentInterruptionFilter
        }
        return when {
            state == "on" && now != NotificationManager.INTERRUPTION_FILTER_ALL ->
                ok("Do Not Disturb is on.", "Do Not Disturb on")
            state == "off" && now == NotificationManager.INTERRUPTION_FILTER_ALL ->
                ok("Do Not Disturb is off.", "Do Not Disturb off")
            state == "off" -> ok(
                "Turned off this app's Do Not Disturb, but another schedule or mode (like Bedtime) still has it on. " +
                    "The user can turn that off in Quick Settings.",
                "Still on (schedule)",
            )
            else -> fail("The phone didn't turn on Do Not Disturb.", "Do Not Disturb")
        }
    }

    private fun describe(filter: Int): String = when (filter) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "Do Not Disturb is off."
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "Do Not Disturb is on (priority only)."
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "Do Not Disturb is on (alarms only)."
        NotificationManager.INTERRUPTION_FILTER_NONE -> "Do Not Disturb is on (total silence)."
        else -> "Do Not Disturb state is unknown."
    }
}

// ---------------------------------------------------------------------------------------------
// Battery
// ---------------------------------------------------------------------------------------------

internal class BatteryTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "battery",
        description = "Reports battery level, whether it's charging (and how: wired, wireless), time " +
            "to full when known, and whether Battery Saver is on.",
        inputSchema = Schema.obj(),
    )

    override fun chipFor(input: JSONObject) = "Checking battery"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val bm = context.getSystemService(BatteryManager::class.java)
            ?: return fail("Battery service unavailable.", "Battery")
        val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED)
        var percent = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (percent !in 0..100 && sticky != null) {
            val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level >= 0 && scale > 0) percent = level * 100 / scale
        }
        val plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = bm.isCharging || status == BatteryManager.BATTERY_STATUS_CHARGING
        val full = status == BatteryManager.BATTERY_STATUS_FULL || (plugged != 0 && percent >= 100)
        val saver = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

        val how = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wirelessly"
            BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_PLUGGED_USB, BatteryManager.BATTERY_PLUGGED_DOCK -> "on the cable"
            else -> null
        }
        val text = buildString {
            append(if (percent in 0..100) "Battery is at $percent%" else "Battery level is unknown")
            when {
                full -> append(", fully charged")
                charging -> {
                    append(", charging")
                    how?.let { append(" $it") }
                    val remaining = bm.computeChargeTimeRemaining()
                    if (remaining > 0) append(", full in about ${TimeFmt.duration(((remaining / 1000) + 59) / 60 * 60)}")
                }
                plugged != 0 -> append(", plugged in but not charging right now (it may be pausing to protect the battery)")
                else -> append(", not charging")
            }
            append('.')
            if (saver) append(" Battery Saver is on.")
        }
        return ok(text, if (percent in 0..100) "Battery $percent%" else "Battery")
    }
}

// ---------------------------------------------------------------------------------------------
// Media
// ---------------------------------------------------------------------------------------------

private val MEDIA_ACTIONS = listOf("play", "pause", "toggle", "next", "previous", "stop")
private val ACTION_ALIASES = mapOf("resume" to "play", "skip" to "next", "back" to "previous", "prev" to "previous",
    "play_pause" to "toggle")

internal class MediaControlTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "media_control",
        description = "Controls whatever app is playing (or last played) music, podcasts or video: " +
            "play, pause, toggle, next track, previous track, stop. It can't search or start a " +
            "specific song; for that use play_music.",
        inputSchema = Schema.obj(
            "action" to Schema.string("What to do.", MEDIA_ACTIONS),
            required = listOf("action"),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        chip(runCatching { input.choice("action", MEDIA_ACTIONS, ACTION_ALIASES) }.getOrNull())

    private fun chip(action: String?): String = when (action) {
        "play" -> "Playing"
        "pause" -> "Paused"
        "next" -> "Next track"
        "previous" -> "Previous track"
        "stop" -> "Stopped"
        else -> "Play/pause"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val action = input.choice("action", MEDIA_ACTIONS, ACTION_ALIASES) ?: throw BadInput("Missing required \"action\".")
        val audio = ctx.context.getSystemService(AudioManager::class.java)
            ?: return fail("Audio service unavailable.", "Media")
        val code = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        // While the card is up music is only in a transient pause (our audio focus), and players
        // resume when the card gives focus back: remember a pause so it sticks.
        when (action) {
            "pause", "stop" -> lol.fucking.phone.core.MediaHold.keepPaused(
                lol.fucking.phone.core.MediaHold.sessions(ctx.context).take(2).map { it.packageName }
            )
            "play", "toggle" -> lol.fucking.phone.core.MediaHold.clear()
        }
        val t = SystemClock.uptimeMillis()
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
        audio.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
        val text = when (action) {
            "play" -> "Resumed playback."
            "pause" -> "Paused."
            "next" -> "Skipped to the next track."
            "previous" -> "Went back a track."
            "stop" -> "Stopped playback."
            else -> "Toggled play and pause."
        }
        val spoken = when (action) {
            "pause", "stop" -> "Paused."
            "play" -> "Resuming."
            "next" -> "Skipping."
            "previous" -> "Going back."
            else -> "Okay."
        }
        return done(text, spoken, chip(action))
    }
}

// ---------------------------------------------------------------------------------------------
// Apps, navigation, settings
// ---------------------------------------------------------------------------------------------

internal class OpenAppTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "open_app",
        description = "Opens an installed app by its name (\"open Spotify\", \"launch the camera\"). " +
            "Matching is forgiving. If several apps match, this returns an error listing them: ask " +
            "which. Asks the user to unlock first when the phone is locked. The assistant screen " +
            "closes so the app is visible, so keep the spoken reply to a few words.",
        inputSchema = Schema.obj(
            "name" to Schema.string("App name as the user said it."),
            required = listOf("name"),
        ),
    )

    override fun chipFor(input: JSONObject) = "Opening ${input.str("name") ?: "app"}…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val name = input.requireStr("name")
        val pm = ctx.context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        data class AppHit(val label: String, val pkg: String, val activity: String, val score: Int)
        val hits = pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0L)).mapNotNull { ri ->
            val info = ri.activityInfo ?: return@mapNotNull null
            val label = ri.loadLabel(pm).toString().trim()
            val score = maxOf(Fuzzy.appScore(name, label), Fuzzy.score(name, info.packageName.substringAfterLast('.')) - 20)
            if (score < Fuzzy.MIN_SCORE) null else AppHit(label, info.packageName, info.name, score)
        }.sortedByDescending { it.score }.distinctBy { Fuzzy.normalize(it.label) }
        if (hits.isEmpty()) return fail("No installed app matches \"$name\". Ask the user for the app's name.", "No app $name")
        val top = hits[0]
        val rivals = hits.drop(1).filter { top.score - it.score < Fuzzy.MARGIN }
        if (rivals.isNotEmpty() && !(top.score == 100 && rivals.none { it.score == 100 })) {
            val labels = (listOf(top) + rivals).take(5).joinToString { it.label }
            return fail("Several apps match \"$name\": $labels. Ask the user which one.", "Which app?")
        }
        if (!ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to open ${top.label}")
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(top.pkg, top.activity)
            .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (!ctx.context.launch(intent)) return fail("${top.label} couldn't be opened.", "Couldn't open ${top.label}")
        return ok("Opened ${top.label}.", "Opened ${top.label}")
    }
}

/**
 * Hands the conversation to the Claude app's own voice mode (#5): for long talks on the user's
 * Claude plan, with its memory and connectors. Speaks one line, then the shell opens Claude and its
 * "Start voice" shortcut once the line is done, so Claude's mic doesn't hear us.
 */
internal class OpenClaudeVoiceTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "open_claude_voice",
        description = "Opens a Claude app's own voice mode, for when the user wants to keep talking " +
            "there (\"open Claude voice\", \"talk to Claude in the app\", \"let's continue this in Claude\"). " +
            "app \"duet\" opens Claude Duet's voice chat instead, when they name Duet (\"open Duet\", " +
            "\"voice mode in Claude Duet\"). This assistant closes. Pass a short summary when there's a " +
            "conversation to carry over: it's copied so the user can paste it.",
        inputSchema = Schema.obj(
            "app" to Schema.string("Which app: the Claude app (default) or Claude Duet.", listOf("claude", "duet")),
            "summary" to Schema.string("Optional: one or two sentences on what you were talking about."),
        ),
    )

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        if (!ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to open Claude")
        val summary = input.str("summary")?.takeIf { it.isNotBlank() }
        if (summary != null) {
            runCatching {
                val cm = ctx.context.getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("Conversation", summary))
            }
        }
        val duet = input.choice("app", listOf("claude", "duet"), mapOf("claude duet" to "duet", "aibo" to "duet")) == "duet"
        val name = if (duet) "Duet" else "Claude"
        val line = if (summary != null) "Opening $name. What we talked about is copied if you want to paste it." else "Opening $name."
        // After the spoken line, so Claude's mic doesn't hear it (roughly 60 ms a character).
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            delay(400L + line.length * 60L)
            val r = if (duet) lol.fucking.phone.shell.ShellBridge.openDuetVoice()
            else lol.fucking.phone.shell.ShellBridge.openClaudeVoice()
            lol.fucking.phone.core.ConvLog.event("claude_voice", "app", name, "result", r.toString())
        }
        return ok("Opening $name's voice mode now.", "Opening $name").copy(spoken = line)
    }

}

private const val MAPS = "com.google.android.apps.maps"
private val TRAVEL_MODES = listOf("driving", "walking", "bicycling", "two_wheeler", "transit")

internal class NavigateTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "navigate",
        description = "Starts turn-by-turn directions in Google Maps to a place, address or saved " +
            "label (\"home\", \"work\", \"the nearest gas station\", \"Costco\"). Default by car. " +
            "Transit opens the route options instead of starting guidance. Works on the lock screen.",
        inputSchema = Schema.obj(
            "destination" to Schema.string("Where to go, as the user said it."),
            "mode" to Schema.string("Travel mode. Default driving.", TRAVEL_MODES),
            "avoid" to Schema.stringArray("Optional things to avoid (car only).", listOf("tolls", "highways", "ferries")),
            required = listOf("destination"),
        ),
    )

    override fun chipFor(input: JSONObject) = "Directions to ${input.str("destination") ?: "destination"}"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val destination = input.requireStr("destination")
        val mode = input.choice("mode", TRAVEL_MODES,
            mapOf("drive" to "driving", "car" to "driving", "walk" to "walking", "bike" to "bicycling",
                "cycling" to "bicycling", "motorcycle" to "two_wheeler", "bus" to "transit", "train" to "transit"))
            ?: "driving"
        val q = Uri.encode(destination)
        val context = ctx.context
        val intent = if (mode == "transit") {
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$q&travelmode=transit"))
        } else {
            val m = when (mode) { "walking" -> "w"; "bicycling" -> "b"; "two_wheeler" -> "l"; else -> "d" }
            val avoid = input.strList("avoid").mapNotNull {
                when (it.lowercase()) { "tolls" -> "t"; "highways" -> "h"; "ferries" -> "f"; else -> null }
            }.distinct().joinToString("")
            val extra = if (avoid.isNotEmpty() && m == "d") "&avoid=$avoid" else ""
            Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$q&mode=$m$extra"))
        }
        val spokenMode = when (mode) {
            "walking" -> "Walking directions"
            "bicycling" -> "Cycling directions"
            "two_wheeler" -> "Two-wheeler directions"
            "transit" -> "Transit routes"
            else -> "Directions"
        }
        if (context.canHandle(intent, MAPS) && context.launch(Intent(intent).setPackage(MAPS))) {
            return ok("$spokenMode to $destination in Google Maps.", "Navigating to $destination")
        }
        if (context.launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$q")))) {
            return ok("Google Maps isn't available, so I opened $destination in the maps app.", "Opened map")
        }
        return fail("No maps app is installed.", "No maps app")
    }
}

private val SETTINGS_PAGES = linkedMapOf(
    "internet" to Settings.Panel.ACTION_INTERNET_CONNECTIVITY,
    "wifi" to Settings.Panel.ACTION_WIFI,
    "nfc" to Settings.Panel.ACTION_NFC,
    "volume" to Settings.Panel.ACTION_VOLUME,
    "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS,
    "display" to Settings.ACTION_DISPLAY_SETTINGS,
    "sound" to Settings.ACTION_SOUND_SETTINGS,
    "battery" to Intent.ACTION_POWER_USAGE_SUMMARY,
    "battery_saver" to Settings.ACTION_BATTERY_SAVER_SETTINGS,
    "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
    "airplane_mode" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
    "data_usage" to Settings.ACTION_DATA_USAGE_SETTINGS,
    "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
    "apps" to Settings.ACTION_APPLICATION_SETTINGS,
    "settings" to Settings.ACTION_SETTINGS,
)
private val SETTINGS_ALIASES = mapOf("wi_fi" to "wifi", "mobile_data" to "internet", "data" to "internet",
    "airplane" to "airplane_mode", "flight_mode" to "airplane_mode", "gps" to "location", "main" to "settings",
    "brightness" to "display", "power_saver" to "battery_saver", "applications" to "apps")

internal class OpenSettingsTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "open_settings_panel",
        description = "Opens a settings panel or page. For \"turn on Wi-Fi\" and similar use the " +
            "wifi, bluetooth, airplane_mode, brightness, auto_rotate or location_services tools; open " +
            "a panel only when those can't (Shizuku not running) or for settings no tool switches, " +
            "like mobile data or NFC, and tell the user to flip the switch. internet/wifi/nfc/volume " +
            "are small panels over the current screen; the rest are full settings pages. Asks to " +
            "unlock if locked.",
        inputSchema = Schema.obj(
            "panel" to Schema.string("Which panel or page.", SETTINGS_PAGES.keys.toList()),
            required = listOf("panel"),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        "Opening ${input.str("panel")?.replace('_', ' ') ?: "settings"}"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val panel = input.choice("panel", SETTINGS_PAGES.keys.toList(), SETTINGS_ALIASES)
            ?: throw BadInput("Missing required \"panel\".")
        if (!ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to open settings")
        val spoken = panel.replace('_', ' ').replace("wifi", "Wi-Fi")
        if (!ctx.context.launch(Intent(SETTINGS_PAGES.getValue(panel)))) {
            if (!ctx.context.launch(Intent(Settings.ACTION_SETTINGS))) return fail("Settings couldn't be opened.", "Settings")
            return ok("That page isn't available here, so I opened Settings.", "Opened Settings")
        }
        return ok("Opened $spoken settings.", "Opened $spoken")
    }
}
