package lol.fucking.phone.shell

import android.content.ComponentName
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import android.os.Process as OsProcess

/**
 * Shizuku UserService: runs in its own process as the shell user (uid 2000), in daemon mode so the
 * watch outlives the app process. Every operation is fixed; arguments are validated and passed to
 * subprocesses as single argv entries, never through a shell.
 *
 * Trigger flow (CONTRACT.md): KEYPHRASE_TRIGGER launches the takeover with `hotword=trigger`;
 * DETECTED delivers `hotword=detected`; REJECTED, any failure or 2.5 s without a result delivers
 * `hotword=rejected`.
 *
 * Gemini's own overlay (FloatyActivity in Google's app) starts ~0.5 s after the trigger. While the
 * watch is armed an activity controller ([GeminiVeto]) refuses that launch for 5 s after each of our
 * triggers, so it never draws. If the system refuses the controller, [AssistantOverlayGuard] removes
 * the overlay's task during a 2.5 s window instead. (`cmd voiceinteraction hide` needs
 * ACCESS_VOICE_INTERACTION_SERVICE, which shell lacks: it never worked.)
 *
 * Only the trigger (and a DETECTED whose trigger was missed) uses `am start`, always on the takeover's
 * shell-only entry (an alias guarded by android.permission.DUMP): the public one ignores these extras. Results for a running
 * session go out as a package-scoped, registered-receivers-only broadcast that the live takeover
 * activity listens for (guarded by android.permission.DUMP, which shell holds and apps can't get),
 * so a late result can never recreate a card the user already dismissed.
 *
 * One-breath capture: the trigger (and a DETECTED whose trigger was missed) also starts a short
 * microphone capture ([TriggerAudioCapture]) before the takeover is launched, so the words said in the
 * same breath as "Hey Google" survive until the app's recognizer exists. It is discarded on REJECTED
 * or timeout, stops when the app closes the stream or calls stopTriggerAudio, and never runs past
 * 12 s after the trigger.
 */
class ShellService() : IShellService.Stub() {

    private var context: Context? = null

    @Keep
    constructor(context: Context) : this() {
        this.context = context
    }

    private val lock = Any()
    private val launcher: ExecutorService = Executors.newSingleThreadExecutor(named("shell-launch"))
    private val timers: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(named("shell-timer"))
    private val assistLock = Any()

    private var watcher: StatsdHotwordWatcher? = null
    private var takeover: ComponentName? = null
    private var session: Session? = null
    private val triggerAudio = TriggerAudioCapture { context }
    private val veto = GeminiVeto().also { it.onBlocked = ::scheduleHotwordRearm }

    /** Trigger whose re-arm is already scheduled, so repeated vetoes for one trigger re-arm once. */
    @Volatile private var rearmScheduledFor = -1L

