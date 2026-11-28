package lol.fucking.phone.tools

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.text.format.DateFormat
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.core.PhoneTool
import lol.fucking.phone.core.ToolContext
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

private const val TAG = "PhoneTools"

/** Common base: the app context (for chips and labels) and the runtime permissions a call needs. */
internal abstract class BaseTool(protected val app: Context) : PhoneTool {
    /** Runtime permissions this call needs; [ToolRegistry] checks them before [run]. */
    open fun permissionsFor(input: JSONObject): List<String> = emptyList()
}

internal fun Context.hasPermission(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

internal fun permissionLabel(permission: String): String = when (permission) {
    Manifest.permission.READ_CONTACTS -> "Contacts"
    Manifest.permission.CALL_PHONE -> "Phone"
    Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS -> "SMS"
    Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR -> "Calendar"
    Manifest.permission.READ_CALL_LOG -> "Call logs"
    Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION -> "Location"
    Manifest.permission.POST_NOTIFICATIONS -> "Notifications"
    else -> permission.substringAfterLast('.')
}

internal fun missingPermissionText(missing: List<String>): String {
    val names = missing.joinToString { it.substringAfterLast('.') }
    val groups = missing.map(::permissionLabel).distinct().joinToString(" and ")
    return "Permission $names not granted. Tell the user to open Claude Phone settings and allow $groups."
}

/**
 * If the phone is locked, asks the user to unlock (keyguard dismiss runs on the main thread).
 * True when the phone is unlocked afterwards.
 */
internal suspend fun ensureUnlocked(ctx: ToolContext): Boolean {
    if (!ctx.isLocked()) return true
    val unlocked = try {
        withContext(Dispatchers.Main) { ctx.requestUnlock() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        debugLog("requestUnlock failed: $e")
        false
    }
    return unlocked || !ctx.isLocked()
}

internal const val UNLOCK_DECLINED =
    "The phone is still locked. Tell the user to unlock their phone, then ask again."

/** Starts an activity from any context (adds NEW_TASK). False when no app handles it. */
internal fun Context.launch(intent: Intent): Boolean = try {
    startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: ActivityNotFoundException) {
    false
}

/** True when [packageName] has an activity for [intent] (we hold QUERY_ALL_PACKAGES). */
internal fun Context.canHandle(intent: Intent, packageName: String? = null): Boolean {
    val probe = Intent(intent).apply { if (packageName != null) setPackage(packageName) }
    return packageManager.resolveActivity(probe, PackageManager.ResolveInfoFlags.of(0L)) != null
}

internal fun debugLog(message: String) {
    if (BuildConfig.DEBUG) Log.d(TAG, message)
}

/** Spoken-style times and dates, following the phone's 12/24-hour setting. */
internal object TimeFmt {
    fun clock(context: Context, hour: Int, minute: Int): String =
        if (DateFormat.is24HourFormat(context)) {
            String.format(Locale.ROOT, "%d:%02d", hour, minute)
        } else {
            val h = if (hour % 12 == 0) 12 else hour % 12
            String.format(Locale.ROOT, "%d:%02d %s", h, minute, if (hour < 12) "AM" else "PM")
        }

    fun clock(context: Context, time: ZonedDateTime): String = clock(context, time.hour, time.minute)

    /** "today", "tomorrow", "yesterday", "Saturday" (within a week), else "Saturday, December 6". */
    fun day(date: LocalDate, today: LocalDate = LocalDate.now()): String {
        val diff = date.toEpochDay() - today.toEpochDay()
        val weekday = date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        return when {
            diff == 0L -> "today"
            diff == 1L -> "tomorrow"
            diff == -1L -> "yesterday"
            diff in 2L..6L -> weekday
            else -> "$weekday, ${date.month.getDisplayName(TextStyle.FULL, Locale.getDefault())} ${date.dayOfMonth}"
        }
    }

    /** A past moment: "just now", "12 minutes ago", "today at 9:05 AM", "yesterday at 6:40 PM". */
    fun ago(context: Context, epochMs: Long, now: Long = System.currentTimeMillis()): String {
        val minutes = (now - epochMs) / 60_000
        if (minutes < 1) return "just now"
        if (minutes < 60) return if (minutes == 1L) "a minute ago" else "$minutes minutes ago"
        val t = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
        return "${day(t.toLocalDate(), LocalDate.now(t.zone))} at ${clock(context, t)}"
    }

    /** A future moment: "6:00 PM today", "9:00 AM Saturday". */
    fun at(context: Context, epochMs: Long): String {
        val t = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
        return "${clock(context, t)} ${day(t.toLocalDate(), LocalDate.now(t.zone))}"
    }

    /** Full date for headers: "Thursday, November 20". */
    fun fullDate(date: LocalDate): String =
        "${date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())}, " +
            "${date.month.getDisplayName(TextStyle.FULL, Locale.getDefault())} ${date.dayOfMonth}"

    /** "1 hour and 5 minutes", "45 seconds". Rounds to whole minutes above an hour. */
    fun duration(totalSeconds: Long): String {
        if (totalSeconds <= 0) return "0 seconds"
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = if (h > 0) 0 else totalSeconds % 60
        val parts = buildList {
            if (h > 0) add(unit(h, "hour"))
            if (m > 0) add(unit(m, "minute"))
            if (s > 0) add(unit(s, "second"))
        }
        return when (parts.size) {
            0 -> "less than a minute"
            1 -> parts[0]
            else -> parts.dropLast(1).joinToString(", ") + " and " + parts.last()
        }
    }

    /** Compact form for chips: "10 min", "1 h 30 min", "45 s". */
    fun shortDuration(totalSeconds: Long): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return buildList {
            if (h > 0) add("$h h")
            if (m > 0) add("$m min")
            if (s > 0 && h == 0L) add("$s s")
        }.joinToString(" ").ifEmpty { "0 s" }
    }

    private fun unit(n: Long, name: String) = if (n == 1L) "1 $name" else "$n ${name}s"
}
