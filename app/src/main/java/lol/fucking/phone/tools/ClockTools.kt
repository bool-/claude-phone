package lol.fucking.phone.tools

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.coroutines.delay
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Calendar
import java.util.Locale

private const val DESK_CLOCK = "com.google.android.deskclock"

private val WEEKDAYS = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
private val WEEKDAY_ALIASES = mapOf(
    "mon" to "monday", "tue" to "tuesday", "tues" to "tuesday", "wed" to "wednesday", "thu" to "thursday",
    "thur" to "thursday", "thurs" to "thursday", "fri" to "friday", "sat" to "saturday", "sun" to "sunday",
)

/** Sends an AlarmClock intent to Google Clock when installed (avoids a chooser), else any clock app. */
private fun startClock(context: Context, intent: Intent): Boolean {
    if (context.canHandle(intent, DESK_CLOCK)) intent.setPackage(DESK_CLOCK)
    return context.launch(intent)
}

private const val NO_CLOCK = "No clock app on this phone handles that. Tell the user to install or enable Google Clock."

private fun nextAlarmTime(context: Context): Long? =
    context.getSystemService(AlarmManager::class.java)?.nextAlarmClock?.triggerTime

private fun describeAlarm(context: Context, triggerMs: Long): String {
    val zone = ZoneId.systemDefault()
    val t = Instant.ofEpochMilli(triggerMs).atZone(zone)
    val inSeconds = (triggerMs - System.currentTimeMillis()) / 1000
    val day = TimeFmt.day(t.toLocalDate(), LocalDate.now(zone))
    return "${TimeFmt.clock(context, t)} $day, in ${TimeFmt.duration(roundToMinute(inSeconds))}"
}

private fun roundToMinute(seconds: Long): Long = if (seconds < 60) seconds.coerceAtLeast(0) else ((seconds + 30) / 60) * 60

internal class SetAlarmTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "set_alarm",
        description = "Sets an alarm in the Clock app without opening it. Give the time on a 24-hour " +
            "clock (7 PM is hour 19). If the user didn't say AM or PM, pick the next sensible one " +
            "(\"wake me at 6:30\" is morning). Add days only for a repeating alarm (\"every weekday\"). " +
            "It always rings at the next time that clock time comes around, so after midnight \"tomorrow " +
            "morning\" and \"in the morning\" are this coming morning: that's right, don't question it or " +
            "re-set it. Android can't set a one-time alarm on a specific date further out. " +
            "Returns when it will ring; confirm that in a few words. Works on the lock screen.",
        inputSchema = Schema.obj(
            "hour" to Schema.integer("Hour, 0-23.", 0, 23),
            "minute" to Schema.integer("Minute, 0-59. Default 0.", 0, 59),
            "days" to Schema.stringArray("Repeat on these days; omit for a one-time alarm.", WEEKDAYS),
            "label" to Schema.string("Optional label shown when it rings, e.g. \"Gym\"."),
            required = listOf("hour"),
        ),
    )

    override fun chipFor(input: JSONObject): String {
        val hour = runCatching { input.int("hour") }.getOrNull() ?: return "Setting an alarm"
        val minute = runCatching { input.int("minute") }.getOrNull() ?: 0
        return "Setting an alarm for ${TimeFmt.clock(app, hour.coerceIn(0, 23), minute.coerceIn(0, 59))}"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val hour = input.requireInt("hour")
        val minute = input.int("minute") ?: 0
        if (hour !in 0..23 || minute !in 0..59) throw BadInput("Time must be hour 0-23 and minute 0-59.")
        val days = input.strList("days").map { d ->
            val key = d.lowercase().trim()
            val name = WEEKDAY_ALIASES[key] ?: key
            if (name !in WEEKDAYS) throw BadInput("Unknown day \"$d\"; use ${WEEKDAYS.joinToString()}.")
            DayOfWeek.valueOf(name.uppercase())
        }.distinct().sorted()
        val label = input.str("label")

        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (label != null) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        if (days.isNotEmpty()) intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map(::calendarDay)))
        if (!startClock(ctx.context, intent)) return fail(NO_CLOCK, "No clock app")

        val clock = TimeFmt.clock(ctx.context, hour, minute)
        val next = nextOccurrence(hour, minute, days)
        val inSeconds = (next.toInstant().toEpochMilli() - System.currentTimeMillis()) / 1000
        val whenText = "${TimeFmt.day(next.toLocalDate(), LocalDate.now(next.zone))}, in ${TimeFmt.duration(roundToMinute(inSeconds))}"
        val labelText = label?.let { " labeled \"$it\"" }.orEmpty()
        val text = if (days.isEmpty()) {
            "Alarm set for $clock $whenText$labelText."
        } else {
            "Alarm set for $clock ${repeatText(days)}$labelText. First one rings $whenText."
        }
        return ok(text, "Alarm set for $clock").copy(card = RichCard.Alarm(next.toInstant().toEpochMilli(), label))
    }

    private fun calendarDay(d: DayOfWeek): Int = when (d) {
        DayOfWeek.MONDAY -> Calendar.MONDAY
        DayOfWeek.TUESDAY -> Calendar.TUESDAY
        DayOfWeek.WEDNESDAY -> Calendar.WEDNESDAY
        DayOfWeek.THURSDAY -> Calendar.THURSDAY
        DayOfWeek.FRIDAY -> Calendar.FRIDAY
        DayOfWeek.SATURDAY -> Calendar.SATURDAY
        DayOfWeek.SUNDAY -> Calendar.SUNDAY
    }

    private fun nextOccurrence(hour: Int, minute: Int, days: List<DayOfWeek>): ZonedDateTime {
        val now = ZonedDateTime.now()
        var candidate = now.withHour(hour).withMinute(minute).withSecond(0).withNano(0)
        repeat(8) {
            if (candidate.isAfter(now) && (days.isEmpty() || candidate.dayOfWeek in days)) return candidate
            candidate = candidate.plusDays(1)
        }
        return candidate
    }

    private fun repeatText(days: List<DayOfWeek>): String {
        val weekdays = DayOfWeek.values().take(5)
        return when {
            days.size == 7 -> "every day"
            days == weekdays -> "every weekday"
            days == listOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY) -> "every weekend"
            else -> {
                val names = days.map { it.getDisplayName(TextStyle.FULL, Locale.getDefault()) + "s" }
                "on " + if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()
            }
        }
    }
}

