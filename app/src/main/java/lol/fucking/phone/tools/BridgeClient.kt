package lol.fucking.phone.tools

import android.content.Context
import android.util.Base64
import android.util.Log
import lol.fucking.phone.settings.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Sends through the Google Messages bridge on your server: texts and photos as RCS from the chosen line. */
internal object BridgeClient {
    private const val TAG = "Bridge"

    /** Told to the model so it can say why a send fell back, in a few words. */
    const val DOWN_NOTE = "It went as a regular SMS/MMS because the Google Messages bridge is disconnected and needs re-pairing. Tell the user that in a few words."
    const val READ_DOWN_NOTE = "RCS texts couldn't be read because the Google Messages bridge is disconnected and needs re-pairing, so these are SMS only. Tell the user that in a few words."

    /** When a bridge call last failed (0 = the last call worked). Set only by real calls: nothing polls. */
    @Volatile private var downAt = 0L

    /** True when the last bridge call failed within the past 10 minutes. */
    fun downRecently(): Boolean = downAt != 0L && System.currentTimeMillis() - downAt < 10 * 60_000

    private fun markUp() { downAt = 0L }
    private fun markDown() { downAt = System.currentTimeMillis() }

    /** Whether the bridge is connected to Google Messages: true, false, or null when it can't be reached. One request, no retries. */
    fun health(context: Context): Boolean? {
        val base = Prefs(context).bridgeUrl ?: return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
            }
            if (conn.responseCode !in 200..299) return null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optBoolean("connected", false)
                .also { if (it) markUp() else markDown() }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    enum class Link { Connected, Reconnecting, NeedsRepair }

    /** The bridge's own view of its link, for Settings: null when it can't be reached. One request. */
    fun link(context: Context): Link? {
        val base = Prefs(context).bridgeUrl ?: return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
            }
            if (conn.responseCode !in 200..299) return null
            val o = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            when {
                o.optBoolean("connected", false) -> Link.Connected.also { markUp() }
                o.optBoolean("needs_repair", false) -> Link.NeedsRepair.also { markDown() }
                else -> Link.Reconnecting.also { markDown() }
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** A text received through the bridge (RCS or SMS on the phone's Google Messages account). */
    data class Inbound(
        val from: String,
        val text: String,
        val time: Long,
        val unread: Boolean,
        val id: String = "",
        /** The sender's name in Google Messages, for when there's no number. */
        val fromName: String = "",
        /** MIME type of a photo, video or file in the message ("image/png"), or "" for text only. */
        val media: String = "",
    ) {
        /** Who sent it: the number, or the name when there's no number. */
        val sender: String get() = from.ifBlank { fromName }
    }

    /**
     * The photo (or other media) in message [messageId], fetched through the bridge, or null. The bridge
     * asks the phone for the full file if it only had a placeholder, so this can take a few seconds.
     */
    fun media(context: Context, messageId: String): ByteArray? {
        val prefs = Prefs(context)
        val base = prefs.bridgeUrl ?: return null
        val token = prefs.bridgeToken ?: return null
        var conn: HttpURLConnection? = null
        return try {
            val q = java.net.URLEncoder.encode(messageId, "UTF-8")
            conn = (URL("$base/media?message=$q").openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 50_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode !in 200..299) { Log.w(TAG, "bridge media answered ${conn.responseCode}"); return null }
            conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            Log.w(TAG, "bridge media unreachable: ${e.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** True when the bridge address and token are saved, so there is something to ask. */
    fun configured(context: Context): Boolean {
        val prefs = Prefs(context)
        return !prefs.bridgeUrl.isNullOrBlank() && !prefs.bridgeToken.isNullOrBlank()
    }

    /**
     * Recent received texts from the bridge, newest first, or null when it can't be reached.
     * Only fetched when a tool asks, so it costs nothing in the background.
     */
    fun inbound(context: Context, limit: Int): List<Inbound>? {
        val prefs = Prefs(context)
        val base = prefs.bridgeUrl ?: return null
        val token = prefs.bridgeToken ?: return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$base/inbound?limit=$limit").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $token")
            }
            if (conn.responseCode !in 200..299) { markDown(); return null }
            markUp()
            val arr = JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Inbound(
                    o.optString("from"), o.optString("text"), o.optLong("time"), o.optBoolean("unread", false),
                    id = o.optString("id"), fromName = o.optString("from_name"), media = o.optString("media"),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "bridge inbound unreachable: ${e.javaClass.simpleName}")
            markDown()
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** True when the bridge is set up and [subId] has a line number to pick the SIM by. */
    fun usable(context: Context, subId: Int): Boolean {
        val prefs = Prefs(context)
        return !prefs.bridgeUrl.isNullOrBlank() && !prefs.bridgeToken.isNullOrBlank() && lineNumber(context, subId) != null
    }

    /** The number of the line [subId] (or the phone's default texting line when -1). */
    fun lineNumber(context: Context, subId: Int): String? {
        val lines = Lines.list(context)
        val want = if (subId >= 0) subId else android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
        return lines.firstOrNull { it.subId == want }?.number
    }

    /** Sends a text. Returns null on success, or a short reason to fall back on (SMS). */
    fun sendText(context: Context, subId: Int, to: String, text: String): String? =
        post(context, "/send", subId, JSONObject().put("to", to).put("text", text))

    /** Sends a JPEG photo with an optional caption. Returns null on success, or a reason. */
    fun sendPhoto(context: Context, subId: Int, to: String, jpeg: ByteArray): String? =
        post(context, "/send-photo", subId, JSONObject().put("to", to).put("jpeg_base64", Base64.encodeToString(jpeg, Base64.NO_WRAP)))

    private fun post(context: Context, path: String, subId: Int, body: JSONObject): String? {
        val prefs = Prefs(context)
        val base = prefs.bridgeUrl ?: return "bridge not set up"
        val token = prefs.bridgeToken ?: return "bridge token missing"
        val line = lineNumber(context, subId) ?: return "line number unknown"
        body.put("sim", line)
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 60_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code in 200..299) { markUp(); null } else { markDown(); "bridge answered $code".also { Log.w(TAG, it) } }
        } catch (e: Exception) {
            Log.w(TAG, "bridge unreachable: ${e.javaClass.simpleName}")
            markDown()
            "bridge unreachable"
        } finally {
            conn?.disconnect()
        }
    }
}
