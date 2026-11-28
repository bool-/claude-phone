package lol.fucking.phone.tools

import android.Manifest
import android.content.Context
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.reminders.Reminder
import lol.fucking.phone.reminders.Reminders
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

// Reminders live only on this phone (no Google Tasks): a notification at the time, via AlarmManager.

private const val MAX_AHEAD_MS = 366L * 24 * 3600 * 1000

private fun reminderLine(context: Context, r: Reminder) = "#${r.id} at ${TimeFmt.at(context, r.at)}: ${r.text}"

/** Epoch ms for an ISO local date-time ("2026-11-21T18:00") or one with an offset. */
private fun parseWhen(s: String): Long {
    val t = s.trim().replace(' ', 'T')
    return try {
        LocalDateTime.parse(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (e: DateTimeParseException) {
        try {
            OffsetDateTime.parse(t).toInstant().toEpochMilli()
        } catch (e2: DateTimeParseException) {
            throw BadInput("\"at\" must be a local date and time like 2026-11-21T18:00, got \"$s\".")
        }
    }
}

internal class SetReminderTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "set_reminder",
        description = "Sets a reminder that pops up as a notification at a time (\"remind me at 6 to " +
            "take the trash out\", \"remind me in 20 minutes to call Mom\", \"remind me tomorrow " +
            "morning about the dentist\"). Give at as a local date and time worked out from the " +
            "phone context line (a bare \"at 6\" means the next 6 o'clock that sensibly fits; " +
            "\"morning\" means 9 AM), or in_minutes for \"in 20 minutes\". For a plain countdown with " +
            "no \"remind me\" use set_timer; for a wake-up use set_alarm. Reminders stay on this phone.",
        inputSchema = Schema.obj(
            "text" to Schema.string("What to remind them about, short (\"take the trash out\")."),
            "at" to Schema.string("Local date and time, ISO format like 2026-11-21T18:00."),
            "in_minutes" to Schema.integer("Instead of at: minutes from now.", 1, 525600),
            required = listOf("text"),
        ),
    )

    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.POST_NOTIFICATIONS)

    override fun chipFor(input: JSONObject): String {
        val minutes = runCatching { input.int("in_minutes") }.getOrNull()
        val at = input.str("at")?.let { runCatching { parseWhen(it) }.getOrNull() }
        return when {
            minutes != null -> "Reminder in ${TimeFmt.shortDuration(minutes * 60L)}"
            at != null -> "Reminder at ${TimeFmt.at(app, at)}"
            else -> "Setting a reminder"
        }
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val text = input.requireStr("text")
        if (text.length > 500) throw BadInput("\"text\" is too long.")
        val now = System.currentTimeMillis()
        val minutes = input.int("in_minutes")
        val at = when {
            minutes != null -> {
                if (minutes !in 1..525600) throw BadInput("\"in_minutes\" must be 1 to 525600.")
                now + minutes * 60_000L
            }
            input.str("at") != null -> parseWhen(input.requireStr("at"))
            else -> throw BadInput("Give at or in_minutes.")
        }
        if (at <= now) {
            return fail("That time (${TimeFmt.at(context, at)}) has already passed. Work out the next time it " +
                "happens (often tomorrow) and call again, or ask the user.", "Time already passed")
        }
        if (at - now > MAX_AHEAD_MS) throw BadInput("Reminders can be at most a year ahead.")
        val r = Reminders.add(context, text, at)
        val whenText = if (minutes != null && minutes < 120) {
            "in ${TimeFmt.duration(minutes * 60L)}"
        } else {
            "at ${TimeFmt.at(context, r.at)}"
        }
        val exactNote = if (Reminders.canScheduleExact(context)) "" else
            " It may arrive a few minutes late until the user allows Alarms and reminders for Claude Phone in its settings."
        return ok("I'll remind you $whenText: ${r.text}.$exactNote", "Reminder ${whenText.removePrefix("at ")}")
    }
}

internal class ListRemindersTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "list_reminders",
        description = "Lists the reminders still to come, soonest first, each with its #id for " +
            "cancel_reminder. Only reminders set through Claude on this phone.",
        inputSchema = Schema.obj(
            "limit" to Schema.integer("How many, default 10.", 1, 30),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun chipFor(input: JSONObject) = "Checking your reminders…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val limit = (input.int("limit") ?: 10).coerceIn(1, 30)
        val upcoming = Reminders.all(ctx.context).filter { it.at > System.currentTimeMillis() - 60_000 }
        if (upcoming.isEmpty()) return ok("No reminders coming up.", "No reminders")
        val shown = upcoming.take(limit)
        val header = "${upcoming.size} reminder${if (upcoming.size == 1) "" else "s"} coming up" +
            (if (upcoming.size > shown.size) ", soonest ${shown.size}:" else ":")
        return ok((listOf(header) + shown.map { reminderLine(ctx.context, it) }).joinToString("\n"), "${upcoming.size} reminders")
    }
}

internal class CancelReminderTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.PERSONAL

    override val spec = ToolSpec(
        name = "cancel_reminder",
        description = "Cancels a reminder by #id (from list_reminders) or by words in it (\"cancel the " +
            "trash reminder\"), or all of them with all set. If words match several this returns them: " +
            "ask which. Confirm out loud before cancelling all.",
        inputSchema = Schema.obj(
            "id" to Schema.integer("The reminder's #id."),
            "query" to Schema.string("Words in the reminder."),
            "all" to Schema.boolean("True to cancel every upcoming reminder."),
        ),
    )

    override fun chipFor(input: JSONObject) =
        if (input.bool("all") == true) "Cancelling all reminders" else "Cancelling reminder"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val all = Reminders.all(context)
        if (all.isEmpty()) return ok("There are no reminders to cancel.", "No reminders")
        val id = input.int("id")
        val query = input.str("query")
        val targets = when {
            id != null -> all.filter { it.id == id }.ifEmpty { return fail("There's no reminder #$id.", "No such reminder") }
            input.bool("all") == true -> all
            query != null -> {
                val scored = all.map { it to Fuzzy.score(query, it.text).coerceAtLeast(wordsScore(query, it.text)) }
                    .filter { it.second >= Fuzzy.MIN_SCORE }.sortedByDescending { it.second }
                when {
                    scored.isEmpty() -> return ok("No reminder mentions \"$query\".", "No matching reminder")
                    scored.size > 1 && scored[0].second - scored[1].second < Fuzzy.MARGIN -> return fail(
                        "Several reminders match \"$query\":\n" + scored.take(5).joinToString("\n") { reminderLine(context, it.first) } +
                            "\nAsk the user which one, then call again with its id.",
                        "Which reminder?",
                    )
                    else -> listOf(scored[0].first)
                }
            }
            else -> throw BadInput("Give id, query, or all.")
        }
        val gone = Reminders.cancel(context, targets.map { it.id }.toSet())
        return when (gone.size) {
            0 -> fail("Nothing was cancelled.", "Not cancelled")
            1 -> ok("Cancelled the reminder to ${gone[0].text}.", "Reminder cancelled")
            else -> ok("Cancelled ${gone.size} reminders.", "${gone.size} cancelled")
        }
    }

    /** 0..80 by how many of the query's words appear in [text]. */
    private fun wordsScore(query: String, text: String): Int {
        val words = Fuzzy.normalize(query).split(' ').filter { it.length >= 3 }
        if (words.isEmpty()) return 0
        val tokens = Fuzzy.normalize(text).split(' ')
        val hits = words.count { w -> tokens.any { it.startsWith(w) || (w.length >= 5 && it.startsWith(w.dropLast(1))) } }
        return hits * 80 / words.size
    }
}
