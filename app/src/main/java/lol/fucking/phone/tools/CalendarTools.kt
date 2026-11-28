package lol.fucking.phone.tools

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Instances
import android.provider.CalendarContract.Reminders
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

private const val DAY_MS = 24L * 60 * 60 * 1000
private val TIME_RE = Regex("^(\\d{1,2}):(\\d{2})$")

private fun parseDate(s: String, key: String): LocalDate = try {
    LocalDate.parse(s.trim())
} catch (e: DateTimeParseException) {
    throw BadInput("\"$key\" must be a date like 2026-11-20, got \"$s\".")
}

private fun parseTime(s: String, key: String): LocalTime {
    val m = TIME_RE.matchEntire(s.trim()) ?: throw BadInput("\"$key\" must be 24-hour HH:MM like 15:30, got \"$s\".")
    val h = m.groupValues[1].toInt()
    val min = m.groupValues[2].toInt()
    if (h !in 0..23 || min !in 0..59) throw BadInput("\"$key\" is not a real time: \"$s\".")
    return LocalTime.of(h, min)
}

/** Short spoken place: meeting links become the service name. */
private fun spokenLocation(location: String?): String? {
    val l = location?.trim()?.ifEmpty { null } ?: return null
    val lower = l.lowercase()
    return when {
        "zoom.us" in lower -> "Zoom"
        "meet.google.com" in lower -> "Google Meet"
        "teams.microsoft" in lower || "teams.live" in lower -> "Teams"
        "webex" in lower -> "Webex"
        lower.startsWith("http") -> "online"
        l.length > 80 -> l.take(80).substringBeforeLast(' ') + "…"
        else -> l
    }
}