    /**
     * With its overlay refused, Google's voice session never ends on its own: it keeps the audio in
     * assistant-conversation mode and leaves the DSP hotword disarmed for ~60 s. Measured on the
     * Pixel 10: `cmd voiceinteraction restart-detection` (allowed for the shell user) re-arms it at
     * once. Called from the activity-controller callback, so it only schedules.
     */
    private fun scheduleHotwordRearm(trigger: Long) {
        if (rearmScheduledFor == trigger) return
        rearmScheduledFor = trigger
        timers.schedule(Runnable { rearmWhenUtteranceDone(trigger) }, HOTWORD_REARM_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    /**
     * Re-arming while the user is still speaking makes the DSP fire again on their own voice and the
     * new trigger cuts their sentence off (measured: a second trigger 3.6 s in, "superseded"). So wait
     * until the one-breath capture of the first utterance has ended, capped so the hotword never stays
     * disarmed for long.
     */
    private fun rearmWhenUtteranceDone(trigger: Long) {
        val waited = SystemClock.uptimeMillis() - trigger
        if (rearmScheduledFor != trigger) return // a newer trigger owns the re-arm now
        if (triggerAudio.active && waited < HOTWORD_REARM_MAX_WAIT_MS) {
            timers.schedule(Runnable { rearmWhenUtteranceDone(trigger) }, HOTWORD_REARM_POLL_MS, TimeUnit.MILLISECONDS)
            return
        }
        // Note: stopLocalVoiceInteraction (no permission needed) does end Google's session, but measured
        // on the Pixel it then leaves Google's assistant-conversation audio mode held indefinitely
        // (no 60 s timeout any more). The role toggle is the only thing that reliably frees it.
        if (endGoogleSession()) {
            SystemClock.sleep(SESSION_RELEASE_WAIT_MS)
            val held = googleHoldsAudioMode()
            if (held) Log.w(TAG, "role toggle done but the assistant audio mode is still held")
            else if (BuildConfigCompat.debug) Log.d(TAG, "ended Google's orphaned session with a role toggle +${waited}ms after the trigger")
            return
        }
        // Fallback: at least re-arm the hotword (Google keeps the audio mode until its session times out).
        val r = exec(listOf(CMD, "voiceinteraction", "restart-detection"), LAUNCH_TIMEOUT_MS)
        if (r.exit == 0) {
            if (BuildConfigCompat.debug) Log.d(TAG, "re-armed Google's hotword +${waited}ms after the trigger")
        } else {
            Log.w(TAG, "restart-detection failed: exit=${r.exit} ${r.output.take(160)}")
        }
    }

    /**
     * Ends Google's orphaned voice session properly by removing Google's app from the assistant role
     * and giving it straight back: the system tears the session down (releasing the assistant
     * conversation audio mode it holds) and rebinds the voice interaction service, which re-arms the
     * hotword. Measured on the Pixel 10: mode 7 -> 0 within ~2 s, hotword armed again ~3 s later.
     * Only runs when Google is the current assistant, and always makes sure Google ends up holding the
     * role again. Returns false (caller falls back) if anything about that isn't true.
     */
    private fun endGoogleSession(): Boolean {
        if (assistantRoleHolder() != GSA_PACKAGE) return false
        // The role change rewrites the "assistant" secure setting back to Google's service. If the
        // side key had been pointed at our takeover screen, put that back afterwards.
        val sideKey = readAssistSetting()?.takeIf { it.startsWith("$APP_PACKAGE/") }
        exec(listOf(CMD, "role", "remove-role-holder", ASSISTANT_ROLE, GSA_PACKAGE), SETTINGS_TIMEOUT_MS)
        repeat(3) { attempt ->
            exec(listOf(CMD, "role", "add-role-holder", ASSISTANT_ROLE, GSA_PACKAGE), SETTINGS_TIMEOUT_MS)
            if (assistantRoleHolder() == GSA_PACKAGE) {
                if (sideKey != null && readAssistSetting() != sideKey) {
                    exec(listOf(SETTINGS, "put", "secure", KEY_ASSISTANT, sideKey), SETTINGS_TIMEOUT_MS)
                    if (BuildConfigCompat.debug) Log.d(TAG, "restored the side key to $sideKey after the role toggle")
                }
                return true
            }
            Log.w(TAG, "Google not back as assistant after attempt ${attempt + 1}; retrying")
            SystemClock.sleep(300)
        }
        Log.e(TAG, "could not give the assistant role back to Google")
        return false
    }

    /**
     * True while the system audio mode is the assistant-conversation mode (7) that Google's orphaned
     * session holds. Asks IAudioService.getMode() directly: parsing `dumpsys audio` doesn't work here
     * (its output overflows the pipe before exec() reads it, so the dump times out empty). We are
     * the only other app involved and never set that mode, so mode 7 here means Google's session.
     * If the mode can't be read, assume it's still held so the caller falls back to the role toggle.
     */
    private fun googleHoldsAudioMode(): Boolean = try {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
            .invoke(null, "audio") as android.os.IBinder
        val audio = Class.forName("android.media.IAudioService\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
        val mode = audio.javaClass.getMethod("getMode").invoke(audio) as Int
        if (BuildConfigCompat.debug) Log.d(TAG, "audio mode now $mode")
        mode == MODE_ASSISTANT_CONVERSATION
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        Log.w(TAG, "couldn't read the audio mode: ${cause.javaClass.simpleName}")
        true
    }

    private fun assistantRoleHolder(): String? {
        val r = exec(listOf(CMD, "role", "get-role-holders", ASSISTANT_ROLE), SETTINGS_TIMEOUT_MS)
        if (r.exit != 0) return null
        return r.output.trim().split(';', ',', '\n').map { it.trim() }.firstOrNull { it.isNotEmpty() }
    }
    private val guard = AssistantOverlayGuard({ context }) { argv ->
        val r = exec(argv, LAUNCH_TIMEOUT_MS)
        r.exit == 0 && !r.output.contains("Error")
    }

    @Volatile private var lastTrigger = -1L

    /** One "Hey Google" from trigger to outcome. Guarded by [lock]. */
    private class Session(val startedAt: Long) {
        var outcome: String? = null
        var timeout: Future<*>? = null

        fun cancelAll() {
            timeout?.cancel(false)
        }
    }

    override fun destroy() {
        stopHotwordWatch()
        guard.shutdown()
        launcher.shutdownNow()
        timers.shutdownNow()
        System.exit(0)
    }

    override fun startHotwordWatch(takeoverComponent: String?) {
        val component = parseOwnComponent(takeoverComponent)
            ?: throw IllegalArgumentException("takeover component must be inside $APP_PACKAGE")
        synchronized(lock) {
            takeover = component
            // Re-set every time: idempotent, and recovers if something else replaced it.
            veto.arm()
            if (watcher == null) {
                watcher = StatsdHotwordWatcher { source, event -> onEvent(source, event) }
                    .also { it.start() }
                Log.i(TAG, "hotword watch armed for ${component.flattenToShortString()}")
            }
        }
    }

    override fun stopHotwordWatch() {
        val w = synchronized(lock) {
            session?.let {
                it.cancelAll()
                guard.end(it.startedAt, "watch stopped")
            }
            session = null
            takeover = null
            veto.disarm()
            watcher.also { watcher = null }
        }
        triggerAudio.stop("watch stopped")
        if (w != null) {
            w.stop()
            Log.i(TAG, "hotword watch disarmed")
        }
    }

    override fun isWatching(): Boolean = synchronized(lock) { watcher != null }

    /** With the veto armed there is nothing to hide; the fallback guard checks once (in its window only). */
    override fun hideAssistant() {
        guard.scanNow()
    }

    override fun setAssistSetting(component: String?): Boolean = synchronized(assistLock) {
        try {
            val flat = component?.trim().orEmpty()
            if (flat.isEmpty()) restoreAssistSetting() else pointAssistSettingAt(flat)
        } catch (t: Throwable) {
            Log.e(TAG, "assistant setting failed", t)
            false
        }
    }

    override fun lastTriggerUptime(): Long = lastTrigger

    override fun openTriggerAudio(): ParcelFileDescriptor? = try {
        triggerAudio.open()
    } catch (t: Throwable) {
        Log.w(TAG, "openTriggerAudio failed: ${t.javaClass.simpleName}")
        null
    }

    override fun stopTriggerAudio() {
        triggerAudio.stop("app done")
    }

    override fun apkPath(): String =
        runCatching { context?.applicationInfo?.sourceDir }.getOrNull().orEmpty()

    override fun diagnostics(): String {
        val w = synchronized(lock) { watcher }
        val now = SystemClock.uptimeMillis()
        return buildString {
            append("uid=").append(OsProcess.myUid())
            append(" watching=").append(w != null)
            if (w != null) {
                append(" subscribed=").append(w.subscribed)
                w.mode?.let { append(" mode=").append(it) }
                w.lastCmdExit?.let { append(" cmdExit=").append(it) }
                append(" restarts=").append(w.restarts)
                if (w.lastFrameUptime >= 0) append(" lastFrame=").append(now - w.lastFrameUptime).append("ms ago")
                w.lastError?.let { append(" lastError=\"").append(it.replace('\n', ' ')).append('"') }
            }
            if (lastTrigger >= 0) append(" lastTrigger=").append(now - lastTrigger).append("ms ago")
            triggerAudio.lastSummary?.let { append(" triggerAudio=[").append(it).append(']') }
            if (triggerAudio.active) append(" capturing")
            append(" gemini=[").append(veto.summary(now)).append(']')
            guard.summary?.let { append(" guard=[").append(it).append(']') }
        }
    }

    // ---- Trigger handling (watcher thread) ----

    private fun onEvent(source: StatsdHotwordWatcher, event: HotwordEvent) {
        val now = SystemClock.uptimeMillis()
        if (BuildConfigCompat.debug) Log.d(TAG, "atom433 $event")
        // Events from a watcher that was stopped or replaced (a worker still blocked in read()
        // when the watch was disarmed or re-armed) must never start or resolve a session.
        if (synchronized(lock) { watcher !== source }) return
        // Only Google's DSP keyphrase detector (the one measured for the contract); a software
        // detector or any other atom-433 source must not open the takeover.
        if (event.detectorType != DETECTOR_TRUSTED_DSP) {
            if (BuildConfigCompat.debug) Log.d(TAG, "ignoring atom433 from detector ${event.detectorType} uid ${event.uid}")
            return
        }
        when (event.result) {
            HotwordEvent.RESULT_KEYPHRASE_TRIGGER -> onTrigger(now)
            HotwordEvent.RESULT_DETECTED -> onDetected(now)
            else -> onRejected(event.result)
        }
    }

    private fun onTrigger(now: Long) {
        synchronized(lock) {
            val component = takeover ?: return
            // Debounce duplicate triggers, but never after a rejection: the user may be saying the
            // real "Hey Google" right after a false one.
            val rejected = session?.outcome == HOTWORD_REJECTED
            if (!rejected && lastTrigger >= 0 && now - lastTrigger < DEBOUNCE_MS) return
            lastTrigger = now
            session?.cancelAll()
            val s = Session(now)
            session = s
            // Record first: the user is already saying the request.
            triggerAudio.start(now)
            keepGeminiOut(s, component)
            launch(component, HOTWORD_TRIGGER, now, animate = true)
            s.timeout = timers.schedule(Runnable { resolve(s, HOTWORD_REJECTED) }, RESULT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun onDetected(now: Long) {
        synchronized(lock) {
            val component = takeover ?: return
            val s = session
            if (s != null && s.outcome == null) {
                resolveLocked(s, HOTWORD_DETECTED)
                // Gemini opens after detection; if detection came late, keep it out past it.
                veto.extend(s.startedAt, now)
                if (!veto.armed) guard.extend(s.startedAt, now)
                return
            }
            if (s != null && s.outcome == HOTWORD_DETECTED && now - s.startedAt < RESULT_TIMEOUT_MS) return
            // The trigger was missed or already timed out: Gemini is about to open, take over now.
            lastTrigger = now
            s?.cancelAll()
            val fresh = Session(now).apply { outcome = HOTWORD_DETECTED }
            session = fresh
            triggerAudio.start(now)
            keepGeminiOut(fresh, component)
            launch(component, HOTWORD_DETECTED, now, animate = true)
        }
    }

    private fun onRejected(result: Int) {
        synchronized(lock) {
            val s = session ?: return
            if (s.outcome != null) return
            Log.i(TAG, "hotword not confirmed (result $result)")
            resolveLocked(s, HOTWORD_REJECTED)
        }
    }

    private fun resolve(s: Session, outcome: String) {
        synchronized(lock) {
            if (session === s && s.outcome == null) resolveLocked(s, outcome)
        }
    }

    private fun resolveLocked(s: Session, outcome: String) {
        if (takeover == null) return
        s.outcome = outcome
        s.timeout?.cancel(false)
        if (outcome == HOTWORD_REJECTED) {
            // Not a real "Hey Google" (or no verdict in time): drop the recording at once.
            triggerAudio.stop("rejected")
            // No Gemini session follows a rejection; never block or remove one the user opens themselves.
            veto.close(s.startedAt, "rejected")
            guard.end(s.startedAt, "rejected")
        }
        deliverResult(s, outcome, SystemClock.uptimeMillis())
    }

    /**
     * Sends [outcome] to the live takeover only. If nobody received it (the activity is still
     * starting up after a cold launch), retries briefly while this session and outcome stand; if the
     * card was dismissed, the retries reach nobody and nothing is created.
     */
    private fun deliverResult(s: Session, outcome: String, firstAt: Long) {
        val argv = listOf(
            AM, "broadcast", "--user", "current",
            "-a", ACTION_HOTWORD_RESULT,
            "-p", APP_PACKAGE,
            "--receiver-registered-only",
            "--receiver-foreground",
            "--es", EXTRA_HOTWORD, outcome,
            "--el", EXTRA_UPTIME, s.startedAt.toString(),
        )
        launcher.execute {
            val r = exec(argv, LAUNCH_TIMEOUT_MS)
            val code = BROADCAST_RESULT.find(r.output)?.groupValues?.get(1)?.toIntOrNull()
            if (code == RESULT_DELIVERED) return@execute
            if (r.exit != 0) Log.w(TAG, "am broadcast ($outcome) failed: exit=${r.exit} ${r.output.take(200)}")
            synchronized(lock) {
                val current = session === s && s.outcome == outcome
                if (!current || SystemClock.uptimeMillis() - firstAt >= RESULT_DELIVERY_WINDOW_MS) return@execute
                runCatching {
                    timers.schedule(
                        Runnable { deliverResult(s, outcome, firstAt) },
                        RESULT_RETRY_MS, TimeUnit.MILLISECONDS,
                    )
                }
            }
        }
    }

    /** Caller holds [lock]. Opens the veto (or, without one, the fallback task-removal window) for [s]. */
    private fun keepGeminiOut(s: Session, component: ComponentName) {
        veto.open(s.startedAt)
        if (veto.armed) return
        guard.begin(s.startedAt, component) {
            synchronized(lock) { session === s && s.outcome != HOTWORD_REJECTED && takeover != null }
        }
    }

    private fun launch(component: ComponentName, hotword: String, uptime: Long, animate: Boolean) {
        val flags = if (animate) LAUNCH_FLAGS else LAUNCH_FLAGS or FLAG_ACTIVITY_NO_ANIMATION
        val argv = listOf(
            AM, "start", "--user", "current",
            "-n", component.flattenToString(),
            "-f", "0x" + Integer.toHexString(flags),
            "--es", EXTRA_HOTWORD, hotword,
            "--el", EXTRA_UPTIME, uptime.toString(),
        )
        launcher.execute {
            val r = exec(argv, LAUNCH_TIMEOUT_MS)
            if (r.exit != 0 || r.output.contains("Error")) {
                Log.e(TAG, "am start ($hotword) failed: exit=${r.exit} ${r.output.take(200)}")
                // No takeover on screen: let Gemini answer instead of leaving the user with nothing.
                veto.close(uptime, "takeover launch failed")
                guard.end(uptime, "takeover launch failed")
            }
        }
    }

    // ---- Assistant setting ----

    private fun pointAssistSettingAt(flat: String): Boolean {
        val component = parseOwnComponent(flat) ?: return false
        val current = readAssistSetting()
        if (!isOwn(current)) savePrevious(current.orEmpty())
        val target = component.flattenToString()
        val put = exec(listOf(SETTINGS, "put", "secure", KEY_ASSISTANT, target), SETTINGS_TIMEOUT_MS)
        return put.exit == 0 && readAssistSetting() == target
    }

    private fun restoreAssistSetting(): Boolean {
        val prev = loadPrevious()
        val current = readAssistSetting()
        if (prev == null && !isOwn(current)) return true // Never changed by us.
        val ok = if (prev.isNullOrEmpty() || !COMPONENT_RE.matches(prev)) {
            exec(listOf(SETTINGS, "delete", "secure", KEY_ASSISTANT), SETTINGS_TIMEOUT_MS).exit == 0
        } else {
            exec(listOf(SETTINGS, "put", "secure", KEY_ASSISTANT, prev), SETTINGS_TIMEOUT_MS).exit == 0
        }
        if (ok) runCatching { PREV_FILE.delete() }
        return ok && !isOwn(readAssistSetting())
    }

    private fun readAssistSetting(): String? {
        val r = exec(listOf(SETTINGS, "get", "secure", KEY_ASSISTANT), SETTINGS_TIMEOUT_MS)
        if (r.exit != 0) return null
        return r.output.trim().takeUnless { it.isEmpty() || it == "null" }
    }

    private fun isOwn(value: String?): Boolean =
        value != null && ComponentName.unflattenFromString(value)?.packageName == APP_PACKAGE

    /** Survives daemon restarts (reboots) so restore works even after the service was recreated. */
    private fun savePrevious(value: String) {
        runCatching {
            PREV_FILE.parentFile?.mkdirs()
            PREV_FILE.writeText(value)
        }.onFailure { Log.w(TAG, "could not save previous assistant: ${it.message}") }
    }

    private fun loadPrevious(): String? =
        runCatching { if (PREV_FILE.exists()) PREV_FILE.readText().trim() else null }.getOrNull()

    // ---- Device toggles (fixed argv, validated arguments; "" means success) ----

    override fun setWifiEnabled(on: Boolean): String =
        runToggle(listOf(Toggles.SVC, "wifi", if (on) "enable" else "disable"))

    override fun setBluetoothEnabled(on: Boolean): String =
        runToggle(listOf(Toggles.SVC, "bluetooth", if (on) "enable" else "disable"))

    override fun setAirplaneMode(on: Boolean): String =
        runToggle(listOf(CMD, "connectivity", "airplane-mode", if (on) "enable" else "disable"))

    override fun setBrightnessPercent(percent: Int): String {
        if (percent !in 0..100) return "brightness must be 0 to 100"
        val manual = runToggle(listOf(SETTINGS, "put", "system", "screen_brightness_mode", "0"))
        if (manual.isNotEmpty()) return manual
        // The slider is perceptual, so set it in its own units; the raw 0..255 setting is the fallback.
        val slider = runToggle(listOf(CMD, "display", "set-brightness", percent.toString(), "--unit", "percentage"))
        if (slider.isEmpty()) return ""
        val raw = (percent * 255 + 50) / 100
        return runToggle(listOf(SETTINGS, "put", "system", "screen_brightness", raw.toString()))
    }

    override fun setAutoBrightness(on: Boolean): String =
        runToggle(listOf(SETTINGS, "put", "system", "screen_brightness_mode", if (on) "1" else "0"))

    override fun brightnessPercent(): Float {
        val r = exec(listOf(CMD, "display", "get-brightness", "--unit", "percentage"), Toggles.TIMEOUT_MS)
        if (r.exit != 0) return -1f
        val value = r.output.trim().lineSequence().firstOrNull()?.trim()?.toFloatOrNull() ?: return -1f
        return if (value.isFinite() && value in 0f..100f) value else -1f
    }

    override fun setAutoRotate(on: Boolean): String =
        runToggle(listOf(SETTINGS, "put", "system", "accelerometer_rotation", if (on) "1" else "0"))

    override fun setLocationEnabled(on: Boolean): String =
        runToggle(listOf(CMD, "location", "set-location-enabled", if (on) "true" else "false"))

    override fun captureScreen(out: ParcelFileDescriptor?) {
        if (out == null) return
        Thread({
            try {
                val p = ProcessBuilder(listOf("/system/bin/screencap", "-p")).start()
                p.outputStream.close()
                ParcelFileDescriptor.AutoCloseOutputStream(out).use { sink ->
                    p.inputStream.use { it.copyTo(sink, 64 * 1024) }
                }
                if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly()
            } catch (e: Exception) {
                Log.w(TAG, "screencap failed: ${e.javaClass.simpleName}")
                runCatching { out.closeWithError("screencap failed") }
            }
        }, "screencap").start()
    }

    override fun allowSpotifyBackgroundStart(): String {
        val r = exec(listOf(CMD, "deviceidle", "tempwhitelist", "-d", "20000", "com.spotify.music"), 5_000L)
        return if (r.exit == 0) "" else "tempwhitelist failed"
    }

    override fun dispatchSpotifyMediaKey(play: Boolean): String {
        val dump = exec(listOf("/system/bin/dumpsys", "media_session"), 5_000L).output
        val session = Regex("""Media button session is (\S+?)/""").find(dump)?.groupValues?.get(1)
        val last = Regex("""Last MediaButtonReceiver: MBR \{.*?pkg=([\w.]+)""").find(dump)?.groupValues?.get(1)
        val target = session ?: last
        if (target != "com.spotify.music") return "not spotify"
        val r = exec(listOf(CMD, "media_session", "dispatch", if (play) "play" else "pause"), 5_000L)
        return if (r.exit == 0) "" else "dispatch failed"
    }

    override fun warmUpSpotify(): String {
        val r = exec(listOf(AM, "startservice", "-n", "com.spotify.music/.alarmlauncher.SpotifyAlarmLauncherService",
            "-a", "com.spotify.music.ACTION_ALARM_WARMUP"), 5_000L)
        return if (r.exit == 0 && !r.output.contains("Error")) "" else "warm-up failed"
    }

    override fun openClaudeVoice(): String = openVoiceShortcut(CLAUDE_PACKAGE, "quick_action_voice", "Claude")

    override fun openDuetVoice(): String = openVoiceShortcut(DUET_PACKAGE, "aibo.quick-action.converse", "Duet")

    /** Fixed package/shortcut pairs only (above): never a caller-supplied target. */
    private fun openVoiceShortcut(pkg: String, shortcutId: String, label: String): String {
        // 1. The app in front first: started from the background, its trampoline into voice is blocked.
        val launch = exec(listOf("/system/bin/monkey", "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"), 8_000L)
        if (launch.exit != 0) return "couldn't open $label"
        val deadline = android.os.SystemClock.uptimeMillis() + 3_000L
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            val top = exec(listOf("/system/bin/dumpsys", "activity", "activities"), 3_000L).output
                .lineSequence().firstOrNull { "topResumedActivity" in it || "mResumedActivity" in it }.orEmpty()
            if (pkg in top) break
            Thread.sleep(150)
        }
        Thread.sleep(300)
        // 2. The voice shortcut, as a launcher would start it (shell holds ACCESS_SHORTCUTS).
        return try {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
                .invoke(null, "launcherapps") as android.os.IBinder
            val svc = Class.forName("android.content.pm.ILauncherApps\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)!!
            val start = svc.javaClass.methods.first { it.name == "startShortcut" }
            // Android 17: (caller, callingPackage, packageName, featureId, shortcutId, sourceBounds, options, userId)
            val ok = start.invoke(svc, null, "com.android.shell", pkg, null, shortcutId, null, null, 0)
            if (ok == true) "" else "shortcut refused"
        } catch (e: Throwable) {
            Log.w(TAG, "open $label voice: ${e.javaClass.simpleName}")
            "shortcut failed"
        }
    }

    /** Brings the live card back to front, marked as a refocus so it doesn't start a new turn. */
    private fun bringCardBack(card: ComponentName) {
        exec(listOf(AM, "start", "--activity-reorder-to-front", "-n", card.flattenToShortString(),
            "--es", EXTRA_HOTWORD, HOTWORD_REFOCUS), 8_000L)
    }

    /** Runs one fixed toggle command; "" on success, else a short reason for the app. */
    private fun runToggle(argv: List<String>): String {
        val r = exec(argv, Toggles.TIMEOUT_MS)
        val out = r.output.trim()
        val failed = r.exit != 0 || Toggles.FAILURE.containsMatchIn(out)
        if (!failed) return ""
        Log.w(TAG, "${argv.drop(1).take(3).joinToString(" ")} failed: exit=${r.exit} ${out.take(160)}")
        return "exit ${r.exit}: ${out.replace('\n', ' ').take(160)}".trim()
    }

    private object Toggles {
        const val SVC = "/system/bin/svc"
        const val TIMEOUT_MS = 8_000L
        val FAILURE = Regex("(?i)\\b(error|exception|denied|unknown command|usage:)")
    }

    // ---- Subprocess helper ----

    private class Result(val exit: Int, val output: String)

    private fun exec(argv: List<String>, timeoutMs: Long): Result {
        return try {
            val p = ProcessBuilder(argv).redirectErrorStream(true).start()
            p.outputStream.close()
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly()
                return Result(-1, "timed out")
            }
            val out = p.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }
            Result(p.exitValue(), out)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Result(-1, "interrupted")
        } catch (e: Exception) {
            Result(-1, e.message.orEmpty())
        }
    }

    private object BuildConfigCompat {
        val debug: Boolean = runCatching { lol.fucking.phone.BuildConfig.DEBUG }.getOrDefault(false)
    }

    companion object {
        private const val TAG = "ShellService"
        const val APP_PACKAGE = "lol.fucking.phone"

        const val EXTRA_HOTWORD = "hotword"
        const val EXTRA_UPTIME = "hotword_uptime"
        const val HOTWORD_TRIGGER = "trigger"
        const val HOTWORD_DETECTED = "detected"
        const val HOTWORD_REJECTED = "rejected"
        /** Fallback guard only: bring the live card back to front; the activity ignores it otherwise. */
        const val HOTWORD_REFOCUS = "refocus"
        /** Broadcast for a running session's result; TakeoverActivity registers for it while alive. */
        const val ACTION_HOTWORD_RESULT = "lol.fucking.phone.HOTWORD_RESULT"
        /** The receiver sets this result code so we know the live card got it. */
        const val RESULT_DELIVERED = 1
        private val BROADCAST_RESULT = Regex("Broadcast completed: result=(-?\\d+)")
        private const val DETECTOR_TRUSTED_DSP = 1
        private const val RESULT_RETRY_MS = 250L
        private const val RESULT_DELIVERY_WINDOW_MS = 2_000L

        private const val AM = "/system/bin/am"
        private const val CLAUDE_PACKAGE = "com.anthropic.claude"
        private const val DUET_PACKAGE = "com.anthropic.aibo"
        private const val CMD = "/system/bin/cmd"
        private const val ASSISTANT_ROLE = "android.app.role.ASSISTANT"
        private const val GSA_PACKAGE = "com.google.android.googlequicksearchbox"
        /** Time for Google's session teardown to release its audio mode after stopLocalVoiceInteraction. */
        private const val SESSION_RELEASE_WAIT_MS = 1_000L
        /** AudioManager.MODE_ASSISTANT_CONVERSATION. */
        private const val MODE_ASSISTANT_CONVERSATION = 7
        /** After Gemini's overlay is refused; long enough that Google's session has started. */
        private const val HOTWORD_REARM_DELAY_MS = 1_500L
        /** Re-check the first-utterance capture this often while it's still recording. */
        private const val HOTWORD_REARM_POLL_MS = 250L
        /** Never leave Google's hotword disarmed longer than this after a trigger. */
        private const val HOTWORD_REARM_MAX_WAIT_MS = 12_000L
        private const val SETTINGS = "/system/bin/settings"
        private const val KEY_ASSISTANT = "assistant"
        private val PREV_FILE = File("/data/local/tmp/$APP_PACKAGE/assistant_before")

        private const val DEBOUNCE_MS = 1_500L
        private const val RESULT_TIMEOUT_MS = 2_500L
        private const val LAUNCH_TIMEOUT_MS = 5_000L
        private const val SETTINGS_TIMEOUT_MS = 5_000L

        private const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
        private const val FLAG_ACTIVITY_SINGLE_TOP = 0x20000000
        /** Keeps the app underneath (e.g. Maps) from treating this as user-initiated (no PiP). */
        private const val FLAG_ACTIVITY_NO_USER_ACTION = 0x00040000
        private const val FLAG_ACTIVITY_NO_ANIMATION = 0x00010000
        private const val LAUNCH_FLAGS =
            FLAG_ACTIVITY_NEW_TASK or FLAG_ACTIVITY_SINGLE_TOP or FLAG_ACTIVITY_NO_USER_ACTION

        private val COMPONENT_RE = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+/\\.?[A-Za-z][A-Za-z0-9_$.]*$")

        /** A component strictly inside our own package, or null. */
        fun parseOwnComponent(flat: String?): ComponentName? {
            val s = flat?.trim() ?: return null
            if (s.length > 256 || !COMPONENT_RE.matches(s)) return null
            val cn = ComponentName.unflattenFromString(s) ?: return null
            if (cn.packageName != APP_PACKAGE || !cn.className.startsWith("$APP_PACKAGE.")) return null
            return cn
        }

        private fun named(name: String) = ThreadFactory { r -> Thread(r, name).apply { isDaemon = true } }
    }
}
