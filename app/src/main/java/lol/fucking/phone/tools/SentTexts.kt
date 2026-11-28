package lol.fucking.phone.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Texts Claude Phone sent for the user in the last day, kept on the phone (private prefs) so a later
 * session can answer "the text you sent me with the address". The bridge only reads received texts
 * and the conversation carry lasts minutes, so without this Claude denied sending texts it had sent.
 */
internal object SentTexts {
    private const val PREFS = "sent_texts"
    private const val KEY = "recent"
    private const val MAX = 5
    private const val BODY_MAX = 400
    private const val WINDOW_MS = 24L * 60 * 60 * 1000

    fun note(context: Context, to: String, body: String) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val old = JSONArray(prefs.getString(KEY, null) ?: "[]")
            val next = JSONArray().put(JSONObject().put("to", to).put("body", body.take(BODY_MAX)).put("at", System.currentTimeMillis()))
            for (i in 0 until minOf(old.length(), MAX - 1)) next.put(old.get(i))
            prefs.edit().putString(KEY, next.toString()).apply()
        }
    }

    /** Prompt lines, newest first, or empty. Read once per session so the cached prefix stays stable. */
    fun promptLines(context: Context): List<String> = runCatching {
        val arr = JSONArray(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: "[]")
        val since = System.currentTimeMillis() - WINDOW_MS
        val fmt = SimpleDateFormat("EEE h:mm a", Locale.US)
        (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optLong("at") >= since }
            .map { "${fmt.format(Date(it.optLong("at")))} to ${it.optString("to")}: \"${it.optString("body")}\"" }
    }.getOrDefault(emptyList())
}