internal class GetEventsTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "get_events",
        description = "Reads the user's calendar events (all visible calendars) for a day or a range " +
            "of days, in order, with times in the phone's time zone; events the user declined are " +
            "left out. Use for \"what's on my calendar\", \"am I free Friday afternoon\", \"when is my " +
            "dentist appointment\" (pass query and a longer range). Answer briefly: count, then the " +
            "first few, as Gemini would.",
        inputSchema = Schema.obj(
            "start_date" to Schema.string("First day, YYYY-MM-DD. Omit for today."),
            "days" to Schema.integer("Number of days from start_date. Default 1 (that day only), or 30 when query is set.", 1, 90),
            "query" to Schema.string("Only events whose title or place matches these words, e.g. \"dentist\"."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL
    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.READ_CALENDAR)

    override fun chipFor(input: JSONObject): String =
        input.str("query")?.let { "Searching your calendar for $it…" } ?: "Checking your calendar…"

    private data class Ev(
        val id: Long,
        val title: String,
        val allDay: Boolean,
        val begin: Long,
        val end: Long,
        val day: LocalDate,
        val location: String?,
    )

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val query = input.str("query")
        val start = input.str("start_date")?.let { parseDate(it, "start_date") } ?: today
        val days = (input.int("days") ?: if (query != null) 30 else 1).coerceIn(1, 90)
        val endDate = start.plusDays(days.toLong())
        val rangeBegin = start.atStartOfDay(zone).toInstant().toEpochMilli()
        val rangeEnd = endDate.atStartOfDay(zone).toInstant().toEpochMilli()

        // All-day events are stored at UTC midnights: widen the query a day each way, then filter
        // timed events by instant and all-day events by calendar date.
        val uri = Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, rangeBegin - DAY_MS)
            ContentUris.appendId(it, rangeEnd + DAY_MS)
        }.build()
        val projection = arrayOf(
            Instances.EVENT_ID, Instances.TITLE, Instances.ALL_DAY, Instances.BEGIN, Instances.END,
            Instances.EVENT_LOCATION, Instances.SELF_ATTENDEE_STATUS,
        )
        val events = ArrayList<Ev>()
        val seen = HashSet<Pair<Long, Long>>()
        context.contentResolver.query(uri, projection, "${Instances.VISIBLE} = 1", null, "${Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext()) {
                if (c.getInt(6) == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
                val id = c.getLong(0)
                val title = c.getString(1)?.trim()?.ifEmpty { null } ?: "Untitled event"
                val allDay = c.getInt(2) == 1
                val begin = c.getLong(3)
                val end = c.getLong(4).coerceAtLeast(begin)
                val day: LocalDate = if (allDay) {
                    val first = Instant.ofEpochMilli(begin).atZone(ZoneOffset.UTC).toLocalDate()
                    val last = Instant.ofEpochMilli(end).atZone(ZoneOffset.UTC).toLocalDate().let { if (it > first) it else first.plusDays(1) }
                    if (last <= start || first >= endDate) continue
                    if (first < start) start else first
                } else {
                    if (end <= rangeBegin && !(end == begin && begin == rangeBegin)) continue
                    if (begin >= rangeEnd) continue
                    Instant.ofEpochMilli(maxOf(begin, rangeBegin)).atZone(zone).toLocalDate()
                }
                val location = c.getString(5)
                if (query != null && !matches(query, title, location)) continue
                if (!seen.add(id to begin)) continue
                events += Ev(id, title, allDay, begin, end, day, location)
            }
        }

        val span = when {
            days > 1 -> "from ${TimeFmt.fullDate(start)} through ${TimeFmt.fullDate(endDate.minusDays(1))}"
            TimeFmt.day(start, today) in setOf("today", "tomorrow", "yesterday") -> TimeFmt.day(start, today)
            else -> "on ${TimeFmt.fullDate(start)}"
        }
        if (events.isEmpty()) {
            val text = if (query != null) "No events matching \"$query\" $span." else "Nothing on the calendar $span."
            return ok(text, "No events")
        }

        events.sortWith(compareBy<Ev> { it.day }.thenByDescending { it.allDay }.thenBy { it.begin })
        val max = 25
        val now = System.currentTimeMillis()
        val lines = ArrayList<String>()
        lines += "${events.size} event${if (events.size == 1) "" else "s"} $span${if (query != null) " matching \"$query\"" else ""}:"
        var currentDay: LocalDate? = null
        for (e in events.take(max)) {
            if (days > 1 && e.day != currentDay) {
                currentDay = e.day
                lines += "${TimeFmt.fullDate(e.day)}${TimeFmt.day(e.day, today).let { if (it == "today" || it == "tomorrow") " ($it)" else "" }}:"
            }
            val place = spokenLocation(e.location)?.let { " ($it)" }.orEmpty()
            val time = if (e.allDay) "All day" else {
                val b = Instant.ofEpochMilli(e.begin).atZone(zone)
                val en = Instant.ofEpochMilli(e.end).atZone(zone)
                val endText = if (en.toLocalDate() != b.toLocalDate()) "${TimeFmt.day(en.toLocalDate(), today)} ${TimeFmt.clock(context, en)}" else TimeFmt.clock(context, en)
                if (e.end == e.begin) TimeFmt.clock(context, b) else "${TimeFmt.clock(context, b)} to $endText"
            }
            val status = when {
                e.allDay -> ""
                e.end <= now -> " (already over)"
                e.begin <= now -> " (happening now)"
                else -> ""
            }
            lines += "- $time: ${e.title}$place$status"
        }
        if (events.size > max) lines += "…and ${events.size - max} more."
        // The card lists up to 6 events (with their day when the range spans several): times and titles,
        // which are hard to hold by ear.
        val firstDay = events.first().day
        val multiDay = events.any { it.day != firstDay }
        val cardItems = events.take(6).map { e ->
            val b = Instant.ofEpochMilli(e.begin).atZone(zone)
            val mins = (e.end - e.begin) / 60_000
            val length = when {
                e.allDay || mins <= 0 -> null
                mins < 60 -> "$mins min"
                mins % 60 == 0L -> "${mins / 60} hr"
                else -> "${mins / 60} hr ${mins % 60} min"
            }
            val dayTag = if (multiDay) e.day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) + " " else ""
            RichCard.Events.Item(
                time = dayTag + if (e.allDay) "All day" else TimeFmt.clock(context, b),
                title = e.title,
                detail = listOfNotNull(length, spokenLocation(e.location)?.substringBefore(',')).joinToString(" · ").ifEmpty { null },
            )
        }
        val card = RichCard.Events(if (multiDay) "These days" else TimeFmt.day(firstDay, today).replaceFirstChar { it.uppercase() }, cardItems)
        return ok(lines.joinToString("\n"), "${events.size} event${if (events.size == 1) "" else "s"}").copy(card = card)
    }

    private fun matches(query: String, title: String, location: String?): Boolean {
        val q = Fuzzy.normalize(query)
        if (q.isEmpty()) return true
        val haystack = Fuzzy.normalize("$title ${location.orEmpty()}")
        return q.split(' ').all { it in haystack } || Fuzzy.score(query, title) >= 60
    }
}

