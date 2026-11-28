package lol.fucking.phone.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.ContactsContract

/**
 * Words the recognizer should favor (RecognizerIntent.EXTRA_BIASING_STRINGS): the user's contact
 * names, favorites first, plus the command words that start most requests. Read on a background
 * thread when a Listener is made, kept in memory for [REFRESH_MS], never written anywhere.
 */
internal object ContactNames {
    private const val MAX_NAMES = 200
    private const val REFRESH_MS = 10 * 60_000L
    private val COMMANDS = listOf("call", "text", "message", "remind me", "set a timer", "play")

    @Volatile private var names: ArrayList<String>? = null
    @Volatile private var loadedAt = 0L
    @Volatile private var loading = false

    fun cached(): ArrayList<String>? = names

    fun prefetch(context: Context) {
        val fresh = names != null && SystemClock.elapsedRealtime() - loadedAt < REFRESH_MS
        if (fresh || loading) return
        loading = true
        val app = context.applicationContext
        Thread({
            try {
                read(app)?.let {
                    names = it
                    loadedAt = SystemClock.elapsedRealtime()
                }
            } finally {
                loading = false
            }
        }, "contact-names").apply { isDaemon = true }.start()
    }

    private fun read(context: Context): ArrayList<String>? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val out = LinkedHashSet<String>()
        runCatching {
            context.contentResolver.query(
                ContactsContract.Contacts.CONTENT_URI,
                arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
                "${ContactsContract.Contacts.HAS_PHONE_NUMBER} = 1",
                null,
                "${ContactsContract.Contacts.STARRED} DESC, ${ContactsContract.Contacts.LAST_TIME_CONTACTED} DESC",
            )?.use { c ->
                while (out.size < MAX_NAMES && c.moveToNext()) {
                    c.getString(0)?.trim()?.takeIf { it.length in 2..40 }?.let { out.add(it) }
                }
            }
        }
        if (out.isEmpty()) return null
        return ArrayList(COMMANDS + out)
    }
}