internal class SetTimerTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "set_timer",
        description = "Starts a countdown timer in the Clock app without opening it. Convert the " +
            "duration to seconds (10 minutes = 600, 1 hour 30 minutes = 5400). Works on the lock screen.",
        inputSchema = Schema.obj(
            "seconds" to Schema.integer("Total length in seconds, 1 to 86400 (24 hours).", 1, 86400),
            "label" to Schema.string("Optional label, e.g. \"Pasta\"."),
            required = listOf("seconds"),
        ),
    )

    override fun chipFor(input: JSONObject): String {
        val seconds = runCatching { input.int("seconds") }.getOrNull() ?: return "Setting a timer"
        return "Setting a ${TimeFmt.shortDuration(seconds.toLong().coerceAtLeast(0))} timer"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val seconds = input.requireInt("seconds")
        if (seconds !in 1..86400) throw BadInput("\"seconds\" must be 1 to 86400.")
        val label = input.str("label")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (label != null) intent.putExtra(AlarmClock.EXTRA_MESSAGE, label)
        if (!startClock(ctx.context, intent)) return fail(NO_CLOCK, "No clock app")
        val length = TimeFmt.duration(seconds.toLong())
        val labelText = label?.let { " for $it" }.orEmpty()
        val totalMs = seconds * 1000L
        return ok("Timer set: $length$labelText, starting now.", "${TimeFmt.shortDuration(seconds.toLong())} timer")
            .copy(card = RichCard.Timer(label, System.currentTimeMillis() + totalMs, totalMs, running = true, remainingMs = totalMs))
    }
}

/** "the pasta timer" / "the timer" for speech. */
private fun timerName(t: ClockTimers.Timer): String = t.label?.let { "the $it timer" } ?: "the timer"