internal class AddEventTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.PERSONAL

    override val spec = ToolSpec(
        name = "add_event",
        description = "Adds an event to the user's main calendar (it syncs to their account). Give " +
            "the date and, for a timed event, a 24-hour start time; without start_time it is an " +
            "all-day event. Default length is 1 hour. Confirm the details out loud first unless the " +
            "user stated them all clearly. Returns what was saved.",
        inputSchema = Schema.obj(
            "title" to Schema.string("Event title, e.g. \"Dentist\"."),
            "date" to Schema.string("Day of the event, YYYY-MM-DD."),
            "start_time" to Schema.string("Start, 24-hour HH:MM, e.g. \"15:30\". Omit for all day."),
            "end_time" to Schema.string("End, 24-hour HH:MM. Earlier than the start means the next day."),
            "duration_minutes" to Schema.integer("Length in minutes when end_time is not given. Default 60.", 1, 1440),
            "location" to Schema.string("Place or address."),
            "notes" to Schema.string("Description or notes."),
            "reminder_minutes" to Schema.integer("Notify this many minutes before. Omit for the calendar's default.", 0, 40320),
            required = listOf("title", "date"),
        ),
    )

    override fun permissionsFor(input: JSONObject) =
        listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)

    override fun chipFor(input: JSONObject): String =
        input.str("title")?.let { "Adding $it to your calendar" } ?: "Adding to your calendar"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        val title = input.requireStr("title")
        val date = parseDate(input.requireStr("date"), "date")
        val startTime = input.str("start_time")?.let { parseTime(it, "start_time") }
        val location = input.str("location")
        val notes = input.str("notes")
        val reminder = input.int("reminder_minutes")?.coerceIn(0, 40320)
        val zone = ZoneId.systemDefault()

        val calendarId = primaryCalendar(context)
            ?: return fail("There's no writable calendar on this phone. Tell the user to add a Google account with Calendar sync.", "No calendar")

        val values = ContentValues().apply {
            put(Events.CALENDAR_ID, calendarId)
            put(Events.TITLE, title)
            if (location != null) put(Events.EVENT_LOCATION, location)
            if (notes != null) put(Events.DESCRIPTION, notes)
        }
        val whenText: String
        if (startTime == null) {
            values.put(Events.ALL_DAY, 1)
            values.put(Events.EVENT_TIMEZONE, "UTC")
            values.put(Events.DTSTART, date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            values.put(Events.DTEND, date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            whenText = "${TimeFmt.fullDate(date)}, all day"
        } else {
            val begin = date.atTime(startTime).atZone(zone)
            val end = input.str("end_time")?.let { parseTime(it, "end_time") }?.let { t ->
                date.atTime(t).atZone(zone).let { if (it.isAfter(begin)) it else it.plusDays(1) }
            } ?: begin.plusMinutes((input.int("duration_minutes") ?: 60).coerceIn(1, 1440).toLong())
            values.put(Events.EVENT_TIMEZONE, zone.id)
            values.put(Events.DTSTART, begin.toInstant().toEpochMilli())
            values.put(Events.DTEND, end.toInstant().toEpochMilli())
            val endText = if (end.toLocalDate() != begin.toLocalDate()) "${TimeFmt.fullDate(end.toLocalDate())} ${TimeFmt.clock(context, end)}" else TimeFmt.clock(context, end)
            whenText = "${TimeFmt.fullDate(date)}, ${TimeFmt.clock(context, begin)} to $endText"
        }

        val uri = context.contentResolver.insert(Events.CONTENT_URI, values)
            ?: return fail("The calendar didn't accept the event.", "Not added")
        if (reminder != null) {
            val r = ContentValues().apply {
                put(Reminders.EVENT_ID, ContentUris.parseId(uri))
                put(Reminders.MINUTES, reminder)
                put(Reminders.METHOD, Reminders.METHOD_ALERT)
            }
            runCatching { context.contentResolver.insert(Reminders.CONTENT_URI, r) }
                .onFailure { debugLog("reminder insert failed: $it") }
        }
        val placeText = location?.let { " at $it" }.orEmpty()
        val reminderText = reminder?.let { if (it == 0) " Reminder at the start." else " Reminder ${TimeFmt.duration(it * 60L)} before." }.orEmpty()
        return ok("Added \"$title\" on $whenText$placeText.$reminderText", "Added $title")
    }

    /** The user's own main calendar: primary Google calendar first, then any owned writable one. */
    private fun primaryCalendar(context: Context): Long? {
        val projection = arrayOf(Calendars._ID, Calendars.IS_PRIMARY, Calendars.ACCOUNT_TYPE,
            Calendars.ACCOUNT_NAME, Calendars.OWNER_ACCOUNT, Calendars.CALENDAR_ACCESS_LEVEL)
        val selection = "${Calendars.CALENDAR_ACCESS_LEVEL} >= ${Calendars.CAL_ACCESS_CONTRIBUTOR} AND " +
            "${Calendars.VISIBLE} = 1 AND ${Calendars.SYNC_EVENTS} = 1"
        var best: Long? = null
        var bestScore = -1
        context.contentResolver.query(Calendars.CONTENT_URI, projection, selection, null, null)?.use { c ->
            while (c.moveToNext()) {
                var score = 0
                if (!c.isNull(1) && c.getInt(1) == 1) score += 8
                if (c.getString(2) == "com.google") score += 4
                if (c.getString(3) != null && c.getString(3) == c.getString(4)) score += 2
                if (c.getInt(5) >= Calendars.CAL_ACCESS_OWNER) score += 1
                if (score > bestScore) {
                    bestScore = score
                    best = c.getLong(0)
                }
            }
        }
        return best
    }
}
