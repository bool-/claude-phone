package lol.fucking.phone.shell

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.settings.Prefs
import rikka.shizuku.Shizuku

enum class ShellStatus { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, CONNECTING, READY, WATCHING }

/**
 * App-side handle to the Shizuku UserService ([ShellService]). Owned by the trigger agent.
 *
 * All connection state lives on the main thread; binder calls into the service run on a single
 * background lane so they keep their order and never block the UI. Holds only the Application.
 */
object ShellBridge {
    private const val TAG = "ShellBridge"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val PERMISSION_REQUEST_CODE = 0x433
    private const val MIN_SHIZUKU_VERSION = 13
    private const val MAX_RETRY_MS = 30_000L
    /** Shizuku may never call back if the user-service process dies while starting. */
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val OFF_NOTICE_DELAY_MS = 10_000L

    /** Flattened component the side key opens (the public ASSIST entry). */
    const val TAKEOVER_COMPONENT = "lol.fucking.phone/lol.fucking.phone.ui.TakeoverActivity"

    /** The same card through its shell-only entry, which the shell service launches on "Hey Google". */
    const val HOTWORD_COMPONENT = "lol.fucking.phone/lol.fucking.phone.ui.TakeoverActivityFromShell"

    private val _status = MutableStateFlow(ShellStatus.NOT_RUNNING)
    val status: StateFlow<ShellStatus> = _status

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val lane = Dispatchers.IO.limitedParallelism(1)

    private var app: Application? = null
    /** The connected service; a flow so a cold-started app can wait for the connection briefly. */
    private val serviceState = MutableStateFlow<IShellService?>(null)
    private var service: IShellService?
        get() = serviceState.value
        set(value) { serviceState.value = value }
    private var bound = false
    private var watching = false
    private var replacedStaleDaemon = false
    private var retryDelayMs = 1_000L
    /** Set by [setHotwordEnabled]; until then the persisted preference decides. */
    @Volatile private var hotwordOverride: Boolean? = null

    private val userServiceArgs by lazy {
        val a = checkNotNull(app) { "ShellBridge.init not called" }
        Shizuku.UserServiceArgs(ComponentName(a, ShellService::class.java))
            .daemon(true)
            .processNameSuffix("shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { onShizukuAvailable() }
    private val binderDead = Shizuku.OnBinderDeadListener { onShizukuGone() }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, _ ->
        if (code == PERMISSION_REQUEST_CODE) onShizukuAvailable()
    }
    private val retry = Runnable { onShizukuAvailable() }
    private val connectWatchdog = Runnable { onConnectTimeout() }
    private val offCheck = Runnable { app?.let { OffNotice.postIfOff(it) } }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = onMain {
            if (binder == null || !binder.pingBinder()) {
                Log.w(TAG, "shell service returned a dead binder")
                onServiceLost(null)
                return@onMain
            }
            main.removeCallbacks(connectWatchdog)
            val svc = IShellService.Stub.asInterface(binder)
            try {
                binder.linkToDeath({ onMain { onServiceLost(binder) } }, 0)
            } catch (e: RemoteException) {
                onServiceLost(null)
                return@onMain
            }
            service = svc
            retryDelayMs = 1_000L
            Log.i(TAG, "shell service connected")
            scope.launch { configure(svc) }
        }

        override fun onServiceDisconnected(name: ComponentName?) = onMain { onServiceLost(null) }
    }

    /** Called from App.onCreate. Registers Shizuku listeners; binds and arms the watch when possible. */
    fun init(app: Application) {
        onMain {
            if (this.app != null) return@onMain
            this.app = app
            Shizuku.addBinderReceivedListenerSticky(binderReceived, main)
            Shizuku.addBinderDeadListener(binderDead, main)
            Shizuku.addRequestPermissionResultListener(permissionResult, main)
            refreshStatus()
        }
    }

    /** Re-reads Shizuku's state (the settings screen calls this while it's open and not ready). */
    fun recheck() {
        onMain { if (Shizuku.pingBinder()) onShizukuAvailable() else refreshStatus() }
    }

    /** Shows Shizuku's permission dialog if needed. */
    fun requestPermission() {
        onMain {
            if (!shizukuUsable()) {
                refreshStatus()
                return@onMain
            }
            if (hasPermission()) onShizukuAvailable() else Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        }
    }

    /** Arm or disarm the hotword watch (also persisted in Prefs.hotwordEnabled by the caller). */
    fun setHotwordEnabled(enabled: Boolean) {
        hotwordOverride = enabled
        if (!enabled) onMain { app?.let { OffNotice.cancel(it) } }
        onMain {
            val svc = service ?: return@onMain
            scope.launch { applyWatch(svc) }
        }
    }

