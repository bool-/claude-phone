package lol.fucking.phone.tools

import android.Manifest
import android.content.Context
import android.provider.CallLog.Calls
import org.json.JSONObject

/**
 * Who the user has been in touch with lately, so "text Jamie" means the Jamie they actually talk to
 * (Gemini does the same). Two local sources, read only when a name lookup needs a tie-break:
 *  - numbers Claude Phone texted, sent photos to, or called (bridge texts never reach the SMS
 *    provider, so they're only known here);
 *  - the phone's call log for the last 30 days.
 */
internal object RecentPeople {
    private const val PREFS = "recent_people"
    private const val KEY = "last_contacted"
    private const val MAX = 100
    const val WINDOW_MS = 30L * 24 * 60 * 60 * 1000

    /** Records that the user just texted, sent a photo to, or called [number]. */
    fun note(context: Context, number: String) {
        val key = numberKey(number).ifEmpty { return }
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val map = JSONObject(prefs.getString(KEY, null) ?: "{}")
            map.put(key, System.currentTimeMillis())
            // Keep the newest MAX entries.
            if (map.length() > MAX) {
                val keep = map.keys().asSequence().toList().sortedByDescending { map.optLong(it) }.take(MAX).toSet()
                map.keys().asSequence().toList().filter { it !in keep }.forEach { map.remove(it) }
            }
            prefs.edit().putString(KEY, map.toString()).apply()
        }
    }

    /** numberKey -> last contact time (ms), within the last 30 days. */
    fun lastContacted(context: Context): Map<String, Long> {
        val since = System.currentTimeMillis() - WINDOW_MS
        val out = HashMap<String, Long>()
        fun put(n: String?, t: Long) {
            val k = numberKey(n ?: return).ifEmpty { return }
            if (t >= since && t > (out[k] ?: 0L)) out[k] = t
        }
        runCatching {
            val map = JSONObject(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: "{}")
            map.keys().forEach { put(it, map.optLong(it)) }
        }
        if (context.hasPermission(Manifest.permission.READ_CALL_LOG)) {
            runCatching {
                context.contentResolver.query(
                    Calls.CONTENT_URI, arrayOf(Calls.NUMBER, Calls.DATE),
                    "${Calls.DATE} >= ?", arrayOf(since.toString()), "${Calls.DATE} DESC",
                )?.use { c ->
                    var n = 0
                    while (n++ < 300 && c.moveToNext()) put(c.getString(0), c.getLong(1))
                }
            }
        }
        return out
    }
}
