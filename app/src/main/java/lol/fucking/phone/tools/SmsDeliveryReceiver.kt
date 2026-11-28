package lol.fucking.phone.tools

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.SmsMessage
import lol.fucking.phone.core.ConvLog

/**
 * Carrier delivery reports for texts Claude sent. Arrives seconds to minutes after sending (after the
 * turn is over), so it's logged to the conversation log, and a failed delivery gets a notification.
 */
class SmsDeliveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val to = intent.getStringExtra(EXTRA_TO) ?: "?"
        val part = intent.getIntExtra(EXTRA_PART, 0)
        val parts = intent.getIntExtra(EXTRA_PARTS, 1)
        val pdu = intent.getByteArrayExtra("pdu")
        val format = intent.getStringExtra("format")
        // TP-Status: 0..31 delivered, 32..63 still trying, 64+ failed. No pdu: report the result code.
        val status = pdu?.let { runCatching { SmsMessage.createFromPdu(it, format).status }.getOrNull() }
        val outcome = when {
            status == null -> if (resultCode == android.app.Activity.RESULT_OK) "delivered" else "unknown"
            status < 32 -> "delivered"
            status < 64 -> "pending"
            else -> "failed"
        }
        ConvLog.init(context)
        ConvLog.event("sms_delivery", "to", to, "part", part + 1, "parts", parts, "outcome", outcome, "tp_status", status)
        if (outcome == "failed") notifyFailed(context, to)
    }

    private fun notifyFailed(context: Context, to: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Text delivery", NotificationManager.IMPORTANCE_DEFAULT))
        }
        nm.notify(
            to.hashCode(),
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Text to $to wasn't delivered")
                .setContentText("The carrier reported it as failed. Send it again from Messages.")
                .setAutoCancel(true)
                .build(),
        )
    }

    companion object {
        const val EXTRA_TO = "to"
        const val EXTRA_PART = "part"
        const val EXTRA_PARTS = "parts"
        private const val CHANNEL = "sms_delivery"
    }
}