private fun timeLeft(t: ClockTimers.Timer): String {
    val ms = t.remainingMs ?: return if (t.running) "running" else "paused"
    val left = TimeFmt.duration(((ms + 999) / 1000).coerceAtLeast(0))
    return if (t.running) "$left left" else "paused with $left left"
}

/** Timers matching a label (loose), or by its length ("the 10 minute one") via index; null = ambiguous. */
private fun pickTimers(all: List<ClockTimers.Timer>, label: String?, everything: Boolean): List<ClockTimers.Timer>? {
    if (everything || all.size <= 1) return all
    if (label == null) return null
    val want = label.lowercase().replace("timer", "").trim()
    if (want.isEmpty()) return null
    return all.filter { t -> t.label?.lowercase()?.let { it.contains(want) || want.contains(it) } == true }
}

private fun describeTimers(all: List<ClockTimers.Timer>): String =
    all.joinToString("; ") { "${it.label ?: "unnamed timer"}: ${timeLeft(it)}" }

private suspend fun timersReady(ctx: ToolContext): Boolean =
    lol.fucking.phone.notify.NotificationStore.awaitConnected(ctx.context)

internal class CancelTimerTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "cancel_timer",
        description = "Cancels Clock timers, running or paused, or silences one that is ringing right " +
            "now (\"stop the timer\"). With several timers, pass the label the user means or all=true; " +
            "if it's unclear which, it returns the list so you can ask. Instant: confirm in a few words.",
        inputSchema = Schema.obj(
            "label" to Schema.string("Label of the timer to cancel (\"pasta\"), when there are several."),
            "all" to Schema.boolean("Cancel every timer."),
            "ringing" to Schema.boolean("True when the timer is going off right now and the user wants it quiet."),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        if (input.optBoolean("ringing")) "Stopping the timer" else "Cancelling the timer"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        if (input.optBoolean("ringing")) {
            val intent = Intent(AlarmClock.ACTION_DISMISS_TIMER).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (!startClock(ctx.context, intent)) return fail(NO_CLOCK, "No clock app")
            return ok("Stopped the ringing timer.", "Timer stopped")
        }
        if (!timersReady(ctx)) return fail(NO_NOTIFICATION_ACCESS, "Needs notification access")
        val all = ClockTimers.list()
        if (all.isEmpty()) return ok("There are no timers.", "No timers")
        val targets = pickTimers(all, input.str("label"), input.optBoolean("all"))
            ?: return ok("There are ${all.size} timers: ${describeTimers(all)}. Ask which one to cancel, or all.", "Which timer?")
        if (targets.isEmpty()) return ok("No timer matches that. Timers: ${describeTimers(all)}.", "No match")
        val others = all.filter { it !in targets }
        val done = if (others.isEmpty()) {
            ClockTimers.cancelAll()
        } else {
            // Clock has no per-timer cancel with several timers: reset all, restart the rest as they were.
            if (others.any { it.remainingMs == null || !it.running }) {
                return fail("Clock only lets me reset all timers at once, and ${others.joinToString { timerName(it) }} is paused, so I'd lose it. Tell the user to cancel it in the Clock app.", "Couldn't cancel")
            }
            ClockTimers.rebuild(ctx.context, others.map { it to it.remainingMs!! })
        }
        if (!done) return fail("Clock didn't respond to its timer buttons.", "Couldn't cancel")
        val what = if (targets.size == 1) timerName(targets[0]) else "all ${targets.size} timers"
        return ok("Cancelled $what.", "Timer cancelled")
    }
}

internal class TimerStatusTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "timer_status",
        description = "Lists the Clock timers and how much time is left on each (\"how long is left on " +
            "my timer?\", \"what timers do I have?\"). Answer with just the time left, the way a person would say it.",
        inputSchema = Schema.obj(),
    )

    override fun chipFor(input: JSONObject) = "Checking timers"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        if (!timersReady(ctx)) return fail(NO_NOTIFICATION_ACCESS, "Needs notification access")
        val all = ClockTimers.list()
        if (all.isEmpty()) return ok("No timers are set.", "No timers")
        val first = all.first()
        val left = first.remainingMs ?: 0L
        val card = RichCard.Timer(first.label, System.currentTimeMillis() + left, left, first.running, left)
        return ok("${all.size} timer${if (all.size == 1) "" else "s"}: ${describeTimers(all)}.", "Timers")
            .copy(card = card.takeIf { all.size == 1 && first.remainingMs != null })
    }
}