    /** Hide Gemini's session. Safe to call any time; no-op when not connected. */
    fun hideAssistant() {
        val svc = service ?: return
        scope.launch(Dispatchers.IO) {
            try {
                svc.hideAssistant()
            } catch (e: RemoteException) {
                Log.w(TAG, "hideAssistant failed", e)
            }
        }
    }

    /**
     * Power-button long press -> our takeover screen (true) or back to Google (false).
     * Blocking IPC (the service runs `settings`, ~100-300 ms): prefer [setSideKeyToClaudeAsync] on the main thread.
     */
    fun setSideKeyToClaude(enabled: Boolean): Boolean {
        val svc = service ?: return false
        return try {
            svc.setAssistSetting(if (enabled) TAKEOVER_COMPONENT else "")
        } catch (e: RemoteException) {
            Log.w(TAG, "setAssistSetting failed", e)
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "setAssistSetting refused", e)
            false
        }
    }

    /** [setSideKeyToClaude] off the main thread. */
    suspend fun setSideKeyToClaudeAsync(enabled: Boolean): Boolean =
        withContext(lane) { setSideKeyToClaude(enabled) }

    /** Uptime (ms) of the last hotword trigger the service saw, or -1. */
    suspend fun lastTriggerUptime(): Long = withContext(lane) {
        val svc = service ?: return@withContext -1L
        try { svc.lastTriggerUptime() } catch (e: RemoteException) { -1L }
    }

    /**
     * The trigger capture for the hotword that opened this session: the read end of a pipe of 16 kHz
     * mono PCM 16-bit that replays the audio since the trigger and then streams live, or null when
     * there is none (no capture active, service gone, an older daemon). On a cold start the service
     * may still be connecting; it is awaited for up to [waitMs], the audio is buffered meanwhile.
     */
    suspend fun openTriggerAudio(waitMs: Long = 1_500): ParcelFileDescriptor? {
        // Only a hotword session asks, and the shell service launched it, so Shizuku is up even if
        // this (possibly cold-started) process hasn't received its binder yet.
        val svc = service
            ?: withTimeoutOrNull(waitMs) { serviceState.first { it != null } }
            ?: return null
        return withContext(lane) {
            try {
                svc.openTriggerAudio()
            } catch (e: RemoteException) {
                Log.w(TAG, "openTriggerAudio failed", e)
                null
            } catch (e: RuntimeException) {
                Log.w(TAG, "openTriggerAudio refused", e)
                null
            }
        }
    }

    /** Stops the shell's trigger capture. Fire-and-forget; no-op when not connected. */
    fun stopTriggerAudio() {
        val svc = service ?: return
        scope.launch(lane) {
            try {
                svc.stopTriggerAudio()
            } catch (e: RemoteException) {
                Log.w(TAG, "stopTriggerAudio failed", e)
            } catch (e: RuntimeException) {
                Log.w(TAG, "stopTriggerAudio refused", e)
            }
        }
    }

    /** One-line state of the shell side for the settings screen, or null when not connected. */
    suspend fun diagnostics(): String? = withContext(lane) {
        val svc = service ?: return@withContext null
        try { svc.diagnostics() } catch (e: RemoteException) { null }
    }

    /** Settings apps can't change themselves; the shell service flips them (see [setDeviceSetting]). */
    enum class DeviceSetting { WIFI, BLUETOOTH, AIRPLANE_MODE, AUTO_BRIGHTNESS, AUTO_ROTATE, LOCATION }

    /** Outcome of a device-toggle call into the shell service. */
    sealed interface ToggleResult {
        data object Done : ToggleResult
        /** Shizuku isn't running or hasn't given us the shell service. */
        data object NotConnected : ToggleResult
        data class Failed(val reason: String) : ToggleResult
    }

    /** Turns a [DeviceSetting] on or off through the shell service. */
    suspend fun setDeviceSetting(setting: DeviceSetting, on: Boolean): ToggleResult = toggleCall {
        when (setting) {
            DeviceSetting.WIFI -> setWifiEnabled(on)
            DeviceSetting.BLUETOOTH -> setBluetoothEnabled(on)
            DeviceSetting.AIRPLANE_MODE -> setAirplaneMode(on)
            DeviceSetting.AUTO_BRIGHTNESS -> setAutoBrightness(on)
            DeviceSetting.AUTO_ROTATE -> setAutoRotate(on)
            DeviceSetting.LOCATION -> setLocationEnabled(on)
        }
    }

    /** PNG bytes of the current screen, or null when the shell isn't connected or capture failed. */
    suspend fun captureScreen(): ByteArray? {
        val svc = connectedService() ?: return null
        return withContext(Dispatchers.IO) {
            val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull() ?: return@withContext null
            try {
                svc.captureScreen(pipe[1])
            } catch (e: Exception) {
                Log.w(TAG, "captureScreen refused", e)
                pipe.forEach { runCatching { it.close() } }
                return@withContext null
            }
            runCatching { pipe[1].close() }
            withTimeoutOrNull(6_000) {
                runInterruptible { ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { it.readBytes() } }
            }?.takeIf { it.size > 100 }
        }
    }

    /** Lets Spotify start its playback service from the background for 20 s. */
    suspend fun allowSpotifyBackgroundStart(): ToggleResult = toggleCall { this.allowSpotifyBackgroundStart() }

    /** Presses play/pause through the system's media-key routing, only when it points at Spotify. */
    suspend fun dispatchSpotifyMediaKey(play: Boolean): ToggleResult = toggleCall { this.dispatchSpotifyMediaKey(play) }

    /** Opens the Claude app's own voice mode (launcher intent, then its "Start voice" shortcut). */
    suspend fun openClaudeVoice(): ToggleResult = toggleCall { this.openClaudeVoice() }

    /** Opens Claude Duet's voice chat (launcher intent, then its "Voice chat" shortcut). */
    suspend fun openDuetVoice(): ToggleResult = toggleCall { this.openDuetVoice() }

    /** Brings Spotify's player up in the background through its alarm warm-up service. */
    suspend fun warmUpSpotify(): ToggleResult = toggleCall { this.warmUpSpotify() }

    /** Manual brightness at [percent] (0..100) of the brightness slider. */
    suspend fun setBrightnessPercent(percent: Int): ToggleResult {
        require(percent in 0..100) { "percent must be 0..100" }
        return toggleCall { this.setBrightnessPercent(percent) }
    }

    /** The brightness slider position 0..100, or null when unknown or not connected. */
    suspend fun brightnessPercent(): Float? {
        val svc = connectedService() ?: return null
        return withContext(lane) {
            try {
                svc.brightnessPercent().takeIf { it >= 0f }
            } catch (e: RemoteException) {
                null
            } catch (e: RuntimeException) {
                null
            }
        }
    }

    /** True when the shell service is connected (or connects within a moment while starting). */
    suspend fun isConnected(): Boolean = connectedService() != null

    private suspend fun toggleCall(call: IShellService.() -> String?): ToggleResult {
        val svc = connectedService() ?: return ToggleResult.NotConnected
        return withContext(lane) {
            try {
                val reason = svc.call()
                if (reason.isNullOrEmpty()) ToggleResult.Done else ToggleResult.Failed(reason)
            } catch (e: RemoteException) {
                Log.w(TAG, "device toggle failed", e)
                ToggleResult.NotConnected
            } catch (e: RuntimeException) {
                // An older daemon without these methods, or the call was refused.
                Log.w(TAG, "device toggle refused", e)
                ToggleResult.Failed(e.javaClass.simpleName)
            }
        }
    }

    /** The service, waiting briefly only while a connection is in progress. */
    private suspend fun connectedService(): IShellService? =
        service ?: if (_status.value == ShellStatus.CONNECTING) {
            withTimeoutOrNull(2_000) { serviceState.first { it != null } }
        } else {
            null
        }

    /** Re-evaluates [status], e.g. when the settings screen resumes after installing Shizuku. */
    fun refresh() = onMain {
        if (app == null) return@onMain
        if (service == null && shizukuUsable() && hasPermission()) onShizukuAvailable() else refreshStatus()
    }

    /** True when the user picked "deny and don't ask again" in Shizuku's dialog. */
    fun permissionPermanentlyDenied(): Boolean =
        shizukuUsable() && !hasPermission() && runCatching { Shizuku.shouldShowRequestPermissionRationale() }.getOrDefault(false)

    /** Launch intent for the Shizuku manager app (to start it or install it), or null. */
    fun shizukuManagerIntent(): Intent? =
        app?.packageManager?.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---- Main-thread state machine ----

    private fun onShizukuAvailable() {
        main.removeCallbacks(retry)
        if (app == null) return
        if (!shizukuUsable() || !hasPermission()) {
            refreshStatus()
            return
        }
        if (bound) {
            refreshStatus()
            return
        }
        bound = true
        _status.value = ShellStatus.CONNECTING
        try {
            Shizuku.bindUserService(userServiceArgs, connection)
            main.removeCallbacks(connectWatchdog)
            main.postDelayed(connectWatchdog, CONNECT_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.e(TAG, "bindUserService failed", t)
            bound = false
            scheduleRetry()
            refreshStatus()
        }
    }

    /** Bound but neither connected nor disconnected in time: start over instead of waiting forever. */
    private fun onConnectTimeout() {
        if (!bound || service != null) return
        Log.w(TAG, "shell service did not connect in ${CONNECT_TIMEOUT_MS}ms; retrying")
        runCatching { Shizuku.unbindUserService(userServiceArgs, connection, false) }
        bound = false
        if (shizukuUsable() && hasPermission()) scheduleRetry()
        refreshStatus()
    }

    private fun onShizukuGone() {
        Log.i(TAG, "Shizuku binder died")
        main.removeCallbacks(retry)
        main.removeCallbacks(connectWatchdog)
        service = null
        bound = false
        watching = false
        refreshStatus()
        scheduleOffCheck()
    }

    /** The user service died or disconnected. [binder] limits this to the current connection. */
    private fun onServiceLost(binder: IBinder?) {
        if (binder != null && service?.asBinder() !== binder) return
        if (service == null && !bound) return
        main.removeCallbacks(connectWatchdog)
        Log.w(TAG, "shell service lost")
        service = null
        watching = false
        if (bound) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, false) }
            bound = false
        }
        if (shizukuUsable() && hasPermission()) scheduleRetry()
        refreshStatus()
        scheduleOffCheck()
    }

    /** Shizuku or the shell service dropped: if it hasn't come back in 10 s, tell the user. */
    private fun scheduleOffCheck() {
        main.removeCallbacks(offCheck)
        main.postDelayed(offCheck, OFF_NOTICE_DELAY_MS)
    }

    private fun scheduleRetry() {
        main.removeCallbacks(retry)
        main.postDelayed(retry, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
    }

    private fun refreshStatus() {
        val a = app
        _status.value = when {
            a == null -> ShellStatus.NOT_RUNNING
            !Shizuku.pingBinder() -> if (isInstalled(a)) ShellStatus.NOT_RUNNING else ShellStatus.NOT_INSTALLED
            !shizukuUsable() -> ShellStatus.NOT_INSTALLED // Too old for UserService: needs an update.
            !hasPermission() -> ShellStatus.NO_PERMISSION
            service == null -> ShellStatus.CONNECTING
            watching -> ShellStatus.WATCHING
            else -> ShellStatus.READY
        }
        if (_status.value == ShellStatus.READY || _status.value == ShellStatus.WATCHING) {
            main.removeCallbacks(offCheck)
            OffNotice.cancel(a!!)
        }
    }

    // ---- Background lane ----

    private suspend fun configure(svc: IShellService) {
        val local = app?.applicationInfo?.sourceDir.orEmpty()
        val remote = withContext(lane) { runCatching { svc.apkPath() }.getOrDefault("") }
        if (remote.isNotEmpty() && local.isNotEmpty() && remote != local && !replacedStaleDaemon) {
            // A daemon from a previous install keeps running old code; replace it once.
            Log.i(TAG, "replacing shell daemon from a previous install")
            replacedStaleDaemon = true
            service = null
            runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            bound = false
            main.postDelayed(retry, 300)
            refreshStatus()
            return
        }
        applyWatch(svc)
    }

    /** Main-thread caller; does the IPC on the lane and publishes the result. */
    private suspend fun applyWatch(svc: IShellService) {
        val a = app ?: return
        val nowWatching = withContext(lane) {
            try {
                val enabled = hotwordOverride ?: Prefs(a).hotwordEnabled
                if (enabled) svc.startHotwordWatch(HOTWORD_COMPONENT) else svc.stopHotwordWatch()
                svc.isWatching()
            } catch (e: RemoteException) {
                Log.w(TAG, "hotword watch call failed", e)
                null
            } catch (e: RuntimeException) {
                Log.e(TAG, "hotword watch refused", e)
                false
            }
        }
        if (service !== svc) return
        if (nowWatching == null) {
            onServiceLost(null)
            return
        }
        watching = nowWatching
        refreshStatus()
    }

    // ---- Helpers ----

    private fun shizukuUsable(): Boolean = runCatching {
        Shizuku.pingBinder() && !Shizuku.isPreV11() && Shizuku.getVersion() >= MIN_SHIZUKU_VERSION
    }.getOrDefault(false)

    private fun hasPermission(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun isInstalled(app: Application): Boolean = try {
        app.packageManager.getPackageInfo(SHIZUKU_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }
}
