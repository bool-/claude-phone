package lol.fucking.phone.tools

import android.content.ActivityNotFoundException
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.PhoneTool
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.settings.Prefs
import org.json.JSONObject

/**
 * Every phone tool Claude can call. The brain's internal tools (listen_for_reply, ask_smarter_model)
 * do NOT live here.
 */
class ToolRegistry(context: Context) {
    private val app: Context = context.applicationContext
    private val prefs = Prefs(app)

    val all: List<PhoneTool> = listOf(
        // People
        CallTool(app),
        SendTextTool(app),
        ReadTextsTool(app),
        FindContactTool(app),
        RecentCallsTool(app),
        // Notifications
        ReadNotificationsTool(app),
        ReplyToNotificationTool(app),
        // Clock
        SetAlarmTool(app),
        SetTimerTool(app),
        CancelTimerTool(app),
        TimerStatusTool(app),
        AdjustTimerTool(app),
        LookAtScreenTool(app),
        FindPhotosTool(app),
        LookAtPhotoTool(app),
        LookAtTextPhotoTool(app),
        SendPhotoTool(app),
        CancelAlarmTool(app),
        NextAlarmTool(app),
        // Calendar
        GetEventsTool(app),
        AddEventTool(app),
        // Notes and reminders (stored on the phone)
        TakeNoteTool(app),
        ListNotesTool(app),
        SearchNotesTool(app),
        DeleteNoteTool(app),
        SetReminderTool(app),
        ListRemindersTool(app),
        CancelReminderTool(app),
        // Music
        PlayMusicTool(app),
        NowPlayingTool(app),
        // Location and web
        WeatherTool(app),
        WhereAmITool(app),
        OpenUrlTool(app),
        SearchWebTool(app),
        OpenCameraTool(app),
        // Device
        FlashlightTool(app),
        SetVolumeTool(app),
        RingerModeTool(app),
        DoNotDisturbTool(app),
        BatteryTool(app),
        MediaControlTool(app),
        OpenAppTool(app),
        NavigateTool(app),
        OpenSettingsTool(app),
        OpenClaudeVoiceTool(app),
        LookThroughCameraTool(app),
        SharePhotoTool(app),
        // Settings toggles (Shizuku)
        WifiTool(app),
        BluetoothTool(app),
        AirplaneModeTool(app),
        BrightnessTool(app),
        AutoRotateTool(app),
        LocationServicesTool(app),
    ).let { builtIn ->
        // MCP servers' tools (cached list, no network here). When the bridge MCP is on, its text tools
        // replace the built-in ones so there's one way to read texts.
        val kept = if (McpTools.bridgeEnabled(app) && (McpTools.cachedCount(app, McpTools.BRIDGE_ID) ?: 0) > 0) builtIn.filter { it.spec.name !in McpTools.REPLACED_BY_BRIDGE } else builtIn
        kept + McpTools.phoneTools(app, kept.map { it.spec.name }.toSet())
    }

    fun find(name: String): PhoneTool? = all.firstOrNull { it.spec.name == name }

    /** Runs a tool, enforcing the lock screen settings (lockAccess), and never throws (errors become isError results). */
    suspend fun execute(name: String, input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val tool = find(name)
            ?: return@withContext ToolResult(
                "Unknown tool \"$name\". Available: ${all.joinToString { it.spec.name }}.",
                isError = true,
            )
        val chip = try {
            tool.chipFor(input)
        } catch (e: Exception) {
            tool.spec.name.replace('_', ' ')
        }
        try {
            // Permissions first: no point asking for an unlock that can't help.
            val needed = (tool as? BaseTool)?.permissionsFor(input).orEmpty().distinct()
            val missing = needed.filterNot { ctx.context.hasPermission(it) }
            if (missing.isNotEmpty()) {
                return@withContext ToolResult(missingPermissionText(missing), isError = true, chip = "Permission needed")
            }
            // Lock screen settings, like Google's: allowed categories just work; otherwise ask to unlock.
            val allowedLocked = when (tool.lockAccess) {
                LockAccess.OPEN -> true
                LockAccess.MESSAGING -> prefs.callsTextsWhenLocked
                LockAccess.PERSONAL -> prefs.personalResultsWhenLocked
                LockAccess.UNLOCK -> false
            }
            if (!allowedLocked && ctx.isLocked() && !ensureUnlocked(ctx)) {
                val why = when (tool.lockAccess) {
                    LockAccess.MESSAGING -> "Calls and texts need the phone unlocked (the user turned off calls and texts on the lock screen)."
                    LockAccess.PERSONAL -> "This reads personal content, which needs the phone unlocked (personal results on the lock screen are off in Claude Phone settings)."
                    else -> "This needs the phone unlocked."
                }
                return@withContext ToolResult(
                    "$why The user didn't unlock. Tell them in one short sentence to unlock and ask again.",
                    isError = true,
                    chip = "Unlock to continue",
                )
            }
            val started = android.os.SystemClock.elapsedRealtime()
            val result = withTimeoutOrNull(RUN_TIMEOUT_MS) { tool.run(input, ctx) }
                ?.also { android.util.Log.i("Tools", "$name ${if (it.isError) "error" else "ok"} ${android.os.SystemClock.elapsedRealtime() - started}ms") }
                ?: return@withContext ToolResult(
                    "That took too long and was stopped. Tell the user it didn't work.",
                    isError = true,
                    chip = chip,
                )
            if (result.chip == null) result.copy(chip = chip) else result
        } catch (e: CancellationException) {
            throw e // the turn was cancelled (user tapped or dismissed): not a tool error
        } catch (e: BadInput) {
            ToolResult("Invalid input for $name: ${e.message} Fix it and call again.", isError = true, chip = chip)
        } catch (e: SecurityException) {
            debugLog("$name security: ${e.message}")
            ToolResult(
                "Android blocked $name (${e.message?.take(160) ?: "permission denied"}). Tell the user to " +
                    "check Claude Phone's permissions in its settings.",
                isError = true,
                chip = chip,
            )
        } catch (e: ActivityNotFoundException) {
            ToolResult("No app on this phone can handle $name.", isError = true, chip = chip)
        } catch (e: Throwable) {
            debugLog("$name failed: $e")
            ToolResult(
                "$name failed (${e.javaClass.simpleName}${e.message?.let { ": ${it.take(160)}" }.orEmpty()}). " +
                    "Tell the user it didn't work.",
                isError = true,
                chip = chip,
            )
        }
    }

    private companion object {
        /** Covers the slowest tool (send_text waits up to 20 s for the radio) with headroom. */
        const val RUN_TIMEOUT_MS = 30_000L
    }
}