internal class AdjustTimerTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "adjust_timer",
        description = "Changes a Clock timer: add_minutes (\"add 5 minutes to the timer\", negative to take " +
            "time off), pause, or resume. Pass label when there are several timers. Instant: confirm in a few words.",
        inputSchema = Schema.obj(
            "action" to Schema.string("What to do.", listOf("add_minutes", "pause", "resume")),
            "minutes" to Schema.integer("For add_minutes: minutes to add (-60 to 60). Default 1.", -60, 60),
            "label" to Schema.string("Label of the timer, when there are several."),
            required = listOf("action"),
        ),
    )

    override fun chipFor(input: JSONObject): String = when (input.str("action")) {
        "pause" -> "Pausing the timer"
        "resume" -> "Resuming the timer"
        else -> "Changing the timer"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val action = input.choice("action", listOf("add_minutes", "pause", "resume")) ?: throw BadInput("\"action\" is required.")
        if (!timersReady(ctx)) return fail(NO_NOTIFICATION_ACCESS, "Needs notification access")
        val all = ClockTimers.list()
        if (all.isEmpty()) return ok("There are no timers.", "No timers")
        val t = (pickTimers(all, input.str("label"), false)
            ?: return ok("There are ${all.size} timers: ${describeTimers(all)}. Ask which one.", "Which timer?"))
            .firstOrNull() ?: return ok("No timer matches that. Timers: ${describeTimers(all)}.", "No match")
        val several = all.size > 1
        when (action) {
            "pause", "resume" -> {
                if (several) return fail("With several timers Clock has no pause button for just one. Tell the user to use the Clock app.", "Can't pause one")
                val pressed = if (action == "pause") ClockTimers.pause() else ClockTimers.resume()
                if (!pressed) return ok("${timerName(t)} is already ${if (action == "pause") "paused" else "running"}.", "No change")
            }
            else -> {
                val minutes = input.int("minutes") ?: 1
                if (minutes == 0) throw BadInput("\"minutes\" can't be 0.")
                if (!several && minutes in 1..10 && t.running) {
                    repeat(minutes) { i ->
                        if (!ClockTimers.addMinute()) return if (i == 0) fail("Clock didn't let me add time.", "Couldn't add time")
                            else ok("Added $i minute${if (i == 1) "" else "s"} to ${timerName(t)}.", "Added time")
                        kotlinx.coroutines.delay(250)
                    }
                } else {
                    // Rebuild: restart this timer with the new length, the others as they were.
                    if (all.any { it.remainingMs == null || !it.running }) {
                        return fail("A paused timer is in the way; Clock only lets me reset all at once. Tell the user to use the Clock app.", "Couldn't change")
                    }
                    val newMs = t.remainingMs!! + minutes * 60_000L
                    if (newMs < 1_000) return fail("That would take ${timerName(t)} below zero. It has ${timeLeft(t)}.", "Too much")
                    if (!ClockTimers.rebuild(ctx.context, all.map { it to if (it == t) newMs else it.remainingMs!! })) {
                        return fail("Clock didn't respond to its timer buttons.", "Couldn't change")
                    }
                }
            }
        }
        kotlinx.coroutines.delay(400)
        val now = ClockTimers.list().firstOrNull { it.label == t.label }
        val status = now?.let { " It has ${timeLeft(it)}." }.orEmpty()
        return ok(
            when (action) {
                "pause" -> "Paused ${timerName(t)}.$status"
                "resume" -> "Resumed ${timerName(t)}.$status"
                else -> "Changed ${timerName(t)}.$status"
            },
            when (action) { "pause" -> "Timer paused"; "resume" -> "Timer resumed"; else -> "Timer changed" },
        )
    }
}

