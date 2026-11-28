package lol.fucking.phone.shell

import android.app.IActivityController
import android.content.Intent
import android.os.SystemClock
import android.util.Log

/**
 * Vetoes the launch of Gemini's voice overlay (FloatyActivity) right after one of our hotword
 * triggers, so it never draws. Runs in the shell process only (uid 2000 holds SET_ACTIVITY_WATCHER).
 *
 * It is an [IActivityController] set with `IActivityManager.setActivityController(controller, false)`
 * while the hotword watch is armed. Only one controller exists system-wide. The system calls it
 * synchronously for every activity start under the window-manager lock, so every callback is a few
 * field reads and returns: no locks, no binder calls.
 *
 * The veto is open only from a trigger until [VETO_WINDOW_MS] later, and is closed early when our own
 * takeover launch failed or Google rejected the hotword, so the user is never left with no assistant.
 */
internal class GeminiVeto {

    /** Uptime until which Gemini's overlay is refused; 0 = let it through. */
    @Volatile private var vetoUntil = 0L
    /** Uptime of the trigger the open window belongs to. */
    @Volatile private var triggerAt = -1L

    @Volatile var armed = false
        private set
    @Volatile var blocked = 0
        private set
    @Volatile var allowed = 0
        private set
    @Volatile private var lastBlockedAfterMs = -1L
    @Volatile var lastError: String? = null
        private set

    /**
     * Called (with the trigger's uptime) each time Gemini's overlay is refused. Runs on the system's
     * activity-start path under the window-manager lock, so it must only hand work to an executor.
     */
    @Volatile var onBlocked: ((trigger: Long) -> Unit)? = null

    private val controller = Controller()

    /** Sets (or re-sets) our controller. Returns false when the system refused it. */
    fun arm(): Boolean = try {
        setController(controller)
        if (!armed) Log.i(TAG, "activity controller set; Gemini's overlay is vetoed after our triggers")
        armed = true
        lastError = null
        true
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        lastError = "${cause.javaClass.simpleName}: ${cause.message.orEmpty().take(160)}"
        Log.w(TAG, "setActivityController failed, falling back to removing Gemini's task: $lastError")
        armed = false
        false
    }

    fun disarm() {
        vetoUntil = 0L
        if (!armed) return
        armed = false
        try {
            setController(null)
            Log.i(TAG, "activity controller cleared")
        } catch (t: Throwable) {
            Log.w(TAG, "clearing the activity controller failed: ${t.javaClass.simpleName}")
        }
    }

    /** A trigger launched (or is launching) the takeover: refuse Gemini's overlay for a while. */
    fun open(trigger: Long) {
        triggerAt = trigger
        vetoUntil = trigger + VETO_WINDOW_MS
    }

    /** Detection came late: keep refusing for at least [LATE_WINDOW_MS] more. */
    fun extend(trigger: Long, now: Long) {
        if (triggerAt != trigger) return
        val until = now + LATE_WINDOW_MS
        if (until > vetoUntil) vetoUntil = until
    }

    /** Our launch failed or the hotword was rejected: let Gemini answer. */
    fun close(trigger: Long, why: String) {
        if (triggerAt != trigger || vetoUntil == 0L) return
        vetoUntil = 0L
        if (DEBUG) Log.d(TAG, "veto closed for trigger $trigger: $why")
    }

    fun summary(now: Long): String = buildString {
        append(if (armed) "armed" else "off")
        append(" blocked=").append(blocked)
        if (allowed > 0) append(" allowed=").append(allowed)
        if (lastBlockedAfterMs >= 0) append(" lastBlocked=+").append(lastBlockedAfterMs).append("ms")
        if (vetoUntil > now) append(" open")
        lastError?.let { append(" error=\"").append(it).append('"') }
    }

    private fun decide(intent: Intent?, pkg: String?): Boolean {
        if (pkg != GSA_PACKAGE) return true
        val cls = intent?.component?.takeIf { it.packageName == GSA_PACKAGE }?.className ?: return true
        if (!isGeminiOverlay(cls)) return true
        val now = SystemClock.uptimeMillis()
        val after = now - triggerAt
        if (now >= vetoUntil) {
            allowed++
            if (DEBUG) Log.d(TAG, "ALLOWED $cls (no live takeover; trigger +${after}ms ago)")
            return true
        }
        blocked++
        lastBlockedAfterMs = after
        if (DEBUG) Log.d(TAG, "BLOCKED $cls +${after}ms after trigger")
        onBlocked?.invoke(triggerAt)
        return false
    }

    private inner class Controller : IActivityController.Stub() {
        override fun activityStarting(intent: Intent?, pkg: String?): Boolean =
            try { decide(intent, pkg) } catch (t: Throwable) { true }

        override fun activityResuming(pkg: String?): Boolean = true

        override fun appCrashed(
            processName: String?, pid: Int, shortMsg: String?, longMsg: String?,
            timeMillis: Long, stackTrace: String?,
        ): Boolean = true // Normal crash handling.

        override fun appEarlyNotResponding(processName: String?, pid: Int, annotation: String?): Int = 0

        override fun appNotResponding(processName: String?, pid: Int, processStats: String?): Int = 0

        override fun systemNotResponding(msg: String?): Int = -1 // Let the watchdog do its job.
    }

    companion object {
        private const val TAG = "GeminiVeto"
        const val GSA_PACKAGE = "com.google.android.googlequicksearchbox"
        /** From the trigger; Gemini's overlay starts ~0.4-0.6 s after our launch. */
        private const val VETO_WINDOW_MS = 5_000L
        private const val LATE_WINDOW_MS = 3_000L

        private val DEBUG: Boolean = runCatching { lol.fucking.phone.BuildConfig.DEBUG }.getOrDefault(false)

        /** Gemini's voice overlay, e.g. ...assistant.surfaces.voice.robin.ui.floaty.activity.FloatyActivity. */
        fun isGeminiOverlay(className: String): Boolean = ".floaty." in className

        private fun setController(controller: IActivityController?) {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
                ?: error("no activity manager")
            am.javaClass.getMethod(
                "setActivityController",
                IActivityController::class.java,
                Boolean::class.javaPrimitiveType,
            ).invoke(am, controller, false)
        }
    }
}
