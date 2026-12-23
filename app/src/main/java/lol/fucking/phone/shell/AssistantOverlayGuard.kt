package lol.fucking.phone.shell

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Fallback for [GeminiVeto] (used only when the system refused our activity controller): for a short
 * window after a trigger, polls the running tasks every [POLL_MS] and removes the task of Gemini's
 * voice overlay (`am stack remove` measured: instant, no error), then brings our takeover back to the
 * front if its session is still live. Never runs outside a window and never touches another package.
 *
 * All window state is confined to the guard's single thread; the public methods only post to it, so
 * callers may hold their own locks.
 */
internal class AssistantOverlayGuard(
    private val context: () -> Context?,
    /** Runs a fixed `am` argv; true on success. */
    private val am: (List<String>) -> Boolean,
) {
    private val exec: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "shell-guard").apply { isDaemon = true } }

    @Volatile var summary: String? = null
        private set

    private var window: Window? = null

    private class Window(
        val triggerAt: Long,
        var deadline: Long,
        val takeover: ComponentName,
        val live: () -> Boolean,
    ) {
        val baseline = HashSet<Int>()
        val removed = LinkedHashSet<Int>()
        var poll: ScheduledFuture<*>? = null
        var end: ScheduledFuture<*>? = null
        var seenAfter = -1L
        var removedAfter = -1L
        var via: String? = null
        var front: String? = null
        var failure: String? = null
    }

    fun begin(triggerAt: Long, takeover: ComponentName, live: () -> Boolean) = post {
        close("superseded")
        val w = Window(triggerAt, triggerAt + WINDOW_MS, takeover, live)
        window = w
        // Overlay tasks already alive (hidden) before this trigger are only removed if they come back.
        tasks()?.forEach { if (isOverlayTask(it)) w.baseline += it.taskId }
        w.poll = exec.scheduleWithFixedDelay({ scan(w) }, 0, POLL_MS, TimeUnit.MILLISECONDS)
        scheduleEnd(w)
        if (DEBUG) Log.d(TAG, "watching for Gemini's overlay for ${WINDOW_MS}ms (poll ${POLL_MS}ms)")
    }

    /** Detection came late: Gemini opens after it, so keep watching a little longer. */
    fun extend(triggerAt: Long, now: Long) = post {
        val w = window?.takeIf { it.triggerAt == triggerAt } ?: return@post
        val until = now + LATE_WINDOW_MS
        if (until <= w.deadline) return@post
        w.deadline = until
        w.end?.cancel(false)
        scheduleEnd(w)
    }

    fun end(triggerAt: Long, reason: String) = post {
        if (window?.triggerAt == triggerAt) close(reason)
    }

    /** One immediate check; a no-op outside a post-trigger window. */
    fun scanNow() = post { window?.let { scan(it) } }

    fun shutdown() {
        runCatching { exec.submit { close("shutdown") }.get(500, TimeUnit.MILLISECONDS) }
        exec.shutdownNow()
    }

    // ---- Guard thread ----

    private fun scheduleEnd(w: Window) {
        val delay = (w.deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)
        w.end = exec.schedule({ if (window === w) close("window over") }, delay, TimeUnit.MILLISECONDS)
    }

    private fun scan(w: Window) {
        if (window !== w) return
        val list = tasks() ?: return
        var removedAny = false
        for ((index, t) in list.withIndex()) {
            if (t.taskId in w.removed || !isOverlayTask(t)) continue
            // A hidden overlay left from before the trigger stays unless it is shown again.
            if (t.taskId in w.baseline && !t.isVisible && index != 0) continue
            val after = SystemClock.uptimeMillis() - w.triggerAt
            if (w.seenAfter < 0) w.seenAfter = after
            if (DEBUG) Log.d(TAG, "Gemini overlay task #${t.taskId} (${t.topActivity?.shortClassName}) seen +${after}ms after trigger")
            val via = removeTask(t.taskId)
            if (via == null) {
                w.failure = "remove #${t.taskId} failed"
                continue
            }
            w.removed += t.taskId
            removedAny = true
            val done = SystemClock.uptimeMillis() - w.triggerAt
            if (w.removedAfter < 0) {
                w.removedAfter = done
                w.via = via
            }
            if (DEBUG) Log.d(TAG, "removed Gemini task #${t.taskId} via $via +${done}ms after trigger")
        }
        if (removedAny) refocus(w)
    }

    private fun refocus(w: Window) {
        if (!w.live()) {
            w.front = "session over"
            if (DEBUG) Log.d(TAG, "takeover session is over; not bringing it back")
            return
        }
        val list = tasks() ?: return
        val ours = list.firstOrNull { isOurs(it, w.takeover) }
        if (ours == null) {
            w.front = "card gone"
            if (DEBUG) Log.d(TAG, "takeover card is gone; not recreating it")
            return
        }
        if (list.first().taskId == ours.taskId) {
            w.front = "already front"
            return
        }
        val via = when {
            moveTaskToFront(ours.taskId) -> "binder"
            am(listOf(
                AM, "start", "--user", "current",
                "-n", w.takeover.flattenToString(),
                "-f", "0x" + Integer.toHexString(REFOCUS_FLAGS),
                "--es", ShellService.EXTRA_HOTWORD, ShellService.HOTWORD_REFOCUS,
                "--el", ShellService.EXTRA_UPTIME, w.triggerAt.toString(),
            )) -> "am"
            else -> null
        }
        w.front = via ?: "failed"
        if (DEBUG) Log.d(TAG, "takeover task #${ours.taskId} to front: ${w.front}")
    }

    private fun close(reason: String) {
        val w = window ?: return
        window = null
        w.poll?.cancel(false)
        w.end?.cancel(false)
        val s = buildString {
            append("fallback")
            if (w.removed.isEmpty()) append(" none") else {
                append(" seen=+").append(w.seenAfter).append("ms")
                append(" removed=+").append(w.removedAfter).append("ms")
                append(" via=").append(w.via)
                w.front?.let { append(" front=").append(it) }
            }
            w.failure?.let { append(" error=\"").append(it).append('"') }
        }
        summary = s
        if (DEBUG) Log.d(TAG, "window closed ($reason): $s")
    }

    private fun post(block: () -> Unit) {
        runCatching { exec.execute { runCatching(block).onFailure { Log.w(TAG, "guard: ${it.javaClass.simpleName}: ${it.message}") } } }
    }

    // ---- Tasks ----

    /** Running tasks, top first. The public API sees every task for a caller with REAL_GET_TASKS. */
    @Suppress("DEPRECATION")
    private fun tasks(): List<ActivityManager.RunningTaskInfo>? {
        val viaContext = runCatching {
            context()?.getSystemService(ActivityManager::class.java)?.getRunningTasks(MAX_TASKS)
        }.getOrNull()
        if (viaContext != null) return viaContext
        return runCatching {
            val svc = atm() ?: return null
            val m = svc.javaClass.methods.first { it.name == "getTasks" && it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType || p == Boolean::class.javaPrimitiveType } }
            var firstInt = true
            val args = m.parameterTypes.map<Class<*>, Any> { p ->
                if (p == Boolean::class.javaPrimitiveType) false
                else if (firstInt) { firstInt = false; MAX_TASKS } else -1 // INVALID_DISPLAY = every display.
            }
            (m.invoke(svc, *args.toTypedArray()) as? List<*>)?.filterIsInstance<ActivityManager.RunningTaskInfo>()
        }.getOrNull()
    }

    private fun removeTask(taskId: Int): String? {
        val ok = runCatching {
            val svc = atm() ?: return@runCatching false
            svc.javaClass.getMethod("removeTask", Int::class.javaPrimitiveType).invoke(svc, taskId) as? Boolean == true
        }.getOrDefault(false)
        if (ok) return "binder"
        if (taskId < 0) return null
        return if (am(listOf(AM, "stack", "remove", taskId.toString()))) "am" else null
    }

    private fun moveTaskToFront(taskId: Int): Boolean = runCatching {
        val svc = atm() ?: return false
        val m = svc.javaClass.methods.firstOrNull { it.name == "moveTaskToFront" && it.parameterTypes.size == 5 }
            ?: return false
        m.invoke(svc, null, SHELL_PACKAGE, taskId, 0, null)
        true
    }.getOrDefault(false)

    private var atmCache: Any? = null

    private fun atm(): Any? {
        atmCache?.let { return it }
        return runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "activity_task") as IBinder
            Class.forName("android.app.IActivityTaskManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull().also { atmCache = it }
    }

    companion object {
        private const val TAG = "OverlayGuard"
        private const val AM = "/system/bin/am"
        private const val SHELL_PACKAGE = "com.android.shell"
        private const val WINDOW_MS = 2_500L
        private const val LATE_WINDOW_MS = 1_500L
        private const val POLL_MS = 100L
        private const val MAX_TASKS = 8

        private const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
        private const val FLAG_ACTIVITY_SINGLE_TOP = 0x20000000
        private const val FLAG_ACTIVITY_REORDER_TO_FRONT = 0x00020000
        private const val FLAG_ACTIVITY_NO_USER_ACTION = 0x00040000
        private const val FLAG_ACTIVITY_NO_ANIMATION = 0x00010000
        private const val REFOCUS_FLAGS = FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP or
            FLAG_ACTIVITY_REORDER_TO_FRONT or FLAG_ACTIVITY_NO_USER_ACTION or FLAG_ACTIVITY_NO_ANIMATION

        private val DEBUG: Boolean = runCatching { lol.fucking.phone.BuildConfig.DEBUG }.getOrDefault(false)

        /** Gemini's overlay task: Google's app at the base (and top), with the voice overlay in it. */
        fun isOverlayTask(t: ActivityManager.RunningTaskInfo): Boolean {
            val base = t.baseActivity ?: return false
            if (base.packageName != GeminiVeto.GSA_PACKAGE) return false
            val top = t.topActivity
            if (top != null && top.packageName != GeminiVeto.GSA_PACKAGE) return false
            return listOfNotNull(base, top).any { GeminiVeto.isGeminiOverlay(it.className) }
        }

        /** The card, whether the system reports it under its own name or the shell-only alias it was opened by. */
        private fun isOurs(t: ActivityManager.RunningTaskInfo, takeover: ComponentName): Boolean {
            val card = ComponentName.unflattenFromString(ShellBridge.TAKEOVER_COMPONENT)
            return listOfNotNull(t.topActivity, t.baseActivity).any { it == takeover || it == card }
        }
    }
}
