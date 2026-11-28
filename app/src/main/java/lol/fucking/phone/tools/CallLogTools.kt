package lol.fucking.phone.tools

import android.Manifest
import android.content.Context
import android.provider.CallLog.Calls
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject

internal class RecentCallsTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "recent_calls",
        description = "Reads the phone's recent call history, newest first: who, incoming, outgoing or " +
            "missed, when, and the number. Use for \"who called me?\", \"did I miss any calls?\", " +
            "\"when did I last talk to Mike?\". For \"call them back\", call the number from the result " +
            "with the call tool. Say names, not numbers, unless there's no name.",
        inputSchema = Schema.obj(
            "limit" to Schema.integer("How many calls, default 5.", 1, 15),
            "missed_only" to Schema.boolean("True for only missed calls."),
            "from" to Schema.string("Only calls with this contact name or number."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.READ_CALL_LOG)

    override fun chipFor(input: JSONObject): String = when {
        input.bool("missed_only") == true -> "Checking missed calls…"
        input.str("from") != null -> "Checking calls with ${input.str("from")}…"
        else -> "Checking recent calls…"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val limit = (input.int("limit") ?: 5).coerceIn(1, 15)
        val missedOnly = input.bool("missed_only") == true
        val from = input.str("from")
        val canName = context.hasPermission(Manifest.permission.READ_CONTACTS)

        data class Call(val number: String, val name: String?, val type: Int, val date: Long, val duration: Long, val isNew: Boolean)
        val calls = ArrayList<Call>()
        context.contentResolver.query(
            Calls.CONTENT_URI,
            arrayOf(Calls.NUMBER, Calls.CACHED_NAME, Calls.TYPE, Calls.DATE, Calls.DURATION, Calls.NEW),
            if (missedOnly) "${Calls.TYPE} = ${Calls.MISSED_TYPE}" else null,
            null,
            "${Calls.DATE} DESC",
        )?.use { c ->
            var scanned = 0
            while (c.moveToNext() && scanned < 500 && calls.size < limit) {
                scanned++
                val number = c.getString(0).orEmpty()
                val cached = c.getString(1)?.trim()?.ifEmpty { null }
                val name = cached ?: if (canName && looksLikeNumber(number)) {
                    runCatching { ContactBook.nameForNumber(context, number) }.getOrNull()
                } else null
                if (from != null) {
                    val matches = if (looksLikeNumber(from)) sameNumber(from, number)
                    else name != null && Fuzzy.nameScore(from, name) >= 70
                    if (!matches) continue
                }
                calls += Call(number, name, c.getInt(2), c.getLong(3), c.getLong(4), c.getInt(5) != 0)
            }
        }

        val scope = from?.let { " with $it" }.orEmpty()
        if (calls.isEmpty()) {
            return ok(if (missedOnly) "No missed calls$scope." else "No calls$scope in the call history.", "No calls")
        }
        val lines = calls.mapIndexed { i, call ->
            val who = when {
                call.number.isBlank() || !looksLikeNumber(call.number) -> call.name ?: "a private number"
                call.name != null -> "${call.name} (${prettyNumber(call.number)})"
                else -> prettyNumber(call.number)
            }
            val kind = when (call.type) {
                Calls.INCOMING_TYPE -> "Incoming call from $who"
                Calls.OUTGOING_TYPE -> "Outgoing call to $who"
                Calls.MISSED_TYPE -> "Missed call from $who${if (call.isNew) " (new)" else ""}"
                Calls.VOICEMAIL_TYPE -> "Voicemail from $who"
                Calls.REJECTED_TYPE -> "Declined call from $who"
                Calls.BLOCKED_TYPE -> "Blocked call from $who"
                Calls.ANSWERED_EXTERNALLY_TYPE -> "Call from $who answered on another device"
                else -> "Call with $who"
            }
            val length = if (call.duration > 0 && call.type in setOf(Calls.INCOMING_TYPE, Calls.OUTGOING_TYPE)) {
                ", ${TimeFmt.duration(if (call.duration >= 60) (call.duration + 30) / 60 * 60 else call.duration)}"
            } else ""
            "${i + 1}. $kind, ${TimeFmt.ago(context, call.date)}$length"
        }
        val header = if (missedOnly) "Latest missed calls$scope, newest first:" else "Latest calls$scope, newest first:"
        return ok((listOf(header) + lines).joinToString("\n"), "Read ${calls.size} call${if (calls.size == 1) "" else "s"}")
    }
}
