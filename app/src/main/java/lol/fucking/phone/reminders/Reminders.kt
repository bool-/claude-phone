package lol.fucking.phone.reminders

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.AtomicFile
import android.util.Log
import lol.fucking.phone.R
import lol.fucking.phone.shell.OffNotice
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A reminder that fires as a notification at [at] (epoch ms). */
data class Reminder(val id: Int, val text: String, val at: Long, val createdAt: Long)

/**
 * Reminders kept on the phone only: a JSON file in the app's files dir, an exact AlarmManager alarm
 * per reminder (inexact when the user hasn't allowed exact alarms), and a notification when it fires.
 * Alarms don't survive a reboot, so [BootReceiver] reschedules them.
 */
object Reminders {
    private const val TAG = "Reminders"
    const val ACTION_FIRE = "lol.fucking.phone.REMINDER"
    const val EXTRA_ID = "reminder_id"
    private const val CHANNEL = "reminders"

    private val lock = Any()

    fun all(context: Context): List<Reminder> = synchronized(lock) { load(context).items.sortedBy { it.at } }

    fun canScheduleExact(context: Context): Boolean =
        context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

    fun add(context: Context, text: String, at: Long): Reminder = synchronized(lock) {
        val data = load(context)
        val r = Reminder(data.nextId, text, at, System.currentTimeMillis())
        save(context, Data(data.nextId + 1, data.items + r))
        schedule(context, r)
        r
    }

    /** Cancels and forgets the reminders with [ids]; returns the ones removed. */
    fun cancel(context: Context, ids: Set<Int>): List<Reminder> = synchronized(lock) {
        val data = load(context)
        val (gone, kept) = data.items.partition { it.id in ids }
        if (gone.isNotEmpty()) save(context, Data(data.nextId, kept))
        gone.forEach { unschedule(context, it.id) }
        gone
    }

    /** After a reboot or update: re-arm every pending reminder, and fire the ones that came due meanwhile. */
    fun rescheduleAll(context: Context) {
        val now = System.currentTimeMillis()
        val (due, later) = all(context).partition { it.at <= now }
        later.forEach { schedule(context, it) }
        due.forEach { fire(context, it.id, late = true) }
    }

    /** Posts the reminder's notification and removes it from the store. */
    fun fire(context: Context, id: Int, late: Boolean = false) {
        val r = synchronized(lock) {
            val data = load(context)
            val found = data.items.firstOrNull { it.id == id } ?: return
            save(context, Data(data.nextId, data.items - found))
            found
        }
        notify(context, r, late)
    }

    private fun schedule(context: Context, r: Reminder) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = pendingIntent(context, r.id, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        try {
            if (am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.at, pi)
        }
    }

    private fun unschedule(context: Context, id: Int) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        pendingIntent(context, id, PendingIntent.FLAG_NO_CREATE)?.let {
            am.cancel(it)
            it.cancel()
        }
    }

    private fun pendingIntent(context: Context, id: Int, flags: Int): PendingIntent? {
        val intent = Intent(context, ReminderReceiver::class.java)
            .setAction(ACTION_FIRE)
            .setData(Uri.parse("claude-phone://reminder/$id"))
            .putExtra(EXTRA_ID, id)
        return PendingIntent.getBroadcast(context, id, intent, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun notify(context: Context, r: Reminder, late: Boolean) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "reminder ${r.id} fired but notifications aren't allowed")
            return
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Reminders you asked Claude to set"
                },
            )
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ui_spark)
            .setContentTitle(if (late) "Reminder (while your phone was off)" else "Reminder")
            .setContentText(r.text)
            .setStyle(Notification.BigTextStyle().bigText(r.text))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setWhen(r.at)
            .setShowWhen(true)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        nm.notify("reminder", r.id, n)
    }

    // ---- Storage ----

    private data class Data(val nextId: Int, val items: List<Reminder>)

    private fun file(context: Context) = AtomicFile(File(context.applicationContext.filesDir, "reminders.json"))

    private fun load(context: Context): Data {
        val f = file(context)
        if (!f.baseFile.exists()) return Data(1, emptyList())
        return try {
            val json = JSONObject(String(f.readFully(), Charsets.UTF_8))
            val arr = json.optJSONArray("reminders") ?: JSONArray()
            val items = (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val text = o.optString("text").ifEmpty { return@mapNotNull null }
                Reminder(o.optInt("id"), text, o.optLong("at"), o.optLong("created"))
            }
            Data(json.optInt("next_id", (items.maxOfOrNull { it.id } ?: 0) + 1), items)
        } catch (e: Exception) {
            Log.w(TAG, "reminders file unreadable: ${e.javaClass.simpleName}")
            Data(1, emptyList())
        }
    }

    private fun save(context: Context, data: Data) {
        val arr = JSONArray()
        data.items.forEach { r ->
            arr.put(JSONObject().put("id", r.id).put("text", r.text).put("at", r.at).put("created", r.createdAt))
        }
        val bytes = JSONObject().put("next_id", data.nextId).put("reminders", arr).toString().toByteArray(Charsets.UTF_8)
        val f = file(context)
        val out = f.startWrite()
        try {
            out.write(bytes)
            f.finishWrite(out)
        } catch (e: Exception) {
            f.failWrite(out)
            throw e
        }
    }
}

/** Fires one reminder (our own explicit PendingIntent). */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Reminders.ACTION_FIRE) return
        val id = intent.getIntExtra(Reminders.EXTRA_ID, -1)
        if (id > 0) Reminders.fire(context.applicationContext, id)
    }
}

/** Re-arms reminders after a reboot, an app update, or a change to the exact-alarm permission. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) OffNotice.scheduleCheck(context.applicationContext)
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
            -> Reminders.rescheduleAll(context.applicationContext)
        }
    }
}
