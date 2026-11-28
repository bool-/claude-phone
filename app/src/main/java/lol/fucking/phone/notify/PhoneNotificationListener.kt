package lol.fucking.phone.notify

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Mirrors the notification shade into [NotificationStore] so read_notifications and
 * reply_to_notification can answer without touching the system each time. Nothing is persisted:
 * the buffer lives in memory and is rebuilt from the active notifications on every (re)connect.
 */
class PhoneNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        NotificationStore.onConnected(this, runCatching { activeNotifications }.getOrNull().orEmpty())
    }

    override fun onListenerDisconnected() {
        NotificationStore.onDisconnected(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn != null) NotificationStore.onPosted(this, sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn != null) NotificationStore.onRemoved(sbn)
    }
}

/** One notification as the tools see it. [reply] is the action that accepts typed text, if any. */
data class PhoneNotification(
    val key: String,
    val packageName: String,
    val app: String,
    /** Sender or conversation name, or the notification title. */
    val title: String?,
    val text: String?,
    /** For chat notifications: the latest messages, oldest first. */
    val messages: List<Message>,
    val conversation: String?,
    val postedAt: Long,
    val groupKey: String?,
    val isGroupSummary: Boolean,
    val silent: Boolean,
    internal val reply: Notification.Action?,
    internal val replyInput: RemoteInput?,
) {
    data class Message(val sender: String?, val text: String, val time: Long)

    val canReply: Boolean get() = reply != null && replyInput != null
}

object NotificationStore {
    private const val MAX_ENTRIES = 100
    private const val MAX_MESSAGES = 4

    private val lock = Any()
    private val entries = LinkedHashMap<String, PhoneNotification>()
    private val connected = MutableStateFlow(false)
    @Volatile private var listener: PhoneNotificationListener? = null

    val isConnected: StateFlow<Boolean> = connected

    fun component(context: Context) = ComponentName(context, PhoneNotificationListener::class.java)

    /** True when the user turned on notification access for Claude Phone. */
    fun isAccessGranted(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationListenerAccessGranted(component(context)) == true
    }.getOrDefault(false)

    /**
     * Waits for the listener to be bound, asking the system to rebind it when access is on but the
     * service isn't connected (it can drop after the process was killed). False when unavailable.
     */
    suspend fun awaitConnected(context: Context, timeoutMs: Long = 2_500): Boolean {
        if (connected.value) return true
        if (!isAccessGranted(context)) return false
        runCatching { NotificationListenerService.requestRebind(component(context)) }
        return withTimeoutOrNull(timeoutMs) { connected.first { it } } == true
    }

    /** Current notifications, newest first; refreshed from the live shade when connected. */
    fun snapshot(): List<PhoneNotification> {
        val l = listener
        if (l != null) {
            val live = runCatching { l.activeNotifications }.getOrNull()
            if (live != null) {
                val ranking = runCatching { l.currentRanking }.getOrNull()
                synchronized(lock) {
                    entries.clear()
                    live.sortedBy { it.postTime }.forEach { sbn -> parse(l, sbn, ranking)?.let { entries[it.key] = it } }
                }
            }
        }
        return synchronized(lock) { entries.values.sortedByDescending { it.postedAt } }
    }

    /** The live shade as raw notifications (for driving another app's buttons). Empty when not connected. */
    /**
     * Opens the notification's own target (its content intent), as tapping it in the shade would.
     * Call from a foreground activity: it lends its right to start activities. False if gone.
     */
    fun open(key: String, options: android.os.Bundle?): Boolean {
        val sbn = activeRaw().firstOrNull { it.key == key } ?: return false
        val pi = sbn.notification.contentIntent ?: return false
        return runCatching { pi.send(null, 0, null, null, null, null, options); true }.getOrDefault(false)
    }

    fun activeRaw(): List<StatusBarNotification> =
        listener?.let { l -> runCatching { l.activeNotifications.toList() }.getOrNull() }.orEmpty()

    /** Dismisses a notification as if swiped away (fires its delete intent). */
    fun dismiss(key: String) {
        listener?.let { l -> runCatching { l.cancelNotification(key) } }
    }

    internal fun onConnected(l: PhoneNotificationListener, active: Array<out StatusBarNotification>) {
        listener = l
        val ranking = runCatching { l.currentRanking }.getOrNull()
        synchronized(lock) {
            entries.clear()
            active.sortedBy { it.postTime }.forEach { sbn -> parse(l, sbn, ranking)?.let { entries[it.key] = it } }
        }
        connected.value = true
    }

    internal fun onDisconnected(l: PhoneNotificationListener) {
        if (listener !== l) return
        listener = null
        connected.value = false
    }

    internal fun onPosted(l: PhoneNotificationListener, sbn: StatusBarNotification) {
        val ranking = runCatching { l.currentRanking }.getOrNull()
        val entry = parse(l, sbn, ranking)
        synchronized(lock) {
            entries.remove(sbn.key)
            if (entry != null) entries[entry.key] = entry
            while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        }
    }

    internal fun onRemoved(sbn: StatusBarNotification) {
        // Dismissed or opened: the user has seen it.
        synchronized(lock) { entries.remove(sbn.key) }
    }

    private fun parse(
        context: Context,
        sbn: StatusBarNotification,
        ranking: NotificationListenerService.RankingMap?,
    ): PhoneNotification? {
        if (sbn.packageName == context.packageName) return null
        val n = sbn.notification ?: return null
        val ongoing = n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (ongoing || !sbn.isClearable) return null
        if (n.category in SKIPPED_CATEGORIES) return null
        val extras = n.extras ?: return null

        val style = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n) }.getOrNull()
        val messages = style?.messages.orEmpty().takeLast(MAX_MESSAGES).mapNotNull { m ->
            val text = m.text?.toString()?.trim()?.ifEmpty { null } ?: return@mapNotNull null
            PhoneNotification.Message(m.person?.name?.toString(), text, m.timestamp)
        }
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.ifEmpty { null }
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim()?.ifEmpty { null }
        if (title == null && text == null && messages.isEmpty()) return null

        val action = n.actions?.filter { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
            ?.let { candidates -> candidates.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY } ?: candidates.firstOrNull() }
        val input = action?.remoteInputs?.firstOrNull { it.allowFreeFormInput }

        val silent = ranking?.let { map ->
            val r = NotificationListenerService.Ranking()
            map.getRanking(sbn.key, r) && (r.importance <= NotificationManager.IMPORTANCE_LOW || r.isAmbient)
        } ?: false

        return PhoneNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            app = appLabel(context, sbn.packageName),
            title = title,
            text = text,
            messages = messages,
            conversation = style?.conversationTitle?.toString()?.trim()?.ifEmpty { null },
            postedAt = sbn.postTime,
            groupKey = sbn.groupKey,
            isGroupSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0,
            silent = silent,
            reply = action,
            replyInput = input,
        )
    }

    private val labels = HashMap<String, String>()

    private fun appLabel(context: Context, pkg: String): String = synchronized(labels) {
        labels.getOrPut(pkg) {
            runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))).toString()
            }.getOrDefault(pkg.substringAfterLast('.'))
        }
    }

    private val SKIPPED_CATEGORIES = setOf(
        Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE,
        Notification.CATEGORY_SYSTEM, Notification.CATEGORY_NAVIGATION, Notification.CATEGORY_STOPWATCH,
    )
}
