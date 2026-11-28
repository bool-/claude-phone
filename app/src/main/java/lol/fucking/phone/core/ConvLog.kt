package lol.fucking.phone.core

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/**
 * Private debug log of every conversation: one JSON object per line in app storage
 * (files/convlog/YYYY-MM-DD.jsonl), timestamped to the millisecond, with what was heard, every model
 * round (model, stop reason, time, exact text, tool calls with inputs), every tool result and every
 * failure. Never sent anywhere and never in logcat; pulled over adb by tools/pull-convlog.ps1.
 * Files older than [KEEP_DAYS] days are deleted.
 *
 * Writes go to one background thread, so logging never delays a turn. Costs nothing while idle.
 */
object ConvLog {
    private const val KEEP_DAYS = 30L
    private const val MAX_TEXT = 8_000

    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "convlog").apply { isDaemon = true } }
    @Volatile private var dir: File? = null
    @Volatile private var session: String = "-"
    @Volatile private var sessionStart = 0L
    @Volatile private var pruned = false

    fun init(context: Context) {
        if (dir == null) dir = File(context.applicationContext.filesDir, "convlog").apply { mkdirs() }
    }

    /** Starts a new session id (one per card); every later event carries it. */
    fun startSession(context: Context, entry: String) {
        init(context)
        sessionStart = System.currentTimeMillis()
        session = OffsetDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
        event("session_start", "entry", entry)
    }

    /**
     * Logs one event. [kv] alternates key, value: values may be strings, numbers, booleans,
     * JSONObject/JSONArray or null (skipped).
     */
    fun event(type: String, vararg kv: Any?) {
        val fields = kv.toList().chunked(2).map { (k, v) -> k.toString() to v }
        val d = dir ?: return
        val now = System.currentTimeMillis()
        val line = JSONObject().apply {
            put("ts", OffsetDateTime.now().toString())
            put("session", session)
            put("t_ms", if (sessionStart > 0) now - sessionStart else 0)
            put("event", type)
            for ((k, v) in fields) {
                when (v) {
                    null -> Unit
                    is String -> put(k, if (v.length > MAX_TEXT) v.take(MAX_TEXT) + "…[${v.length} chars]" else v)
                    else -> put(k, v)
                }
            }
        }.toString()
        writer.execute {
            runCatching {
                File(d, "${LocalDate.now()}.jsonl").appendText(line + "\n")
                if (!pruned) {
                    pruned = true
                    val cutoff = LocalDate.now().minusDays(KEEP_DAYS).toString()
                    d.listFiles()?.filter { it.name.endsWith(".jsonl") && it.name < cutoff }?.forEach { it.delete() }
                }
            }
        }
    }
}
