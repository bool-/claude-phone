package lol.fucking.phone.tools

import android.app.PendingIntent
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import androidx.core.content.FileProvider
import lol.fucking.phone.core.ConvLog
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/**
 * Sends a picture message (MMS) by building the MMS SendReq PDU ourselves (WAP-209 / OMA MMS 1.2),
 * writing it to a file the phone's messaging service can read, and handing it to SmsManager.
 * Same as a text: no UI, and the carrier's result comes back to [MmsSentReceiver].
 */
internal object MmsSender {
    /** True when SmsManager accepted the request. Delivery is reported later by [MmsSentReceiver]. */
    fun send(context: Context, number: String, jpeg: ByteArray, text: String): Boolean = runCatching {
        val pdu = encodeSendReq(number, jpeg, text)
        val dir = File(context.cacheDir, "mms").apply { mkdirs() }
        val file = File(dir, "out-${System.currentTimeMillis()}.pdu")
        file.writeBytes(pdu)
        val uri = FileProvider.getUriForFile(context, context.packageName + ".mmsfiles", file)
        // The phone's messaging service reads the PDU through this grant.
        context.grantUriPermission("com.android.phone", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val subId = SubscriptionManager.getDefaultSmsSubscriptionId()
        val base = context.getSystemService(SmsManager::class.java) ?: return@runCatching false
        val sms = if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) base.createForSubscriptionId(subId) else base
        val sent = PendingIntent.getBroadcast(
            context, UUID.randomUUID().hashCode(),
            Intent(context, MmsSentReceiver::class.java).putExtra(MmsSentReceiver.EXTRA_TO, number),
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        ConvLog.event("mms_request", "to", number, "bytes", pdu.size)
        sms.sendMultimediaMessage(context, uri, null, null, sent)
        true
    }.onFailure { ConvLog.event("mms_failed", "error", it.javaClass.simpleName, "detail", it.message) }
        .getOrDefault(false)

    // ---- PDU encoding -------------------------------------------------------------------------

    private fun encodeSendReq(to: String, jpeg: ByteArray, text: String): ByteArray {
        val out = ByteArrayOutputStream()
        // Headers (well-known field codes, WAP-209)
        out.write(0x8C); out.write(0x80)                              // X-Mms-Message-Type: m-send-req
        out.write(0x98); out.write(txt(UUID.randomUUID().toString().take(16))) // X-Mms-Transaction-ID
        out.write(0x8D); out.write(0x92)                              // X-Mms-MMS-Version: 1.2
        out.write(0x89); out.write(0x01); out.write(0x81)             // From: insert-address-token
        out.write(0x97); out.write(txt("$to/TYPE=PLMN"))              // To
        out.write(0x84); out.write(txt("application/vnd.wap.multipart.related")) // Content-Type
        // Body: multipart with an optional text part and the photo
        val parts = ArrayList<ByteArray>()
        if (text.isNotBlank()) {
            parts += part("text/plain", listOf(), text.toByteArray(Charsets.UTF_8))
        }
        parts += part("image/jpeg", listOf(0x8E to "photo.jpg", 0xC0 to "<photo>"), jpeg)
        out.write(uintvar(parts.size))
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    /** One MMS part: header length, data length, the content type, its headers, then the data. */
    private fun part(contentType: String, headers: List<Pair<Int, String>>, data: ByteArray): ByteArray {
        val h = ByteArrayOutputStream()
        h.write(txt(contentType))
        headers.forEach { (code, value) -> h.write(code); h.write(txt(value)) }
        val hb = h.toByteArray()
        val out = ByteArrayOutputStream()
        out.write(uintvar(hb.size))
        out.write(uintvar(data.size))
        out.write(hb)
        out.write(data)
        return out.toByteArray()
    }

    /** Null-terminated text, as MMS encodes strings. */
    private fun txt(s: String): ByteArray = s.toByteArray(Charsets.UTF_8) + byteArrayOf(0)

    /** WAP uintvar: 7 bits per byte, high bit set on all but the last. */
    private fun uintvar(value: Int): ByteArray {
        val bytes = ArrayList<Int>()
        var v = value
        bytes += v and 0x7F
        v = v ushr 7
        while (v > 0) {
            bytes += (v and 0x7F) or 0x80
            v = v ushr 7
        }
        return bytes.reversed().map { it.toByte() }.toByteArray()
    }
}

/** Reports the carrier's answer for an MMS we sent (logged; a failure is shown on the card when possible). */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val to = intent.getStringExtra(EXTRA_TO) ?: "?"
        val ok = resultCode == Activity.RESULT_OK
        ConvLog.init(context)
        ConvLog.event("mms_result", "to", to, "outcome", if (ok) "accepted" else "failed", "code", resultCode)
    }

    companion object {
        const val EXTRA_TO = "to"
    }
}
