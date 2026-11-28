package lol.fucking.phone.tools

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.delay
import lol.fucking.phone.notify.NotificationStore

/**
 * Google Clock's timers, read and driven through its ongoing notification. Android has no API to cancel
 * or query a running Clock timer, but Clock posts one notification whose MetricStyle metrics hold one
 * entry per timer (label + countdown end), with buttons we can press as the notification listener:
 *  - one timer running: Pause, Add 1 min; paused: Resume, Reset
 *  - several timers: a single "Reset both/all timers"
 * There's no per-timer button with several, so changing one of them resets all and restarts the others
 * with their exact time left and label. Nothing runs between requests.
 */
internal object ClockTimers {
    private const val TAG = "ClockTimers"
    private const val DESK_CLOCK = "com.google.android.deskclock"
    private val PAUSED_LABEL = Regex("""\bpaused\b""", RegexOption.IGNORE_CASE)

    data class Timer(
        val index: Int,
        val label: String?,
        /** Milliseconds left, or null when Clock doesn't say. */
        val remainingMs: Long?,
        val running: Boolean,
    )

    private data class Shade(val sbn: StatusBarNotification, val timers: List<Timer>, val actions: List<String>)

    private fun shade(): Shade? {
        val sbn = NotificationStore.activeRaw().firstOrNull { it.packageName == DESK_CLOCK && isTimer(it) } ?: return null
        val n = sbn.notification
        val actions = n.actions.orEmpty().mapNotNull { it.title?.toString() }
        @Suppress("DEPRECATION")
        val metrics = (n.extras.get("android.metrics") as? ArrayList<*>)?.filterIsInstance<Bundle>().orEmpty()
        val single = metrics.size <= 1
        val timers = metrics.mapIndexed { i, m ->
            // While paused Clock swaps the timer's name for a status ("Timer paused"): that's state, not a label.
            val rawLabel = m.getString("label")?.trim()?.ifEmpty { null }
            val pausedLabel = rawLabel != null && PAUSED_LABEL.containsMatchIn(rawLabel)
            val label = rawLabel?.takeUnless { pausedLabel || it.equals("Timer", true) }
            @Suppress("DEPRECATION")
            val value = m.get("value") as? Bundle
            var remaining: Long? = null
            var running = false
            if (value != null) {
                val zero = value.getLong("zeroElapsedRealtime", 0L)
                if (zero > 0L) {
                    remaining = (zero - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    running = true
                }
                if (remaining == null) {
                    remaining = listOf("pausedDuration", "duration", "remaining", "value")
                        .firstNotNullOfOrNull { k -> value.getLong(k, -1L).takeIf { it >= 0 } }
                    Log.d(TAG, "paused timer value keys=${value.keySet()}")
                }
            }
            // With one timer the buttons are the truth: Pause means it's counting down.
            if (single && actions.isNotEmpty()) running = actions.any { it.equals("Pause", true) }
            if (pausedLabel) running = false
            Timer(i, label, remaining, running)
        }
        return Shade(sbn, timers, actions)
    }

    private fun isTimer(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification
        if (n.channelId?.contains("timer", ignoreCase = true) == true) return true
        return n.actions.orEmpty().any { it.title?.toString()?.contains("timer", ignoreCase = true) == true }
    }

    fun list(): List<Timer> = shade()?.timers.orEmpty()

    private fun press(sbn: StatusBarNotification, match: (String) -> Boolean): Boolean {
        val action = sbn.notification.actions.orEmpty().firstOrNull { a -> a.title?.toString()?.let(match) == true }
            ?: return false
        return runCatching { action.actionIntent.send(); true }
            .onFailure { Log.w(TAG, "press ${action.title} failed: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    private val RESET = Regex("reset|delete|cancel|dismiss", RegexOption.IGNORE_CASE)

    /** Resets every timer. True when Clock's timer notification is gone. */
    suspend fun cancelAll(): Boolean {
        var s = shade() ?: return true
        if (!press(s.sbn) { RESET.containsMatchIn(it) }) {
            // A single running timer only offers Pause; the paused one gets Reset.
            if (!press(s.sbn) { it.equals("Pause", true) }) return false
            for (i in 0 until 20) {
                delay(100)
                s = shade() ?: return true
                if (s.actions.any { RESET.containsMatchIn(it) }) break
            }
            if (!press(s.sbn) { RESET.containsMatchIn(it) }) return false
        }
        repeat(20) {
            delay(100)
            if (shade() == null) return true
        }
        return shade() == null
    }

    /**
     * Replaces the timers: [keep] are restarted with [newRemainingMs] (or their current time left).
     * Used to cancel or change one timer when Clock only offers "reset all".
     */
    suspend fun rebuild(context: Context, keep: List<Pair<Timer, Long>>): Boolean {
        if (!cancelAll()) return false
        keep.forEach { (t, ms) ->
            val seconds = ((ms + 500) / 1000).toInt().coerceIn(1, 86400)
            val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                .setPackage(DESK_CLOCK)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            t.label?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            runCatching { context.startActivity(intent) }.onFailure { return false }
            delay(300)
        }
        return true
    }

    /** Only works with a single timer (that's when Clock shows these buttons). */
    fun addMinute(): Boolean = shade()?.let { s -> press(s.sbn) { it.contains("1 min", true) || it.contains("+1", true) } } ?: false
    fun pause(): Boolean = shade()?.let { s -> press(s.sbn) { it.equals("Pause", true) } } ?: false
    fun resume(): Boolean = shade()?.let { s -> press(s.sbn) { it.equals("Resume", true) || it.equals("Start", true) } } ?: false
}