internal class CancelAlarmTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "cancel_alarm",
        description = "Turns off the next Clock alarm when it rings within 2 hours (skipped once if it repeats), " +
            "by time (24-hour clock), label, or by default the next one. Clock doesn't let other apps " +
            "change alarms further out: then this says to use the Clock app. Instant: confirm in a few words.",
        inputSchema = Schema.obj(
            "hour" to Schema.integer("Hour of the alarm to turn off, 0-23.", 0, 23),
            "minute" to Schema.integer("Minute of that alarm, 0-59. Default 0.", 0, 59),
            "label" to Schema.string("Label of the alarm to turn off, instead of a time."),
        ),
    )

    override fun chipFor(input: JSONObject): String {
        val hour = runCatching { input.int("hour") }.getOrNull()
        val minute = runCatching { input.int("minute") }.getOrNull() ?: 0
        return if (hour != null && hour in 0..23 && minute in 0..59) {
            "Turning off the ${TimeFmt.clock(app, hour, minute)} alarm"
        } else "Turning off the alarm"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val hour = input.int("hour")
        val minute = input.int("minute") ?: 0
        val label = input.str("label")
        val intent = Intent(AlarmClock.ACTION_DISMISS_ALARM).putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        val what: String
        when {
            hour != null -> {
                if (hour !in 0..23 || minute !in 0..59) throw BadInput("Time must be hour 0-23 and minute 0-59.")
                intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_TIME)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_IS_PM, hour >= 12)
                what = "the ${TimeFmt.clock(ctx.context, hour, minute)} alarm"
            }
            label != null -> {
                intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_LABEL)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                what = "the \"$label\" alarm"
            }
            else -> {
                intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT)
                what = "the next alarm"
            }
        }
        val before = nextAlarmTime(ctx.context)
        if (before == null) return ok("No alarms are set, so there's nothing to turn off.", "No alarms set")

        // Clock only lets other apps turn off the next alarm, within ~2 hours of it ringing. We don't
        // drive Clock's screen for the rest: say so plainly instead.
        val soon = before - System.currentTimeMillis() < 2 * 60 * 60 * 1000L
        val nextMatches = hour == null || Instant.ofEpochMilli(before).atZone(ZoneId.systemDefault()).let { it.hour == hour && it.minute == minute }
        if (!soon || !nextMatches) {
            return ok(
                "Google Clock only lets other apps turn off the next alarm in the 2 hours before it rings, " +
                    "so $what has to be switched off in the Clock app. Tell the user that in one sentence.",
                "Turn it off in Clock",
            )
        }
        // It's the next alarm: Clock honors "dismiss the next one" headlessly, while dismiss-by-time or
        // -label falls back to opening Clock's screen.
        intent.removeExtra(AlarmClock.EXTRA_HOUR)
        intent.removeExtra(AlarmClock.EXTRA_MINUTES)
        intent.removeExtra(AlarmClock.EXTRA_IS_PM)
        intent.removeExtra(AlarmClock.EXTRA_MESSAGE)
        intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, AlarmClock.ALARM_SEARCH_MODE_NEXT)
        if (!startClock(ctx.context, intent)) return fail(NO_CLOCK, "No clock app")

        // Clock applies the change asynchronously; watch the system's next-alarm for up to 2 s.
        var after: Long? = before
        for (attempt in 1..8) {
            delay(250)
            after = nextAlarmTime(ctx.context)
            if (after != before) break
        }
        if (after == before) {
            return ok(
                "Asked the Clock app to turn off $what, but it hasn't confirmed. If several alarms " +
                    "match, Clock may be showing a list; tell the user to pick one there.",
                "Alarm not confirmed",
            )
        }
        val nextText = after?.let { "Your next alarm is now ${describeAlarm(ctx.context, it)}." } ?: "No other alarms are set."
        return ok("Turned off $what. $nextText", "Alarm off")
    }
}

internal class NextAlarmTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "get_next_alarm",
        description = "Tells when the next alarm on the phone will ring (\"what time is my alarm\", " +
            "\"is my alarm set\"). Only the next one; Android doesn't expose the full list.",
        inputSchema = Schema.obj(),
    )

    override fun chipFor(input: JSONObject) = "Checking alarms"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val next = nextAlarmTime(ctx.context) ?: return ok("No alarms are set.", "No alarms set")
        return ok("Your next alarm is at ${describeAlarm(ctx.context, next)}.", "Next alarm")
    }
}
