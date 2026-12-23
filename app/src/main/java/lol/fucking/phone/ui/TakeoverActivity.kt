package lol.fucking.phone.ui

import lol.fucking.phone.BuildConfig

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lol.fucking.phone.core.SessionPhase
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.ui.theme.ClaudeTheme
import lol.fucking.phone.voice.Entry
import lol.fucking.phone.voice.SessionController

/**
 * The Gemini-style overlay. Shows over the lock screen, wakes the display.
 * Extras: "hotword" = "trigger" | "detected" (from the shell service via `am start`), or "refocus"
 * (the shell bringing this card back in front of Gemini's overlay; never starts anything). They count only
 * through the shell-only alias [SHELL_ENTRY] (see [shellExtra]): any app can start the public entry.
 * While alive it also receives the shell service's result broadcast (detected / rejected) for the
 * hotword that opened it; a result for a card that is gone reaches nobody.
 * Action android.intent.action.ASSIST = side key.
 */
class TakeoverActivity : ComponentActivity() {

    private lateinit var session: SessionController
    private lateinit var keyguard: KeyguardManager

    // Compose-observed UI state.
    private var exiting by mutableStateOf(false)
    private var notice by mutableStateOf<TakeoverNotice?>(null)
    private var smartModelLabel by mutableStateOf(DEFAULT_SMART_LABEL)

