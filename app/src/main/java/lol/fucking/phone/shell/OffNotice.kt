package lol.fucking.phone.shell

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
import android.graphics.drawable.Icon
import android.net.Uri
import android.util.Log
import lol.fucking.phone.R
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.ui.MainActivity

/**
 * The "Claude Phone is off" notification: shown when the hotword watch is enabled but Shizuku isn't
 * running (after a reboot, or when it dies), cleared by [ShellBridge] once the shell service is up.
 */
object OffNotice {
    private const val TAG = "OffNotice"
    private const val CHANNEL = "status"
    private const val NOTIFICATION_ID = 11
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    const val ACTION_CHECK = "lol.fucking.phone.OFF_CHECK"
    const val BOOT_GRACE_MS = 20_000L

    /** After a reboot: look again in [delayMs] (an inexact alarm, so it survives the receiver returning). */
    fun scheduleCheck(context: Context, delayMs: Long = BOOT_GRACE_MS) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, OffCheckReceiver::class.java)
            .setAction(ACTION_CHECK)
            .setData(Uri.parse("claude-phone://off-check"))
        val pi = PendingIntent.getBroadcast(
            context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, android.os.SystemClock.elapsedRealtime() + delayMs, pi)
    }

    /** Posts the notice if the hotword is enabled and Shizuku still isn't up. */
    fun postIfOff(context: Context) {
        val status = ShellBridge.status.value
        val off = status == ShellStatus.NOT_RUNNING || status == ShellStatus.NOT_INSTALLED
        if (off && Prefs(context).hotwordEnabled) post(context) else Log.i(TAG, "not posting ($status)")
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun post(context: Context) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Status", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Tells you when Claude Phone can't hear “Hey Google”"
                },
            )
        }
        val settings = PendingIntent.getActivity(
            context, 1, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val shizuku = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?.let { PendingIntent.getActivity(context, 2, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
            ?: settings
        val n = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ui_spark)
            .setContentTitle("Claude Phone is off")
            .setContentText("Start Shizuku so “Hey Google” opens Claude.")
            .setCategory(Notification.CATEGORY_STATUS)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(shizuku)
            .addAction(Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ui_spark), "Settings", settings).build())
            .build()
        nm.notify(NOTIFICATION_ID, n)
    }
}

/** The delayed look after boot. App.onCreate has already started [ShellBridge] by the time this runs. */
class OffCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == OffNotice.ACTION_CHECK) OffNotice.postIfOff(context.applicationContext)
    }
}