    private var noticeAction = NoticeAction.NONE
    private var entry = Entry.MANUAL
    private var typed: String? = null
    /** The session is over but a rich card is still showing for a few seconds. */
    private var lingering = false
    private var sessionStarted = false
    /** Google confirmed the hotword before our session started (e.g. while asking for the mic). */
    private var hotwordConfirmedEarly = false
    /**
     * Opened by a raw "Hey Google" trigger and Voice Match hasn't confirmed it yet (#20): the session
     * already listens (and may start on the request), but the card stays invisible until DETECTED,
     * and a REJECTED closes everything without a trace.
     */
    private var awaitingVoiceMatch = false
    /** Closes a card whose Voice Match verdict never came, so nothing can listen unseen for long. */
    private var voiceMatchTimeout: Job? = null
    private var hasResumed = false
    private var lastToolActivityAt = 0L
    private var receiverRegistered = false
    private var resultReceiverRegistered = false
    /** Uptime stamp of the hotword trigger this card is serving, or -1 when not opened by one. */
    private var hotwordUptime = -1L
    private var exitJob: Job? = null

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                notice = null
                noticeAction = NoticeAction.NONE
                // The hotword utterance is long gone by now: open a normal session with the listen ding.
                entry = Entry.MANUAL
                startSession()
            } else {
                showNotice(NoticeAction.OPEN_SETTINGS)
            }
        }

    /** Results from the shell service (sender must hold DUMP: only shell/system can). */
    private val hotwordResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_HOTWORD_RESULT) return
            val uptime = intent.getLongExtra(EXTRA_UPTIME, -1L)
            // Only results for the trigger that opened (or last barged into) this card.
            if (hotwordUptime < 0 || uptime != hotwordUptime) return
            if (isOrderedBroadcast) resultCode = RESULT_DELIVERED
            onHotwordResult(intent.getStringExtra(EXTRA_HOTWORD))
        }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Power button while the card is up closes it, as with Gemini. Ignore the screen-off
            // that can race a hotword launch before we were ever shown.
            if (intent.action == Intent.ACTION_SCREEN_OFF && hasResumed) dismiss("screen_off")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Debug builds only, through [SHELL_ENTRY]: `--es smart_turn_bench <file in files/>` runs Smart Turn on
        // a 16 kHz mono 16-bit WAV (whole, and cut at a few points) and logs probability and timing under SmartTurn.
        val bench = if (BuildConfig.DEBUG) shellExtra(intent, "smart_turn_bench") else null
        if (bench != null) {
            super.onCreate(savedInstanceState)
            val name = bench
            val app = applicationContext
            Thread {
                lol.fucking.phone.voice.SmartTurn.bench(app, java.io.File(filesDir, name))
            }.start()
            finish()
            return
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The screen draws its own animated scrim; the theme's static window dim would fight it.
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        CardWindow.attach(cardHider)
        // Compose animates the card in and out; no window slide on top of that.
        overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)

        // Right after a hotword Gemini's overlay may still try to open; don't treat that as the user leaving.
        lastToolActivityAt = SystemClock.uptimeMillis() + STARTUP_GRACE_EXTRA_MS
        keyguard = getSystemService(KeyguardManager::class.java)
        session = SessionController(applicationContext)
        // Register for the hotword result first thing: on a cold start it can arrive ~0.7 s after the trigger.
        hotwordUptime = hotwordUptimeOf(intent)
        registerReceiver(
            hotwordResultReceiver,
            IntentFilter(ACTION_HOTWORD_RESULT),
            RESULT_SENDER_PERMISSION,
            null,
            Context.RECEIVER_EXPORTED,
        )
        resultReceiverRegistered = true

        setContent {
            ClaudeTheme {
                val state by session.state.collectAsStateWithLifecycle()
                TakeoverScreen(
                    state = state,
                    exiting = exiting,
                    onMic = ::onMicTapped,
                    onDismiss = { dismiss("swiped") },
                    smartModelLabel = smartModelLabel,
                    notice = notice,
                    onNoticeAction = ::onNoticeAction,
                    onOpenNotification = ::openNotification,
                    onOpenPhoto = ::openPhoto,
                )
            }
        }

        lifecycleScope.launch {
            session.finished.collect {
                // A rich card (timer, music, weather...) stays up a little so it can be read or tapped.
                if (session.state.value.cards.isNotEmpty() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    lingering = true
                    delay(CARD_LINGER_MS)
                }
                animateOutAndFinish()
            }
        }
        lifecycleScope.launch { session.unlockRequests.collect { requestUnlockForSession() } }
        // Send or Cancel tapped on a draft card: the answer is in, so stop listening for a spoken one.
        // The session ends and the card lingers as usual, showing "Sending…" then "Sent".
        lifecycleScope.launch { lol.fucking.phone.core.DraftEvents.handled.collect { session.dismiss("card_tap") } }
        lifecycleScope.launch {
            session.state.collect {
                if (it.phase == SessionPhase.Acting || it.phase == SessionPhase.AwaitingUnlock) {
                    lastToolActivityAt = SystemClock.uptimeMillis()
                }
            }
        }
        lifecycleScope.launch {
            val id = withContext(Dispatchers.IO) { runCatching { Prefs(applicationContext).smartModel }.getOrNull() }
            if (!id.isNullOrBlank()) smartModelLabel = modelLabel(id)
        }

        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        val hotword = shellExtra(intent, EXTRA_HOTWORD)
        if (hotword == HOTWORD_REJECTED || hotword == HOTWORD_REFOCUS) {
            // Only a stale rejection, or a refocus that raced the card's dismissal, would ever launch
            // us; there is nothing to show.
            finish()
            return
        }
        entry = entryFor(intent)
        typed = typedTextOf(intent)
        hotwordConfirmedEarly = hotword == HOTWORD_DETECTED
        if (hotword == HOTWORD_TRIGGER) hideUntilVoiceMatch()
        ensureMicThenStart()
    }

    /**
     * An extra that only the shell user may set, or null. The system fills in the component it checked the
     * caller against, so an intent naming [SHELL_ENTRY] really did come from someone holding DUMP (or from
     * [relaunch]). Extras on the public entry are ignored.
     */
    private fun shellExtra(intent: Intent?, name: String): String? =
        if (fromShell(intent)) intent?.getStringExtra(name) else null

    private fun fromShell(intent: Intent?): Boolean = intent?.component?.className == SHELL_ENTRY

    /** A fresh card for [intent], through the entry it came in by, so its extras keep the standing they had. */
    private fun relaunch(intent: Intent) {
        val next = Intent(intent)
        if (!fromShell(intent)) next.setClass(this, TakeoverActivity::class.java)
        runCatching { startActivity(next) }
    }

    /**
     * Debug builds only: `adb shell am start -n lol.fucking.phone/.ui.TakeoverActivityFromShell --es text
     * "what time is it"` runs one turn on that text without the mic and without any sound.
     */
    private fun typedTextOf(intent: Intent?): String? {
        val text = shellExtra(intent, EXTRA_TEXT)?.trim()?.takeIf { BuildConfig.DEBUG && it.isNotEmpty() }
        lol.fucking.phone.core.TestMode.silent = text != null
        return text
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val hotword = shellExtra(intent, EXTRA_HOTWORD)
        // The shell only brought this card back to front: keep the session as it is.
        if (hotword == HOTWORD_REFOCUS) return
        // A typed test request while a card is up: start a fresh card for it.
        if (BuildConfig.DEBUG && shellExtra(intent, EXTRA_TEXT) != null) {
            exitJob?.cancel()
            finish()
            relaunch(intent)
            return
        }
        // The side key while an unconfirmed "Hey Google" is still hidden: that one never gets to act on what it
        // heard, and the side key gets its own, visible card.
        if (awaitingVoiceMatch && hotword == null) {
            closeUnseen("superseded")
            relaunch(intent)
            return
        }
        setIntent(intent)
        when (hotword) {
            // A missed-trigger DETECTED launch (or an old-style result) while we're already up.
            HOTWORD_DETECTED, HOTWORD_REJECTED -> {
                if (hotword == HOTWORD_DETECTED) hotwordUptime = hotwordUptimeOf(intent)
                onHotwordResult(hotword)
            }
            // "trigger" again, the side key again, or a manual launch: barge in.
            else -> {
                hotwordUptime = hotwordUptimeOf(intent)
                if (awaitingVoiceMatch) startVoiceMatchTimeout() // a new trigger gets its own verdict
                reopen(intent)
            }
        }
    }

    private fun onHotwordResult(hotword: String?) {
        if (exiting) return
        when (hotword) {
            HOTWORD_DETECTED -> {
                showAfterVoiceMatch()
                if (sessionStarted) session.onHotwordConfirmed() else hotwordConfirmedEarly = true
            }
            HOTWORD_REJECTED -> when {
                // Not the owner (or not "Hey Google" at all): nothing was shown, so leave nothing.
                awaitingVoiceMatch -> closeUnseen("rejected")
                sessionStarted -> session.onHotwordRejected()
                else -> animateOutAndFinish()
            }
        }
    }

    /** Ends a card that was never shown: no sound, no animation, and nothing it heard is acted on. */
    private fun closeUnseen(result: String) {
        voiceMatchTimeout?.cancel()
        lol.fucking.phone.core.ConvLog.event("voice_match", "result", result)
        if (sessionStarted) session.dismiss("voice_match_$result")
        exitJob?.cancel()
        finish()
    }

    /**
     * The shell always sends a verdict within 2.5 s of the trigger. If none arrives (the shell service died,
     * or something else opened this card), the hidden card closes itself.
     */
    private fun startVoiceMatchTimeout() {
        voiceMatchTimeout?.cancel()
        voiceMatchTimeout = lifecycleScope.launch {
            delay(VOICE_MATCH_TIMEOUT_MS)
            if (awaitingVoiceMatch) closeUnseen("timeout")
        }
    }

    private fun hideUntilVoiceMatch() {
        awaitingVoiceMatch = true
        startVoiceMatchTimeout()
        // Window alpha, not view visibility: resuming the activity makes the decor view visible again.
        setWindowAlpha(0f)
        // Invisible but full-screen: don't swallow touches meant for whatever is underneath.
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    /** A fresh copy: setAttributes ignores the same object mutated in place once the window is shown. */
    private fun setWindowAlpha(alpha: Float) {
        window.attributes = WindowManager.LayoutParams().apply {
            copyFrom(window.attributes)
            this.alpha = alpha
        }
    }

    private fun showAfterVoiceMatch() {
        if (!awaitingVoiceMatch) return
        awaitingVoiceMatch = false
        voiceMatchTimeout?.cancel()
        window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        setWindowAlpha(1f)
    }

    private fun hotwordUptimeOf(intent: Intent?): Long =
        if (shellExtra(intent, EXTRA_HOTWORD) != null) intent?.getLongExtra(EXTRA_UPTIME, -1L) ?: -1L else -1L

    override fun onResume() {
        super.onResume()
        hasResumed = true
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::session.isInitialized) return // the debug Smart Turn bench: no card, nothing to close
        // Home / Recents closes the assistant like Gemini. Apps a tool just opened (Maps, the
        // dialer) also trigger this hint, so ignore it right after a tool ran.
        val sinceTool = SystemClock.uptimeMillis() - lastToolActivityAt
        // A tool still running may be driving another app (Clock's alarm list, Spotify's search) and
        // brings the card back itself when done.
        val acting = session.state.value.phase == SessionPhase.Acting
        if (notice == null && !acting && sinceTool > TOOL_LAUNCH_GRACE_MS) dismiss("left_app")
    }

    /** Hides the whole card (scrim included) so a screenshot shows the app underneath. */
    private val cardHider: (Boolean, () -> Unit) -> Unit = { hidden, done ->
        runOnUiThread {
            window.decorView.visibility = if (hidden) android.view.View.INVISIBLE else android.view.View.VISIBLE
            // Let the change reach the screen (a couple of frames) before reporting it applied.
            window.decorView.postOnAnimation { window.decorView.postOnAnimation { window.decorView.postDelayed(done, 32) } }
        }
    }

    override fun onDestroy() {
        CardWindow.detach(cardHider)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenOffReceiver) }
            receiverRegistered = false
        }
        if (resultReceiverRegistered) {
            runCatching { unregisterReceiver(hotwordResultReceiver) }
            resultReceiverRegistered = false
        }
        exitJob?.cancel()
        if (::session.isInitialized) session.release()
        super.onDestroy()
    }

    // -----------------------------------------------------------------------------------------

    private fun entryFor(intent: Intent?): Entry = when {
        shellExtra(intent, EXTRA_HOTWORD) != null -> Entry.HOTWORD
        intent?.action == Intent.ACTION_ASSIST -> Entry.SIDE_KEY
        else -> Entry.MANUAL
    }

    private fun reopen(intent: Intent) {
        if (exiting || lingering) {
            // The card is already sliding away and its session is over: hand the new request to a
            // fresh instance instead of resurrecting this one.
            exitJob?.cancel()
            finish()
            relaunch(intent)
            return
        }
        if (sessionStarted) {
            session.interruptAndListen()
        } else {
            entry = entryFor(intent)
            ensureMicThenStart()
        }
    }

    private fun ensureMicThenStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            notice = null
            noticeAction = NoticeAction.NONE
            startSession()
            return
        }
        showNotice(NoticeAction.REQUEST_MIC)
        // The permission dialog can't appear over the keyguard; when locked the notice's button
        // asks for an unlock first.
        if (!keyguard.isKeyguardLocked) micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startSession() {
        if (sessionStarted || exiting) return
        sessionStarted = true
        session.start(entry, typed, awaitingVoiceMatch)
        if (hotwordConfirmedEarly) session.onHotwordConfirmed()
    }

    private fun onMicTapped() {
        if (exiting) return
        when {
            notice != null -> onNoticeAction()
            sessionStarted -> session.interruptAndListen()
            else -> ensureMicThenStart()
        }
    }

    private fun onNoticeAction() {
        if (exiting) return
        when (noticeAction) {
            NoticeAction.REQUEST_MIC -> whenUnlocked { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
            NoticeAction.OPEN_SETTINGS -> whenUnlocked {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
                animateOutAndFinish()
            }
            NoticeAction.NONE -> Unit
        }
    }

    private fun showNotice(action: NoticeAction) {
        noticeAction = action
        notice = when (action) {
            NoticeAction.REQUEST_MIC -> TakeoverNotice(
                title = "Claude needs your microphone",
                body = if (keyguard.isKeyguardLocked) {
                    "Unlock your phone and allow microphone access so Claude can hear you."
                } else {
                    "Allow microphone access so Claude can hear you. You can change it any time in Claude Phone settings."
                },
                actionLabel = "Allow microphone",
            )
            NoticeAction.OPEN_SETTINGS -> TakeoverNotice(
                title = "Microphone is off",
                body = "Open settings, allow the microphone for Claude Phone, then try again.",
                actionLabel = "Open settings",
            )
            NoticeAction.NONE -> null
        }
    }

    private fun requestUnlockForSession() {
        if (!keyguard.isKeyguardLocked) {
            session.onUnlockResult(true)
            return
        }
        dismissKeyguard { unlocked -> session.onUnlockResult(unlocked) }
    }

    private fun whenUnlocked(block: () -> Unit) {
        if (!keyguard.isKeyguardLocked) block() else dismissKeyguard { unlocked -> if (unlocked) block() }
    }

    /** Shows the bouncer. [onResult] runs exactly once, on the main thread. */
    private fun dismissKeyguard(onResult: (Boolean) -> Unit) {
        var delivered = false
        fun deliver(unlocked: Boolean) {
            if (delivered) return
            delivered = true
            onResult(unlocked)
        }
        try {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = deliver(true)
                override fun onDismissCancelled() = deliver(false)
                override fun onDismissError() = deliver(!keyguard.isKeyguardLocked)
            })
        } catch (e: RuntimeException) {
            deliver(!keyguard.isKeyguardLocked)
        }
    }

    private fun dismiss(reason: String = "swiped") {
        if (exiting) return
        if (sessionStarted) session.dismiss(reason)
        animateOutAndFinish()
    }

    /** A tapped message on the card: open it like the shade would (unlocking first), then close. */
    private fun openNotification(key: String) {
        val go = {
            val options = android.app.ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
            if (lol.fucking.phone.notify.NotificationStore.open(key, options)) dismiss("opened_notification")
        }
        if (keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { go() }
            })
        } else go()
    }

    /** A tapped photo on the card: open it in the gallery app (unlocking first), then close. */
    private fun openPhoto(uri: String) {
        val go = {
            val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { startActivity(view) }.isSuccess) dismiss("opened_photo")
        }
        if (keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : android.app.KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() { go() }
            })
        } else go()
    }

    private fun animateOutAndFinish() {
        if (exiting || isFinishing) return
        exiting = true
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // Nobody can see the animation; don't keep the window around for it.
            finish()
            return
        }
        exitJob = lifecycleScope.launch {
            delay(EXIT_ANIMATION_MS)
            finish()
        }
    }

    private enum class NoticeAction { NONE, REQUEST_MIC, OPEN_SETTINGS }

    companion object {
        /** The manifest's alias for this activity that only the shell user can start (guarded by DUMP). */
        private const val SHELL_ENTRY = "lol.fucking.phone.ui.TakeoverActivityFromShell"
        const val EXTRA_HOTWORD = "hotword"
        /** Debug builds: a typed request (see typedTextOf). */
        const val EXTRA_TEXT = "text"
        const val HOTWORD_TRIGGER = "trigger"
        const val HOTWORD_DETECTED = "detected"
        const val HOTWORD_REJECTED = "rejected"
        const val HOTWORD_REFOCUS = "refocus"
        const val EXTRA_UPTIME = "hotword_uptime"
        /** Must match ShellService.ACTION_HOTWORD_RESULT / RESULT_DELIVERED. */
        const val ACTION_HOTWORD_RESULT = "lol.fucking.phone.HOTWORD_RESULT"
        private const val RESULT_DELIVERED = 1
        /** Held by the shell user, never grantable to normal apps. */
        private const val RESULT_SENDER_PERMISSION = "android.permission.DUMP"

        private const val DEFAULT_SMART_LABEL = "Smarter model"
        /** Matches the card's slide-out in [TakeoverScreen]. */
        private const val EXIT_ANIMATION_MS = 260L
        /** A little over the shell's own 2.5 s limit, counted from when this card opened. */
        private const val VOICE_MATCH_TIMEOUT_MS = 3_000L
        private const val CARD_LINGER_MS = 10_000L
        private const val TOOL_LAUNCH_GRACE_MS = 2_500L
        private const val STARTUP_GRACE_EXTRA_MS = 500L
    }
}
