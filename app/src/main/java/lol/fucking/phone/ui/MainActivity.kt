package lol.fucking.phone.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import java.io.File
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.BuildConfig
import lol.fucking.phone.R
import lol.fucking.phone.notify.NotificationStore
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.spotify.Spotify
import androidx.compose.foundation.clickable
import lol.fucking.phone.shell.ShellBridge
import lol.fucking.phone.shell.ShellStatus
import lol.fucking.phone.ui.theme.ClaudeColors
import lol.fucking.phone.ui.theme.ClaudeTheme
import lol.fucking.phone.voice.Speaker

/** Setup and settings screen. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        // Deliver IME insets so the focused text field scrolls above the keyboard.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent {
            ClaudeTheme { SettingsScreen(activity = this) }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Device state the screen reflects. Re-read on every resume, since most of it changes in other apps.

private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
private const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
private const val UI_PREFS = "ui"
private const val KEY_SIDE_KEY = "side_key_claude"
private const val ANTHROPIC_KEYS_URL = "https://console.anthropic.com/settings/keys"

private val RUNTIME_PERMISSIONS = listOf(
    Manifest.permission.RECORD_AUDIO,
    Manifest.permission.CALL_PHONE,
    Manifest.permission.SEND_SMS,
    Manifest.permission.READ_SMS,
    Manifest.permission.READ_CONTACTS,
    Manifest.permission.READ_CALENDAR,
    Manifest.permission.WRITE_CALENDAR,
    Manifest.permission.POST_NOTIFICATIONS,
    Manifest.permission.READ_CALL_LOG,
    Manifest.permission.READ_MEDIA_IMAGES,
    Manifest.permission.READ_PHONE_STATE,
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.CAMERA,
    Manifest.permission.ACCESS_MEDIA_LOCATION,
)

private fun permissionLabel(permission: String): String = when (permission) {
    Manifest.permission.RECORD_AUDIO -> "microphone"
    Manifest.permission.READ_MEDIA_IMAGES -> "photos"
    Manifest.permission.ACCESS_MEDIA_LOCATION -> "photo locations"
    Manifest.permission.CAMERA -> "camera"
    Manifest.permission.CALL_PHONE -> "phone calls"
    Manifest.permission.SEND_SMS, Manifest.permission.READ_SMS -> "text messages"
    Manifest.permission.READ_CONTACTS -> "contacts"
    Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR -> "calendar"
    Manifest.permission.POST_NOTIFICATIONS -> "notifications"
    Manifest.permission.READ_CALL_LOG -> "call history"
    Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION -> "location"
    else -> permission.substringAfterLast('.').lowercase(Locale.US).replace('_', ' ')
}

private data class DeviceSnapshot(
    val missingPermissions: List<String>,
    val dndAccess: Boolean,
    /** Notification access: read and reply to notifications, see what's playing. */
    val notificationAccess: Boolean,
    /** Alarms & reminders special access, for on-time reminders. */
    val exactAlarms: Boolean,
    /** null when the setting can't be read by an app. */
    val googleIsAssistant: Boolean?,
    /** null when the setting can't be read by an app. */
    val sideKeyToClaude: Boolean?,
)

private fun readSnapshot(context: Context): DeviceSnapshot {
    fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
    val missing = RUNTIME_PERMISSIONS.filterNot { p ->
        // "Approximate" location is enough: don't keep asking for precise once it's chosen.
        granted(p) || (p == Manifest.permission.ACCESS_FINE_LOCATION && granted(Manifest.permission.ACCESS_COARSE_LOCATION))
    }
    val dnd = context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
    val voice = readSecure(context, "voice_interaction_service")
    val assistant = readSecure(context, "assistant")
    return DeviceSnapshot(
        missingPermissions = missing,
        dndAccess = dnd,
        notificationAccess = NotificationStore.isAccessGranted(context),
        exactAlarms = context.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true,
        googleIsAssistant = voice?.takeIf { it.isNotBlank() }?.contains(GOOGLE_APP),
        sideKeyToClaude = assistant?.let { it.startsWith(context.packageName + "/") },
    )
}

private fun readSecure(context: Context, key: String): String? = try {
    Settings.Secure.getString(context.contentResolver, key)
} catch (e: SecurityException) {
    null
} catch (e: RuntimeException) {
    null
}

private fun Context.tryStart(intent: Intent, fallback: Intent? = null): Boolean {
    return try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        if (fallback != null) tryStart(fallback) else false
    } catch (e: SecurityException) {
        if (fallback != null) tryStart(fallback) else false
    }
}

private enum class StepStatus { Done, Todo, Warn, Busy, Info }

// ---------------------------------------------------------------------------------------------

@Composable
private fun SettingsScreen(activity: ComponentActivity) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val prefs = remember { Prefs(appContext) }
    val uiPrefs = remember { appContext.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val shell by ShellBridge.status.collectAsStateWithLifecycle()

    var snapshot by remember { mutableStateOf(readSnapshot(appContext)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { snapshot = readSnapshot(appContext) }
    // Shizuku can come up (or get permission) while this screen is open without any callback
    // reaching us: re-check every 2 s, only while the screen is visible and Shizuku isn't ready.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(Unit) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val s = ShellBridge.status.value
                if (s != ShellStatus.READY && s != ShellStatus.WATCHING && s != ShellStatus.CONNECTING) ShellBridge.recheck()
                kotlinx.coroutines.delay(2_000)
            }
        }
    }

    var hasKey by remember { mutableStateOf(prefs.hasApiKey) }
    var hotword by remember { mutableStateOf(prefs.hotwordEnabled) }
    var continued by remember { mutableStateOf(prefs.continuedConversation) }
    var smartTurn by remember { mutableStateOf(prefs.smartTurn) }
    var personal by remember { mutableStateOf(prefs.personalResultsWhenLocked) }
    var useLocked by remember { mutableStateOf(prefs.useWhenLocked) }
    var callsLocked by remember { mutableStateOf(prefs.callsTextsWhenLocked) }
    var sideKeyStored by remember { mutableStateOf(uiPrefs.getBoolean(KEY_SIDE_KEY, false)) }
    var sideKeyBusy by remember { mutableStateOf(false) }
    var permsAsked by rememberSaveable { mutableStateOf(false) }
    var setupOpen by rememberSaveable { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permsAsked = true
        snapshot = readSnapshot(appContext)
    }

    val shizukuUp = shell == ShellStatus.READY || shell == ShellStatus.WATCHING
    val sideKey = snapshot.sideKeyToClaude ?: sideKeyStored

    // The API key is a setup step only while it's missing; once saved it lives under Connected.
    val steps = buildList {
        add(shell == ShellStatus.WATCHING || (shell == ShellStatus.READY && !hotword))
        if (!hasKey) add(false)
        add(snapshot.missingPermissions.isEmpty())
        add(snapshot.dndAccess)
        add(snapshot.notificationAccess)
        add(snapshot.exactAlarms)
        add(snapshot.googleIsAssistant != false)
    }
    val done = steps.count { it }
    val ready = done == steps.size
    val showSetup = !ready || setupOpen
    val message: (String) -> Unit = { msg -> scope.launch { snackbar.showSnackbar(msg) } }
    val openShizuku = {
        val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
        if (launch == null || !context.tryStart(launch)) message("Couldn't open Shizuku.")
    }
    val saveKey: (String) -> Unit = { key ->
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { prefs.apiKey = key; prefs.hasApiKey }.getOrDefault(false)
            }
            hasKey = ok
            snackbar.showSnackbar(if (ok) "API key saved" else "Couldn't save the key. Try again.")
        }
    }
    val removeKey = {
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { prefs.apiKey = null } }
            hasKey = prefs.hasApiKey
            snackbar.showSnackbar("API key removed")
        }
        Unit
    }
    val getKey = { context.tryStart(Intent(Intent.ACTION_VIEW, Uri.parse(ANTHROPIC_KEYS_URL))); Unit }

    val layoutDirection = LocalLayoutDirection.current
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbar) },
    ) { inner ->
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(28.dp),
                contentPadding = PaddingValues(
                    start = inner.calculateStartPadding(layoutDirection) + 16.dp,
                    end = inner.calculateEndPadding(layoutDirection) + 16.dp,
                    top = inner.calculateTopPadding() + 24.dp,
                    bottom = inner.calculateBottomPadding() + 40.dp,
                ),
            ) {
                item(key = "header") {
                    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(
                            stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineMedium.copy(
                                fontSize = 30.sp,
                                lineHeight = 36.sp,
                                letterSpacing = (-0.4).sp,
                            ),
                            color = ClaudeColors.Text,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .semantics { heading() },
                        )
                        StatusCard(
                            done = done,
                            total = steps.size,
                            hotword = hotword,
                            sideKey = sideKey,
                            setupOpen = setupOpen,
                            onTryIt = { context.tryStart(Intent(context, TakeoverActivity::class.java)) },
                            onToggleSetup = { setupOpen = !setupOpen },
                        )
                    }
                }

                if (showSetup) item(key = "setup") {
                    Section("Setup") {
                        ShizukuRow(
                            status = shell,
                            hotwordOn = hotword,
                            onInstall = {
                                context.tryStart(
                                    Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$SHIZUKU_PACKAGE")),
                                    Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$SHIZUKU_PACKAGE")),
                                )
                            },
                            onOpen = openShizuku,
                            onGrant = { ShellBridge.requestPermission() },
                        )
                        RowDivider(SETUP_INSET)
                        RebootRow(
                            shizukuUp = shizukuUp,
                            onOpenShizuku = openShizuku,
                            onOpenDeveloper = { context.tryStart(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) },
                        )
                        if (!hasKey) {
                            RowDivider(SETUP_INSET)
                            ApiKeyRow(hasKey = false, onSave = saveKey, onRemove = removeKey, onGetKey = getKey)
                        }
                        RowDivider(SETUP_INSET)
                        PermissionsRow(
                            missing = snapshot.missingPermissions,
                            blocked = permsAsked && snapshot.missingPermissions.isNotEmpty() &&
                                snapshot.missingPermissions.all { !activity.shouldShowRequestPermissionRationale(it) },
                            onRequest = { permissionLauncher.launch(snapshot.missingPermissions.toTypedArray()) },
                            onOpenSettings = {
                                context.tryStart(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                                )
                            },
                        )
                        RowDivider(SETUP_INSET)
                        SetupRow(
                            status = if (snapshot.dndAccess) StepStatus.Done else StepStatus.Todo,
                            title = "Do Not Disturb access",
                            body = if (snapshot.dndAccess) {
                                "Claude can turn Do Not Disturb on and off for you."
                            } else {
                                "Lets Claude turn Do Not Disturb on and off. Find Claude Phone in the list and allow it."
                            },
                        ) {
                            if (!snapshot.dndAccess) {
                                ActionButton("Open") {
                                    context.tryStart(
                                        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS),
                                        Intent(Settings.ACTION_SETTINGS),
                                    )
                                }
                            }
                        }
                        RowDivider(SETUP_INSET)
                        SetupRow(
                            status = if (snapshot.notificationAccess) StepStatus.Done else StepStatus.Todo,
                            title = "Notification access",
                            body = if (snapshot.notificationAccess) {
                                "Claude can read your notifications, reply to chats and tell you what's playing."
                            } else {
                                "Lets Claude read what you missed, reply in WhatsApp or Messenger, and say what's " +
                                    "playing. Turn on Claude Phone in the list. If Android calls it a restricted " +
                                    "setting, open Claude Phone's App info, tap the menu and allow restricted settings first."
                            },
                        ) {
                            if (!snapshot.notificationAccess) {
                                ActionButton("Open") {
                                    context.tryStart(
                                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                                            Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                                            NotificationStore.component(context).flattenToString(),
                                        ),
                                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                                    )
                                }
                            }
                        }
                        RowDivider(SETUP_INSET)
                        SetupRow(
                            status = if (snapshot.exactAlarms) StepStatus.Done else StepStatus.Todo,
                            title = "Alarms & reminders",
                            body = if (snapshot.exactAlarms) {
                                "Reminders you set with Claude go off right on time."
                            } else {
                                "Lets reminders go off right on time instead of a few minutes late. Allow it for Claude Phone."
                            },
                        ) {
                            if (!snapshot.exactAlarms) {
                                ActionButton("Open") {
                                    context.tryStart(
                                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null)),
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
                                    )
                                }
                            }
                        }
                        RowDivider(SETUP_INSET)
                        SetupRow(
                            status = when (snapshot.googleIsAssistant) {
                                true -> StepStatus.Done
                                false -> StepStatus.Warn
                                null -> StepStatus.Info
                            },
                            title = if (snapshot.googleIsAssistant == false) "Set Google as your assistant" else "Keep Google as your assistant",
                            body = "Leave Google as the default digital assistant app. Its low-power “Hey Google” detector " +
                                "is what wakes Claude, and Gemini still answers whenever Shizuku isn’t running.",
                        ) {
                            if (snapshot.googleIsAssistant != true) {
                                ActionButton("Check", tonal = true) {
                                    context.tryStart(
                                        Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                                        Intent(Settings.ACTION_SETTINGS),
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "listening") {
                    Section("Listening") {
                        ToggleRow(
                            title = "“Hey Google” opens Claude",
                            body = "Uses Google’s own wake word chip. No extra battery. Off: Gemini answers as usual.",
                            checked = hotword,
                        ) { on ->
                            hotword = on
                            prefs.hotwordEnabled = on
                            scope.launch(Dispatchers.IO) { runCatching { ShellBridge.setHotwordEnabled(on) } }
                        }
                        RowDivider()
                        ToggleRow(
                            title = "Hold power button",
                            body = if (shizukuUp) {
                                "Opens Claude instead of Gemini. Needs the power button set to “Digital assistant” " +
                                    "in Settings › System › Gestures."
                            } else {
                                "Opens Claude instead of Gemini. Needs Shizuku running."
                            },
                            checked = sideKey,
                            enabled = shizukuUp && !sideKeyBusy,
                        ) { on ->
                            sideKeyBusy = true
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching { ShellBridge.setSideKeyToClaude(on) }.getOrDefault(false)
                                }
                                sideKeyBusy = false
                                if (ok) {
                                    sideKeyStored = on
                                    uiPrefs.edit { putBoolean(KEY_SIDE_KEY, on) }
                                    snapshot = readSnapshot(appContext)
                                } else {
                                    snackbar.showSnackbar("Couldn't change the power button. Is Shizuku running?")
                                }
                            }
                        }
                        RowDivider()
                        ToggleRow(
                            title = "Continued conversation",
                            body = "Keeps listening a few seconds after each answer, so you can follow up without “Hey Google”.",
                            checked = continued,
                        ) { on ->
                            continued = on
                            prefs.continuedConversation = on
                        }
                        RowDivider()
                        ToggleRow(
                            title = "Wait until I'm done talking",
                            body = "A small model on the phone listens for whether you sound finished, so a " +
                                "pause mid-sentence doesn't cut you off. Off: stops after a second of quiet.",
                            checked = smartTurn,
                        ) { on ->
                            smartTurn = on
                            prefs.smartTurn = on
                        }
                        RowDivider()
                        FollowUpRow(prefs)
                    }
                }

                item(key = "lockscreen") {
                    Section(
                        "Lock screen",
                        footnote = "Timers, alarms, music, weather and device controls always work. " +
                            "Opening apps and looking at your screen always need an unlock.",
                    ) {
                        ToggleRow(
                            title = "Use Claude when locked",
                            body = "Off: Claude asks you to unlock first.",
                            checked = useLocked,
                        ) { on ->
                            useLocked = on
                            prefs.useWhenLocked = on
                        }
                        RowDivider()
                        ToggleRow(
                            title = "Calls and texts",
                            body = "Call, text and reply without unlocking.",
                            checked = callsLocked,
                            enabled = useLocked,
                        ) { on ->
                            callsLocked = on
                            prefs.callsTextsWhenLocked = on
                        }
                        RowDivider()
                        ToggleRow(
                            title = "Personal results",
                            body = "Calendar, texts, notifications, notes, reminders and call history, read aloud while locked.",
                            checked = personal,
                            enabled = useLocked,
                        ) { on ->
                            personal = on
                            prefs.personalResultsWhenLocked = on
                        }
                    }
                }

                item(key = "voice") {
                    Section("Voice") { VoiceSection(prefs) }
                }

                item(key = "texts") {
                    Section("Texts and calls") { TextsAndCallsRows(prefs) }
                }

                item(key = "claude") {
                    Section("Claude") {
                        ModelsSection(prefs, onSaved = { message("Model saved") })
                        if (hasKey) {
                            RowDivider()
                            ApiKeyRow(hasKey = true, inConnected = true, onSave = saveKey, onRemove = removeKey, onGetKey = getKey)
                        }
                    }
                }

                item(key = "connected") {
                    Section("Connected apps") { SpotifyRow(prefs, message) }
                }

                item(key = "mcp") {
                    Section(
                        "MCP servers",
                        footnote = "Claude can use these servers' tools, the same ones Claude on your computer uses. " +
                            "Each call goes straight from this phone to the server, and nothing stays connected.",
                    ) { McpSection(prefs, message) }
                }

                item(key = "privacy") {
                    Section("Privacy and debugging") {
                        ConversationLogRows { deleted ->
                            message(if (deleted > 0) "Conversation log deleted" else "The log was already empty")
                        }
                    }
                }

                item(key = "footer") {
                    Text(
                        text = "Claude Phone ${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                        color = ClaudeColors.TextFaint,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                    )
                }
            }
            // Content scrolls under the status bar: keep the clock and icons readable.
            Box(
                Modifier
                    .fillMaxWidth()
                    .windowInsetsTopHeight(WindowInsets.statusBars)
                    .background(MaterialTheme.colorScheme.background.copy(alpha = 0.94f))
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Status card

/** "Ready" when every setup step is done, otherwise how many are left. */
@Composable
private fun StatusCard(
    done: Int,
    total: Int,
    hotword: Boolean,
    sideKey: Boolean,
    setupOpen: Boolean,
    onTryIt: () -> Unit,
    onToggleSetup: () -> Unit,
) {
    val ready = done >= total
    val left = total - done
    val accent = if (ready) ClaudeColors.Success else ClaudeColors.Coral
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = ClaudeColors.Card,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.18f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(
                    Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.18f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                }
                Text(
                    if (ready) "Ready" else "$left ${if (left == 1) "step" else "steps"} left",
                    style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, lineHeight = 24.sp),
                    color = ClaudeColors.Text,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(
                when {
                    !ready -> "Finish the steps below and Claude answers instead of Gemini."
                    hotword && sideKey -> "“Hey Google” and holding the power button open Claude. Gemini stays out of the way."
                    hotword -> "“Hey Google” opens Claude. Gemini stays out of the way."
                    sideKey -> "Holding the power button opens Claude. Gemini stays out of the way."
                    else -> "Everything’s set up. Turn on “Hey Google” or the power button below to use Claude."
                },
                style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp, lineHeight = 21.sp),
                color = ClaudeColors.TextMuted,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onTryIt,
                    modifier = Modifier.height(44.dp),
                    shape = RoundedCornerShape(percent = 50),
                    contentPadding = PaddingValues(horizontal = 20.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                ) { Text("Try it", style = ROW_ACTION_LARGE) }
                if (ready) {
                    TextButton(
                        onClick = onToggleSetup,
                        modifier = Modifier
                            .height(44.dp)
                            .semantics { stateDescription = if (setupOpen) "Expanded" else "Collapsed" },
                        shape = RoundedCornerShape(percent = 50),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                    ) { Text("Setup · $done of $total done", style = ROW_ACTION_LARGE, color = ClaudeColors.Peach) }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Building blocks

private val SETUP_INSET = 58.dp
private val GLYPH_INSET = 70.dp
private val ON_CORAL = Color(0xFFFFF8F4)
private val ROW_ACTION = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
private val ROW_ACTION_LARGE = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)

@Composable
private fun Section(title: String, footnote: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = ClaudeColors.Peach,
            modifier = Modifier
                .padding(start = 8.dp)
                .semantics { heading() },
        )
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = ClaudeColors.Card,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.animateContentSize(), content = content)
        }
        if (footnote != null) {
            Text(
                footnote,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = ClaudeColors.TextFaint,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }
    }
}

@Composable
private fun RowDivider(start: Dp = 20.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(start = start),
        thickness = 1.dp,
        color = ClaudeColors.CardHigh,
    )
}

/**
 * A tappable settings row: title, one line of detail and an optional trailing action word
 * ("Change", "Manage"). [expanded] reports the state of whatever the row opens.
 */
@Composable
private fun LinkRow(
    title: String,
    body: String,
    action: String?,
    clickLabel: String? = action,
    expanded: Boolean? = null,
    glyph: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClickLabel = clickLabel, role = Role.Button, onClick = onClick)
            .then(
                if (expanded != null) {
                    Modifier.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }
                } else Modifier
            )
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (glyph != null) 14.dp else 16.dp),
    ) {
        glyph?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text)
            if (body.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(body, style = MaterialTheme.typography.bodyMedium, color = ClaudeColors.TextMuted)
            }
        }
        if (action != null) Text(action, style = ROW_ACTION, color = ClaudeColors.Peach)
    }
}

private enum class Glyph { Spotify, Key, Chat, Plug }

/** The round icon at the start of a Connected row, drawn to match the mockup's 24-unit SVGs. */
@Composable
private fun GlyphBubble(glyph: Glyph, tint: Color) {
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.16f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(18.dp)) {
            val u = size.width / 24f
            val stroke = Stroke(width = 2f * u, cap = StrokeCap.Round)
            when (glyph) {
                Glyph.Spotify -> {
                    val arcs = listOf(
                        floatArrayOf(6f, 9.5f, 10f, 8.2f, 14.5f, 8.5f, 18f, 10.5f),
                        floatArrayOf(7f, 13f, 10.2f, 12f, 13.8f, 12.3f, 16.5f, 13.9f),
                        floatArrayOf(8f, 16.3f, 10.4f, 15.6f, 13f, 15.8f, 15f, 16.9f),
                    )
                    arcs.forEach { p ->
                        val path = Path().apply {
                            moveTo(p[0] * u, p[1] * u)
                            cubicTo(p[2] * u, p[3] * u, p[4] * u, p[5] * u, p[6] * u, p[7] * u)
                        }
                        drawPath(path, tint, style = stroke)
                    }
                }
                Glyph.Key -> {
                    drawCircle(tint, radius = 4f * u, center = Offset(8f * u, 15f * u), style = stroke)
                    drawLine(tint, Offset(11f * u, 12f * u), Offset(19f * u, 4f * u), 2f * u, StrokeCap.Round)
                    drawLine(tint, Offset(16f * u, 7f * u), Offset(18f * u, 9f * u), 2f * u, StrokeCap.Round)
                }
                Glyph.Chat -> {
                    drawRoundRect(
                        tint,
                        topLeft = Offset(3f * u, 4f * u),
                        size = androidx.compose.ui.geometry.Size(18f * u, 13f * u),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(4f * u),
                        style = stroke,
                    )
                    drawLine(tint, Offset(8f * u, 17f * u), Offset(6f * u, 21f * u), 2f * u, StrokeCap.Round)
                }
                Glyph.Plug -> {
                    drawLine(tint, Offset(9f * u, 3f * u), Offset(9f * u, 8f * u), 2f * u, StrokeCap.Round)
                    drawLine(tint, Offset(15f * u, 3f * u), Offset(15f * u, 8f * u), 2f * u, StrokeCap.Round)
                    drawRoundRect(
                        tint,
                        topLeft = Offset(6f * u, 8f * u),
                        size = androidx.compose.ui.geometry.Size(12f * u, 7f * u),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(3f * u),
                        style = stroke,
                    )
                    drawLine(tint, Offset(12f * u, 15f * u), Offset(12f * u, 21f * u), 2f * u, StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun SetupRow(
    status: StepStatus,
    title: String,
    body: String,
    content: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 16.dp)
    ) {
        StatusBadge(status)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text)
            Spacer(Modifier.height(2.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = ClaudeColors.TextMuted)
            if (content != null) content()
        }
    }
}

@Composable
private fun StatusBadge(status: StepStatus) {
    Crossfade(targetState = status, label = "badge") { s ->
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            when (s) {
                StepStatus.Done -> Box(
                    Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(ClaudeColors.Success.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ui_check), "Done", tint = ClaudeColors.Success, modifier = Modifier.size(16.dp))
                }
                StepStatus.Todo -> Box(
                    Modifier
                        .size(26.dp)
                        .border(1.5.dp, ClaudeColors.Coral.copy(alpha = 0.7f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(ClaudeColors.Coral)
                    )
                }
                StepStatus.Warn -> Box(
                    Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(ClaudeColors.Amber.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(R.drawable.ui_error), "Needs attention", tint = ClaudeColors.Amber, modifier = Modifier.size(18.dp))
                }
                StepStatus.Busy -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = ClaudeColors.Peach,
                    strokeWidth = 2.dp,
                )
                StepStatus.Info -> Icon(
                    painterResource(R.drawable.ui_info),
                    contentDescription = null,
                    tint = ClaudeColors.TextFaint,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun ActionButton(label: String, tonal: Boolean = false, onClick: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    if (tonal) {
        FilledTonalButton(
            onClick = onClick,
            colors = ButtonDefaults.filledTonalButtonColors(
                containerColor = ClaudeColors.CardHighest,
                contentColor = ClaudeColors.Text,
            ),
        ) { Text(label) }
    } else {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = Color.White),
        ) { Text(label) }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    body: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                color = if (enabled) ClaudeColors.Text else ClaudeColors.TextFaint,
            )
            Spacer(Modifier.height(2.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = ClaudeColors.TextMuted)
        }
        Spacer(Modifier.width(16.dp))
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = ClaudeColors.Coral,
                checkedBorderColor = ClaudeColors.Coral,
                uncheckedThumbColor = ClaudeColors.TextFaint,
                uncheckedTrackColor = ClaudeColors.CardHigh,
                uncheckedBorderColor = ClaudeColors.Outline,
            ),
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = ClaudeColors.Coral,
    unfocusedBorderColor = ClaudeColors.Outline,
    focusedLabelColor = ClaudeColors.Coral,
    cursorColor = ClaudeColors.Coral,
    focusedTextColor = ClaudeColors.Text,
    unfocusedTextColor = ClaudeColors.Text,
)

// ---------------------------------------------------------------------------------------------
// Setup rows

@Composable
private fun ShizukuRow(
    status: ShellStatus,
    hotwordOn: Boolean,
    onInstall: () -> Unit,
    onOpen: () -> Unit,
    onGrant: () -> Unit,
) {
    when (status) {
        ShellStatus.NOT_INSTALLED -> SetupRow(
            StepStatus.Todo,
            "Install Shizuku",
            "Shizuku lets Claude Phone hear “Hey Google” the same way Gemini does, without root.",
        ) { ActionButton("Get Shizuku", onClick = onInstall) }

        ShellStatus.NOT_RUNNING -> SetupRow(
            StepStatus.Todo,
            "Start Shizuku",
            "Open Shizuku and start it with Wireless debugging. Android stops it on every reboot, so start it " +
                "again after restarting. Until then, Gemini answers as usual.",
        ) { ActionButton("Open Shizuku", onClick = onOpen) }

        ShellStatus.NO_PERMISSION -> SetupRow(
            StepStatus.Todo,
            "Allow Claude Phone in Shizuku",
            "Shizuku is running. Give Claude Phone access so it can watch for “Hey Google”.",
        ) { ActionButton("Allow", onClick = onGrant) }

        ShellStatus.CONNECTING -> SetupRow(
            StepStatus.Busy,
            "Connecting to Shizuku",
            "Starting the helper…",
        )

        ShellStatus.READY -> if (hotwordOn) {
            SetupRow(StepStatus.Busy, "Shizuku connected", "Arming the “Hey Google” watch…")
        } else {
            SetupRow(StepStatus.Info, "Shizuku connected", "“Hey Google” takeover is off. Turn it on below.")
        }

        ShellStatus.WATCHING -> SetupRow(
            StepStatus.Done,
            "Listening for “Hey Google”",
            "Shizuku is running and Claude takes over the hotword.",
        )
    }
}

@Composable
private fun RebootRow(shizukuUp: Boolean, onOpenShizuku: () -> Unit, onOpenDeveloper: () -> Unit) {
    if (shizukuUp) {
        SetupRow(StepStatus.Info, "Survive reboots", "Pair Shizuku once to restart it from the phone.")
        return
    }
    SetupRow(
        StepStatus.Info,
        "Survive reboots",
        "Android stops Shizuku on every reboot. Pair it once and you can restart it from the phone, no computer.\n\n" +
            "1. In Shizuku, tap \u201cStart via Wireless debugging\u201d, then Pairing.\n" +
            "2. In Developer options, open Wireless debugging and tap \u201cPair device with pairing code\u201d.\n" +
            "3. Type the code into Shizuku\u2019s notification.\n\n" +
            "After a reboot: connect to Wi-Fi, tap the \u201cClaude Phone is off\u201d notification, then tap Start.",
    ) {
        ActionButton("Open Shizuku", tonal = true, onClick = onOpenShizuku)
        ActionButton("Open Developer options", tonal = true, onClick = onOpenDeveloper)
    }
}

/**
 * The Anthropic API key. In setup (key missing) it's a step with the entry field open; under Connected
 * (key saved) it's a compact row whose Replace opens the same field, with Remove beside Save.
 */
@Composable
private fun ApiKeyRow(
    hasKey: Boolean,
    inConnected: Boolean = false,
    onSave: (String) -> Unit,
    onRemove: () -> Unit,
    onGetKey: () -> Unit,
) {
    // Never rememberSaveable: the key must not end up in the saved-state bundle.
    var input by remember { mutableStateOf("") }
    var editing by remember(hasKey) { mutableStateOf(!hasKey) }
    val focus = LocalFocusManager.current

    fun save() {
        val key = input.trim()
        if (key.isEmpty()) return
        onSave(key)
        input = ""
        editing = false
        focus.clearFocus()
    }

    fun cancel() {
        input = ""
        editing = false
        focus.clearFocus()
    }

    if (inConnected) {
        Column(Modifier.fillMaxWidth()) {
            LinkRow(
                title = "Anthropic API key",
                body = if (hasKey) "Saved, encrypted on this phone" else "Not saved",
                action = if (editing) "Cancel" else "Replace",
                clickLabel = if (editing) "Cancel" else "Replace the API key",
                expanded = editing,
                glyph = { GlyphBubble(Glyph.Key, ClaudeColors.Peach) },
                onClick = { if (editing) cancel() else editing = true },
            )
            AnimatedVisibility(
                visible = editing,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
                    ApiKeyField(input, hasKey, onChange = { input = it }, onDone = { save() })
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(
                            onClick = { save() },
                            enabled = input.trim().isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                        ) { Text("Save") }
                        TextButton(onClick = onGetKey) { Text("Get a key", color = ClaudeColors.Peach) }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = onRemove) { Text("Remove", color = ClaudeColors.Error) }
                    }
                }
            }
        }
        return
    }

    SetupRow(
        status = if (hasKey) StepStatus.Done else StepStatus.Todo,
        title = "Anthropic API key",
        body = if (hasKey) {
            "Saved and encrypted on this phone. It’s never shown again."
        } else {
            "Claude Phone talks to Claude with your own API key, stored encrypted on this phone."
        },
    ) {
        AnimatedVisibility(
            visible = editing,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column {
                Spacer(Modifier.height(12.dp))
                ApiKeyField(input, hasKey, onChange = { input = it }, onDone = { save() })
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { save() },
                        enabled = input.trim().isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                    ) { Text("Save") }
                    if (hasKey) {
                        TextButton(onClick = { cancel() }) {
                            Text("Cancel", color = ClaudeColors.TextMuted)
                        }
                    } else {
                        TextButton(onClick = onGetKey) { Text("Get a key", color = ClaudeColors.Peach) }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = !editing && hasKey,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Row(
                Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilledTonalButton(
                    onClick = { editing = true },
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = ClaudeColors.CardHighest,
                        contentColor = ClaudeColors.Text,
                    ),
                ) { Text("Replace") }
                TextButton(onClick = onRemove) { Text("Remove", color = ClaudeColors.Error) }
            }
        }
    }
}

@Composable
private fun ApiKeyField(input: String, hasKey: Boolean, onChange: (String) -> Unit, onDone: () -> Unit) {
    OutlinedTextField(
        value = input,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(if (hasKey) "New API key" else "API key") },
        placeholder = { Text("sk-ant-…") },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        shape = RoundedCornerShape(14.dp),
        colors = fieldColors(),
    )
    val trimmed = input.trim()
    if (trimmed.isNotEmpty() && !trimmed.startsWith("sk-ant-")) {
        Text(
            "Anthropic keys usually start with sk-ant-",
            style = MaterialTheme.typography.bodySmall,
            color = ClaudeColors.Amber,
            modifier = Modifier.padding(top = 6.dp, start = 4.dp),
        )
    }
}

@Composable
private fun PermissionsRow(
    missing: List<String>,
    blocked: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val labels = missing.map(::permissionLabel).distinct()
    SetupRow(
        status = if (missing.isEmpty()) StepStatus.Done else StepStatus.Todo,
        title = "Phone permissions",
        body = if (missing.isEmpty()) {
            "Microphone, calls, texts, contacts, calendar, photos, camera, notifications, call history and location are allowed. Claude confirms out loud before calling or texting anyone."
        } else {
            "Still needed: ${labels.joinToString(", ")}. Claude confirms out loud before calling or texting anyone."
        },
    ) {
        if (missing.isNotEmpty()) {
            if (blocked) {
                ActionButton("Open settings", tonal = true, onClick = onOpenSettings)
            } else {
                ActionButton("Allow", onClick = onRequest)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Models and voice

/** Two plain-named rows; tapping one opens its model ID for editing. */
@Composable
private fun ModelsSection(prefs: Prefs, onSaved: () -> Unit) {
    var savedFast by remember { mutableStateOf(prefs.fastModel) }
    var savedSmart by remember { mutableStateOf(prefs.smartModel) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }

    ModelRow(
        title = "Quick answers",
        saved = savedFast,
        default = Prefs.DEFAULT_FAST,
        editing = editing == "fast",
        onToggle = { editing = if (editing == "fast") null else "fast" },
    ) { id ->
        prefs.fastModel = id
        savedFast = id
        editing = null
        onSaved()
    }
    RowDivider()
    ModelRow(
        title = "Hard questions and web search",
        saved = savedSmart,
        default = Prefs.DEFAULT_SMART,
        editing = editing == "smart",
        onToggle = { editing = if (editing == "smart") null else "smart" },
    ) { id ->
        prefs.smartModel = id
        savedSmart = id
        editing = null
        onSaved()
    }
}

@Composable
private fun ModelRow(
    title: String,
    saved: String,
    default: String,
    editing: Boolean,
    onToggle: () -> Unit,
    onSave: (String) -> Unit,
) {
    var value by rememberSaveable(editing, saved) { mutableStateOf(saved) }
    val focus = LocalFocusManager.current
    val trimmed = value.trim()
    Column(Modifier.fillMaxWidth()) {
        LinkRow(
            title = title,
            body = modelLabel(saved),
            action = if (editing) "Cancel" else null,
            clickLabel = if (editing) "Cancel" else "Change the model",
            expanded = editing,
            onClick = { focus.clearFocus(); onToggle() },
        )
        AnimatedVisibility(
            visible = editing,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 16.dp)) {
                ModelField(label = "Model ID", value = value, imeAction = ImeAction.Done) { value = it }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { focus.clearFocus(); onSave(trimmed) },
                        enabled = trimmed.isNotBlank() && trimmed != saved,
                        colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                    ) { Text("Save") }
                    val isDefault = saved == default
                    TextButton(
                        onClick = { focus.clearFocus(); onSave(default) },
                        enabled = !isDefault,
                    ) { Text("Reset to default", color = if (isDefault) ClaudeColors.TextFaint else ClaudeColors.Peach) }
                }
            }
        }
    }
}

@Composable
private fun ModelField(label: String, value: String, imeAction: ImeAction, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.replace("\n", "")) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label) },
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        shape = RoundedCornerShape(14.dp),
        colors = fieldColors(),
    )
}

/** The current voice as one row (Change opens the picker inline), then the speaking speed. */
@Composable
private fun VoiceSection(prefs: Prefs) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rate by remember { mutableFloatStateOf(prefs.speechRate) }
    var previewing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(prefs.voiceName) }
    var picking by rememberSaveable { mutableStateOf(false) }

    fun preview(voiceName: String? = selected) {
        if (previewing) return
        prefs.speechRate = rate
        previewing = true
        val saved = prefs.voiceName
        prefs.voiceName = voiceName
        scope.launch {
            val speaker = Speaker(context.applicationContext)
            try {
                speaker.say("Hi, I'm Claude. It's 12:32, and it's 58 degrees and cloudy.")
                val started = withTimeoutOrNull(4_000) { speaker.speaking.first { it } } != null
                if (started) withTimeoutOrNull(15_000) { speaker.awaitIdle() }
            } finally {
                speaker.release()
                prefs.voiceName = saved
                previewing = false
            }
        }
    }

    fun pick(name: String?) {
        selected = name
        prefs.voiceName = name
        preview(name)
    }

    val (voiceTitle, voiceDetail) = voiceSummary(selected)
    LinkRow(
        title = voiceTitle,
        body = voiceDetail,
        action = if (picking) "Done" else "Change",
        clickLabel = if (picking) "Close the voice list" else "Change the voice",
        expanded = picking,
        onClick = { picking = !picking },
    )
    AnimatedVisibility(
        visible = picking,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        // Composed only while open, so the TTS engine that lists voices runs only then.
        VoicePicker(
            selected = selected,
            previewing = previewing,
            onPick = { pick(it) },
            onPreview = { preview(it) },
            onSelectionGone = { selected = null; prefs.voiceName = null },
        )
    }
    RowDivider()
    Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Speaking speed", style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text, modifier = Modifier.weight(1f))
            Text(
                String.format(Locale.US, "%.2f×", rate),
                style = ROW_ACTION_LARGE,
                color = ClaudeColors.Peach,
            )
        }
        Slider(
            value = rate,
            onValueChange = { rate = (Math.round(it * 20f) / 20f).coerceIn(0.7f, 1.6f) },
            valueRange = 0.7f..1.6f,
            onValueChangeFinished = { prefs.speechRate = rate },
            modifier = Modifier.semantics { contentDescription = "Speaking speed" },
            colors = SliderDefaults.colors(
                thumbColor = ClaudeColors.Coral,
                activeTrackColor = ClaudeColors.Coral,
                inactiveTrackColor = ClaudeColors.CardHighest,
            ),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Slower", style = MaterialTheme.typography.labelMedium, color = ClaudeColors.TextFaint)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { preview() }, enabled = !previewing) {
                Icon(
                    painterResource(R.drawable.ui_play),
                    contentDescription = null,
                    tint = if (previewing) ClaudeColors.TextFaint else ClaudeColors.Peach,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(if (previewing) "Playing…" else "Preview", color = if (previewing) ClaudeColors.TextFaint else ClaudeColors.Peach)
            }
            Spacer(Modifier.weight(1f))
            Text("Faster", style = MaterialTheme.typography.labelMedium, color = ClaudeColors.TextFaint)
        }
    }
}

/** "en-us-x-sfg-network" -> ("Ava", "Female · US · Online"). Read from the name, no TTS engine needed. */
private fun voiceSummary(name: String?): Pair<String, String> {
    if (name == null) return "Automatic" to "Best offline US voice"
    val parts = name.split('-')
    val code = parts.getOrNull(3)?.lowercase(Locale.US) ?: return name to ""
    val info = voiceInfo(code)
    val mode = when {
        name.endsWith("network") -> "Online"
        name.endsWith("local") -> "Offline"
        else -> null
    }
    val country = parts.getOrNull(1)?.uppercase(Locale.US)
    return info.name to listOfNotNull(info.gender, country?.let(::regionName), mode).joinToString(" · ")
}

@Composable
private fun VoicePicker(
    selected: String?,
    previewing: Boolean,
    onPick: (String?) -> Unit,
    onPreview: (String?) -> Unit,
    onSelectionGone: () -> Unit,
) {
    val context = LocalContext.current
    // The TTS init callback fires later: read the live selection, not the one at effect start.
    val liveSelected by androidx.compose.runtime.rememberUpdatedState(selected)
    val liveSelectionGone by androidx.compose.runtime.rememberUpdatedState(onSelectionGone)
    // Google lists most voices twice, on-device and online; one row per voice with a switch between the two.
    var voices by remember { mutableStateOf<List<VoiceChoice>>(emptyList()) }
    var region by remember { mutableStateOf("US") }
    var missing by remember { mutableStateOf<Set<String>>(emptySet()) }
    var regionsSeen by remember { mutableStateOf<Set<String>>(emptySet()) }
    // Re-read the voice list when the user comes back from Google's download screen.
    var reloadKey by remember { mutableStateOf(0) }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        var left = false
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP) left = true
            if (e == androidx.lifecycle.Lifecycle.Event.ON_START && left) { left = false; reloadKey++ }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val online = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    androidx.compose.runtime.DisposableEffect(reloadKey) {
        var engine: android.speech.tts.TextToSpeech? = null
        engine = android.speech.tts.TextToSpeech(context.applicationContext) { status ->
            if (status == android.speech.tts.TextToSpeech.SUCCESS) {
                val english = runCatching { engine?.voices.orEmpty() }.getOrDefault(emptySet())
                    .filter { v -> v.name.contains("-x-") && (v.locale?.language to v.locale?.country) in SHOWN_VOICE_LOCALES }
                missing = english.filter { it.features.orEmpty().contains(android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                    .map { it.locale.country }.toSet()
                regionsSeen = english.map { it.locale.country }.toSet()
                val all = english.filter { !it.features.orEmpty().contains(android.speech.tts.TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                voices = all.groupBy { it.locale.country to voiceCode(it) }.map { (key, group) ->
                    VoiceChoice(
                        code = key.second,
                        country = key.first,
                        offline = group.firstOrNull { !it.isNetworkConnectionRequired }?.name,
                        online = group.firstOrNull { it.isNetworkConnectionRequired }?.name,
                    )
                }.sortedWith(compareBy({ voiceInfo(it.code).gender ?: "z" }, { voiceInfo(it.code).name }))
                val current = liveSelected
                val row = current?.let { c -> voices.firstOrNull { it.offline == c || it.online == c } }
                if (current != null && row == null) liveSelectionGone()
                row?.let { region = it.country; online[it.key] = it.online == current }
            }
        }
        onDispose { runCatching { engine?.shutdown() } }
    }

    fun variant(v: VoiceChoice): String = if (online[v.key] == true) v.online ?: v.offline!! else v.offline ?: v.online!!

    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp)) {
        Text(
            "Tap a voice to use it, or Play to just hear it. Offline answers faster and works with no signal; online can sound more natural.",
            style = MaterialTheme.typography.bodySmall,
            color = ClaudeColors.TextFaint,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        val regions = REGIONS.filter { (c, _) -> c in regionsSeen }
        if (regions.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 6.dp)) {
                regions.forEach { (code, label) ->
                    Chip(label, region == code) { region = code }
                }
            }
        }
        if (region == "US") {
            VoiceRow("Automatic", "Best offline US voice", selected == null, !previewing, null, onPlay = { onPreview(null) }) { onPick(null) }
        }
        voices.filter { it.country == region }.forEach { v ->
            val info = voiceInfo(v.code)
            val chosen = selected != null && (selected == v.offline || selected == v.online)
            val switch: (@Composable () -> Unit)? = if (v.offline != null && v.online != null) {
                {
                    Row(Modifier.padding(top = 4.dp)) {
                        Chip("Offline", online[v.key] != true, small = true) {
                            online[v.key] = false
                            if (chosen) onPick(v.offline) else onPreview(v.offline)
                        }
                        Chip("Online", online[v.key] == true, small = true) {
                            online[v.key] = true
                            if (chosen) onPick(v.online) else onPreview(v.online)
                        }
                    }
                }
            } else null
            val detail = listOfNotNull(info.gender, regionName(v.country), if (switch == null) (if (v.offline != null) "offline only" else "online only") else null)
                .joinToString(" · ")
            VoiceRow(info.name, detail, chosen, !previewing, switch, onPlay = { onPreview(variant(v)) }) { onPick(variant(v)) }
        }
        if (region in missing) {
            val none = voices.none { it.country == region }
            Text(
                if (none) "${regionName(region)} voices aren't downloaded yet. Download them in Google's speech settings (pick English (${regionName(region)})), then come back."
                else "More ${regionName(region)} voices are available to download.",
                style = MaterialTheme.typography.bodySmall,
                color = ClaudeColors.TextMuted,
                modifier = Modifier.padding(top = 6.dp),
            )
            TextButton(onClick = {
                runCatching {
                    context.startActivity(
                        Intent(android.speech.tts.TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
                            .setPackage("com.google.android.tts")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }.onFailure {
                    runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            }) {
                Text("Download ${regionName(region)} voices", color = ClaudeColors.Peach)
            }
        }
    }
}

private data class VoiceChoice(val code: String, val country: String, val offline: String?, val online: String?) {
    val key get() = "$country-$code"
}
private data class VoiceInfo(val name: String, val gender: String?)

private val REGIONS = listOf("US" to "US", "AU" to "Australia", "JP" to "Japanese")
private val SHOWN_VOICE_LOCALES = setOf("en" to "US", "en" to "AU", "ja" to "JP")

private fun regionName(country: String): String =
    REGIONS.firstOrNull { it.first == country }?.second ?: Locale("en", country).displayCountry

/** "en-us-x-iol-local" -> "iol": the part Google uses to tell its voices apart. */
private fun voiceCode(v: android.speech.tts.Voice): String =
    v.name.split('-').getOrNull(3)?.lowercase(Locale.US) ?: v.name

/** Google's TTS reports no name or gender, so label its known voice codes. Unknown codes keep the code. */
private fun voiceInfo(code: String): VoiceInfo = when (code) {
    "sfg" -> VoiceInfo("Ava", "Female"); "iob" -> VoiceInfo("Iris", "Female"); "iog" -> VoiceInfo("Grace", "Female")
    "tpc" -> VoiceInfo("Claire", "Female"); "tpf" -> VoiceInfo("Fiona", "Female")
    "iol" -> VoiceInfo("Leo", "Male"); "iom" -> VoiceInfo("Miles", "Male"); "tpd" -> VoiceInfo("Dan", "Male")
    "gba" -> VoiceInfo("Amelia", "Female"); "gbc" -> VoiceInfo("Charlotte", "Female"); "gbg" -> VoiceInfo("Georgia", "Female")
    "gbb" -> VoiceInfo("Ben", "Male"); "gbd" -> VoiceInfo("David", "Male"); "rjs" -> VoiceInfo("Rhys", "Male")
    "tfn" -> VoiceInfo("Tobi", null); "ena" -> VoiceInfo("Asha", null); "enc" -> VoiceInfo("Kavya", null)
    "aua" -> VoiceInfo("Abby", "Female"); "auc" -> VoiceInfo("Chloe", "Female")
    "aub" -> VoiceInfo("Jack", "Male"); "aud" -> VoiceInfo("Lachlan", "Male")
    "ahp" -> VoiceInfo("Priya", "Female"); "cxx" -> VoiceInfo("Anjali", "Female"); "ene" -> VoiceInfo("Neha", "Female")
    "end" -> VoiceInfo("Arjun", "Male")
    else -> VoiceInfo("Voice ${code.uppercase(Locale.US)}", null)
}

@Composable
private fun Chip(label: String, on: Boolean, small: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .padding(end = 8.dp)
            .clip(RoundedCornerShape(50))
            .background(if (on) ClaudeColors.Coral else ClaudeColors.Outline)
            .toggleable(value = on, role = Role.Tab, onValueChange = { onClick() })
            .padding(horizontal = if (small) 10.dp else 14.dp, vertical = if (small) 3.dp else 6.dp),
    ) {
        Text(
            label,
            style = if (small) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelLarge,
            color = if (on) ClaudeColors.Ink else ClaudeColors.TextMuted,
        )
    }
}

@Composable
private fun VoiceRow(label: String, detail: String, chosen: Boolean, enabled: Boolean, extra: (@Composable () -> Unit)?, onPlay: () -> Unit, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (chosen) ClaudeColors.CardHighest else androidx.compose.ui.graphics.Color.Transparent)
            .toggleable(value = chosen, enabled = enabled, role = Role.RadioButton, onValueChange = { onClick() })
            .padding(start = 10.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .border(2.dp, if (chosen) ClaudeColors.Coral else ClaudeColors.TextFaint, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (chosen) Box(Modifier.size(9.dp).clip(CircleShape).background(ClaudeColors.Coral))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = if (chosen) ClaudeColors.Text else ClaudeColors.TextMuted)
            Text(detail, style = MaterialTheme.typography.labelMedium, color = ClaudeColors.TextFaint)
            extra?.invoke()
        }
        TextButton(onClick = onPlay, enabled = enabled) {
            Text("Play", color = ClaudeColors.Peach)
        }
    }
}

/** How long a new "Hey Google" keeps the last conversation going. */
@Composable
private fun FollowUpRow(prefs: Prefs) {
    var minutes by remember { mutableStateOf(prefs.followUpMinutes) }
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 10.dp)) {
        Text("Pick up where you left off", style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text)
        Spacer(Modifier.height(2.dp))
        Text(
            "A new “Hey Google” within this long continues the last chat. Say “start over” to clear it.",
            style = MaterialTheme.typography.bodyMedium,
            color = ClaudeColors.TextMuted,
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup()
                .semantics { contentDescription = "Follow-up window" },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(0 to "Off", 2 to "2 min", 5 to "5 min", 10 to "10 min", 30 to "30 min").forEach { (m, label) ->
                OptionChip(label, minutes == m) {
                    minutes = m
                    prefs.followUpMinutes = m
                    if (m == 0) lol.fucking.phone.brain.RecentConversation.clear()
                }
            }
        }
    }
}

/** 36dp pill from the mockup, laid out in a 48dp touch target. */
@Composable
private fun OptionChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .minimumInteractiveComponentSize()
            .height(36.dp)
            .clip(RoundedCornerShape(percent = 50))
            .then(
                if (selected) Modifier.background(ClaudeColors.Coral)
                else Modifier.border(1.dp, ClaudeColors.Outline, RoundedCornerShape(percent = 50))
            )
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = ROW_ACTION, color = if (selected) ON_CORAL else ClaudeColors.TextMuted)
    }
}

/** Spotify under Connected: one row, with Manage (connected) or Set up (not yet) opening the details. */
@Composable
private fun SpotifyRow(prefs: Prefs, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var clientId by remember { mutableStateOf(prefs.spotifyClientId.orEmpty()) }
    var connectedAs by remember { mutableStateOf(if (Spotify.isConnected(prefs)) prefs.spotifyAccountName ?: "Spotify" else null) }
    var busy by remember { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf(false) }
    val connected = connectedAs != null

    LinkRow(
        title = "Spotify",
        body = when {
            busy -> "Connecting…"
            connected -> "Connected · plays without opening"
            else -> "Not connected · play songs on request"
        },
        action = when {
            open -> "Done"
            connected -> "Manage"
            else -> "Set up"
        },
        clickLabel = when {
            open -> "Close Spotify settings"
            connected -> "Manage Spotify"
            else -> "Set up Spotify"
        },
        expanded = open,
        glyph = { GlyphBubble(Glyph.Spotify, if (connected) ClaudeColors.Success else ClaudeColors.TextMuted) },
        onClick = { focus.clearFocus(); open = !open },
    )
    AnimatedVisibility(
        visible = open,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
    ) {
        Column(Modifier.padding(start = GLYPH_INSET, end = 20.dp, bottom = 16.dp)) {
            if (connected) {
                Text(
                    "Signed in as $connectedAs. \"Play …\" on Spotify searches and plays without opening Spotify. Needs Premium.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ClaudeColors.TextMuted,
                )
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = {
                    Spotify.disconnect(prefs)
                    connectedAs = null
                    open = false
                    onMessage("Spotify disconnected")
                }) { Text("Disconnect", color = ClaudeColors.Error) }
            } else {
                Text(
                    "Make a free Spotify developer app (Web API, redirect URI below), paste its Client ID, then connect. Needs Premium.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ClaudeColors.TextMuted,
                )
                Spacer(Modifier.height(10.dp))
                Text("Redirect URI", style = MaterialTheme.typography.labelMedium, color = ClaudeColors.TextFaint)
                Text(
                    Spotify.REDIRECT_URI,
                    style = MaterialTheme.typography.bodyMedium,
                    color = ClaudeColors.Text,
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .clickable(onClickLabel = "Copy the redirect URI") {
                            val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("Redirect URI", Spotify.REDIRECT_URI))
                            onMessage("Redirect URI copied")
                        }
                        .padding(vertical = 12.dp),
                )
                OutlinedTextField(
                    value = clientId,
                    onValueChange = { clientId = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Client ID") },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Ascii,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    shape = RoundedCornerShape(14.dp),
                    colors = fieldColors(),
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            focus.clearFocus()
                            prefs.spotifyClientId = clientId
                            busy = true
                            scope.launch {
                                val r = Spotify.signIn(context, prefs)
                                busy = false
                                when (r) {
                                    is Spotify.SignIn.Done -> {
                                        connectedAs = r.name
                                        open = false
                                        context.tryStart(
                                            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                        )
                                        onMessage("Spotify connected")
                                    }
                                    is Spotify.SignIn.Failed -> onMessage(r.reason)
                                }
                            }
                        },
                        enabled = clientId.length >= 16 && !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = ON_CORAL, strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text("Connect")
                    }
                    TextButton(onClick = { context.tryStart(Intent(Intent.ACTION_VIEW, Uri.parse(Spotify.DASHBOARD_URL))) }) {
                        Text("Open dashboard", color = ClaudeColors.Peach)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Privacy and debugging

/** What the on-device conversation log is, and a confirmed way to wipe it. */
@Composable
private fun ConversationLogRows(onDeleted: (Int) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp)) {
        Text("Conversation log", style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text)
        Spacer(Modifier.height(2.dp))
        Text(
            "Kept 30 days on this phone only, for fixing problems.",
            style = MaterialTheme.typography.bodyMedium,
            color = ClaudeColors.TextMuted,
        )
    }
    RowDivider()
    TextButton(
        onClick = { confirm = true },
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp),
        shape = RectangleShape,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Text(
            "Delete the log",
            style = MaterialTheme.typography.titleMedium,
            color = ClaudeColors.Error,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Delete the conversation log?") },
            text = { Text("Every saved conversation is removed from this phone. This can’t be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) { deleteConversationLog(context) }
                        onDeleted(deleted)
                    }
                }) { Text("Delete", color = ClaudeColors.Error) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text("Cancel", color = ClaudeColors.TextMuted) }
            },
            containerColor = ClaudeColors.CardHigh,
            titleContentColor = ClaudeColors.Text,
            textContentColor = ClaudeColors.TextMuted,
        )
    }
}

/** Deletes everything in files/convlog (the folder stays, ConvLog writes into it). Returns how many entries went. */
private fun deleteConversationLog(context: Context): Int =
    File(context.filesDir, "convlog").listFiles().orEmpty().count { runCatching { it.deleteRecursively() }.getOrDefault(false) }


/** Texts and calls: which line each uses, then the Google Messages bridge. */
@Composable
private fun TextsAndCallsRows(prefs: Prefs) {
    val context = LocalContext.current
    val lines = remember { lol.fucking.phone.tools.Lines.list(context) }
    var smsSub by remember { mutableStateOf(prefs.smsSubId) }
    var callSub by remember { mutableStateOf(prefs.callSubId) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    LineRow(
        title = "Send texts from",
        lines = lines,
        chosen = smsSub,
        open = open == "sms",
        onToggle = { open = if (open == "sms") null else "sms" },
        onChoose = { smsSub = it; prefs.smsSubId = it },
    )
    RowDivider()
    LineRow(
        title = "Make calls from",
        lines = lines,
        chosen = callSub,
        open = open == "call",
        onToggle = { open = if (open == "call") null else "call" },
        onChoose = { callSub = it; prefs.callSubId = it },
    )
    RowDivider()
    BridgeRow(prefs, open = open == "bridge", onToggle = { open = if (open == "bridge") null else "bridge" })
}

/** One line choice: the current pick as a row, Change opens the choices as chips. */
@Composable
private fun LineRow(
    title: String,
    lines: List<lol.fucking.phone.tools.Line>,
    chosen: Int,
    open: Boolean,
    onToggle: () -> Unit,
    onChoose: (Int) -> Unit,
) {
    val options = listOf(-1 to "Phone's default") + lines.map { it.subId to it.name }
    val current = options.firstOrNull { it.first == chosen }?.second ?: "Phone's default"
    Column(Modifier.fillMaxWidth()) {
        LinkRow(
            title = title,
            body = current,
            action = if (open) "Done" else "Change",
            expanded = open,
            onClick = onToggle,
        )
        AnimatedVisibility(
            visible = open,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp)) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    options.forEach { (id, label) -> OptionChip(label, chosen == id) { onChoose(id) } }
                }
                if (lines.isEmpty()) {
                    Text(
                        "Allow phone access to see your lines by name.",
                        style = MaterialTheme.typography.bodySmall,
                        color = ClaudeColors.TextFaint,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }
    }
}

/** The Google Messages bridge: one row with its live status; Manage opens the address and token. */
@Composable
private fun BridgeRow(prefs: Prefs, open: Boolean, onToggle: () -> Unit) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    var url by remember { mutableStateOf(prefs.bridgeUrl ?: lol.fucking.phone.BuildConfig.DEFAULT_BRIDGE_URL) }
    var token by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf(prefs.bridgeToken != null) }
    var checks by remember { mutableStateOf(0) }
    // One health check when Settings opens (and after saving), never a loop.
    var link by remember { mutableStateOf<lol.fucking.phone.tools.BridgeClient.Link?>(null) }
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(saved, checks) {
        if (!saved) { link = null; return@LaunchedEffect }
        checking = true
        link = withContext(Dispatchers.IO) { lol.fucking.phone.tools.BridgeClient.link(context) }
        checking = false
    }
    val (status, tint) = when {
        !saved -> "Not set up · texts go as SMS" to ClaudeColors.TextMuted
        checking -> "Checking…" to ClaudeColors.TextMuted
        link == lol.fucking.phone.tools.BridgeClient.Link.Connected -> "Connected · texts go as RCS" to ClaudeColors.Success
        link == lol.fucking.phone.tools.BridgeClient.Link.Reconnecting -> "Reconnecting · SMS until it's back" to ClaudeColors.Amber
        link == lol.fucking.phone.tools.BridgeClient.Link.NeedsRepair -> "Signed out · needs re-pairing" to ClaudeColors.Error
        else -> "Can't reach it · texts go as SMS" to ClaudeColors.Amber
    }
    Column(Modifier.fillMaxWidth()) {
        LinkRow(
            title = "Google Messages bridge",
            body = status,
            action = when {
                open -> "Done"
                saved -> "Manage"
                else -> "Set up"
            },
            expanded = open,
            glyph = { GlyphBubble(Glyph.Chat, tint) },
            onClick = { focus.clearFocus(); onToggle() },
        )
        AnimatedVisibility(
            visible = open,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            Column(Modifier.padding(start = GLYPH_INSET, end = 20.dp, bottom = 16.dp)) {
                Text(
                    "Sends texts and photos as RCS from your chosen line and reads what you receive. " +
                        if (link == lol.fucking.phone.tools.BridgeClient.Link.NeedsRepair) "Re-pair it from your computer with tools\\repair-bridge.ps1." else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = ClaudeColors.TextMuted,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Address") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    shape = RoundedCornerShape(14.dp),
                    colors = fieldColors(),
                )
                Spacer(Modifier.height(10.dp))
                SecretField(token, label = if (saved) "New token (blank keeps it)" else "Token") { token = it }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            focus.clearFocus()
                            prefs.bridgeUrl = url
                            if (token.isNotBlank()) prefs.bridgeToken = token
                            token = ""
                            saved = prefs.bridgeToken != null
                            checks++
                        },
                        enabled = url.startsWith("https://") && (token.isNotBlank() || saved),
                        colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
                    ) { Text("Save") }
                    if (saved) TextButton(onClick = { checks++ }) { Text("Check again", color = ClaudeColors.Peach) }
                }
            }
        }
    }
}

@Composable
private fun SecretField(value: String, label: String, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        shape = RoundedCornerShape(14.dp),
        colors = fieldColors(),
    )
}

// ---------------------------------------------------------------------------------------------
// MCP servers

/** The bridge's texts tools as a switch, every server the user added, and a row to add one. */
@Composable
private fun McpSection(prefs: Prefs, onMessage: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bridgeSet = remember { lol.fucking.phone.tools.BridgeClient.configured(context) }
    var mcpTexts by remember { mutableStateOf(prefs.mcpTexts) }
    var servers by remember { mutableStateOf(prefs.mcpServers) }
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    // Tool counts from the last check; refreshed whenever a server is saved or switched on.
    var counts by remember { mutableStateOf(mapOf<String, Int?>()) }
    fun count(id: String) = counts[id] ?: lol.fucking.phone.tools.McpTools.cachedCount(context, id)
    fun check(id: String, after: (Result<Int>) -> Unit = {}) {
        scope.launch {
            val r = withContext(Dispatchers.IO) { lol.fucking.phone.tools.McpTools.check(context, id) }
            counts = counts + (id to r.getOrNull())
            after(r)
        }
    }

    // Servers like Todoist want their own sign-in (no pasted token): open it in the browser, then
    // come back here and fetch the tool list.
    var signingIn by remember { mutableStateOf<String?>(null) }
    fun signIn(id: String, name: String, url: String) {
        signingIn = id
        scope.launch {
            val r = lol.fucking.phone.tools.McpAuth.signIn(context, id, url)
            signingIn = null
            context.tryStart(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            when (r) {
                is lol.fucking.phone.tools.McpAuth.SignIn.Done ->
                    check(id) { c -> onMessage(c.fold({ "$name signed in: $it tools" }, { "Signed in, but couldn't reach $name" })) }
                is lol.fucking.phone.tools.McpAuth.SignIn.Failed -> onMessage(r.reason)
            }
        }
    }
    fun connect(id: String, name: String, url: String, pastedToken: Boolean) {
        scope.launch {
            val needsSignIn = !pastedToken && withContext(Dispatchers.IO) { lol.fucking.phone.tools.McpAuth.discover(url) } != null
            if (needsSignIn) signIn(id, name, url)
            else check(id) { r -> onMessage(r.fold({ "$name: $it tools" }, { "Couldn't reach $name" })) }
        }
    }

    ToggleRow(
        title = "Texts from the bridge",
        body = when {
            !bridgeSet -> "Set up the Google Messages bridge first."
            mcpTexts -> count(lol.fucking.phone.tools.McpTools.BRIDGE_ID)?.let { "On · reads texts and photos ($it tools)" } ?: "On · reads texts and photos"
            else -> "Read texts and photos through the bridge's MCP. Sending still uses the card here."
        },
        checked = mcpTexts && bridgeSet,
        enabled = bridgeSet,
    ) { on ->
        mcpTexts = on
        prefs.mcpTexts = on
        if (on) check(lol.fucking.phone.tools.McpTools.BRIDGE_ID)
    }
    servers.forEach { server ->
        RowDivider(GLYPH_INSET)
        val n = count(server.id)
        val inUse = lol.fucking.phone.tools.McpTools.selected(server)
        Column(Modifier.fillMaxWidth()) {
            LinkRow(
                title = server.name,
                body = when {
                    signingIn == server.id -> "Waiting for sign-in…"
                    !server.enabled -> "Off"
                    n == null -> "Couldn't connect yet"
                    inUse != null -> "On · ${inUse.size} of $n tools"
                    else -> "On · $n tools"
                },
                action = if (open == server.id) "Cancel" else "Edit",
                expanded = open == server.id,
                glyph = {
                    GlyphBubble(
                        Glyph.Plug,
                        when {
                            !server.enabled -> ClaudeColors.TextMuted
                            n == null -> ClaudeColors.Amber
                            else -> ClaudeColors.Success
                        },
                    )
                },
                onClick = { open = if (open == server.id) null else server.id },
            )
            AnimatedVisibility(
                visible = open == server.id,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically(),
            ) {
                McpServerEditor(
                    initial = server,
                    hasToken = prefs.mcpToken(server.id) != null,
                    signedIn = lol.fucking.phone.tools.McpAuth.signedIn(context, server.id),
                    onSignIn = { open = null; signIn(server.id, server.name, server.url) },
                    toolNames = lol.fucking.phone.tools.McpTools.cachedNames(context, server.id),
                    toolsInUse = inUse,
                    onSave = { name, url, token, enabled, tools ->
                        val updated = server.copy(name = name, url = url, enabled = enabled, tools = if (lol.fucking.phone.tools.McpTools.cachedNames(context, server.id).isEmpty()) server.tools else tools)
                        servers = servers.map { if (it.id == server.id) updated else it }
                        prefs.mcpServers = servers
                        if (token.isNotBlank()) {
                            lol.fucking.phone.tools.McpAuth.signOut(context, server.id)
                            prefs.setMcpToken(server.id, token)
                        }
                        open = null
                        if (enabled) check(server.id) { r -> onMessage(r.fold({ "$name: $it tools" }, { "Couldn't reach $name" })) }
                    },
                    onRemove = {
                        servers = servers.filter { it.id != server.id }
                        prefs.mcpServers = servers
                        lol.fucking.phone.tools.McpAuth.signOut(context, server.id)
                        lol.fucking.phone.tools.McpTools.forget(context, server.id)
                        open = null
                        onMessage("${server.name} removed")
                    },
                )
            }
        }
    }
    RowDivider(GLYPH_INSET)
    Column(Modifier.fillMaxWidth()) {
        LinkRow(
            title = "Add a server",
            body = "Todoist, or any MCP server with an address",
            action = if (open == "new") "Cancel" else "Add",
            expanded = open == "new",
            glyph = { GlyphBubble(Glyph.Plug, ClaudeColors.Peach) },
            onClick = { open = if (open == "new") null else "new" },
        )
        AnimatedVisibility(
            visible = open == "new",
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            McpServerEditor(
                initial = null,
                hasToken = false,
                signedIn = false,
                onSignIn = null,
                toolNames = emptyList(),
                toolsInUse = null,
                onSave = { name, url, token, enabled, _ ->
                    val id = java.util.UUID.randomUUID().toString().take(8)
                    servers = servers + lol.fucking.phone.settings.McpServerConfig(id, name, url, enabled)
                    prefs.mcpServers = servers
                    prefs.setMcpToken(id, token)
                    open = null
                    connect(id, name, url, pastedToken = token.isNotBlank())
                },
                onRemove = null,
            )
        }
    }
}

/** Name, address and token for one MCP server (new or existing). The token is never shown back. */
@Composable
private fun McpServerEditor(
    initial: lol.fucking.phone.settings.McpServerConfig?,
    hasToken: Boolean,
    signedIn: Boolean,
    onSignIn: (() -> Unit)?,
    toolNames: List<String>,
    toolsInUse: Set<String>?,
    onSave: (name: String, url: String, token: String, enabled: Boolean, tools: Set<String>?) -> Unit,
    onRemove: (() -> Unit)?,
) {
    val focus = LocalFocusManager.current
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var url by remember(initial) { mutableStateOf(initial?.url.orEmpty()) }
    var token by remember(initial) { mutableStateOf("") }
    var enabled by remember(initial) { mutableStateOf(initial?.enabled ?: true) }
    var tools by remember(initial, toolNames) { mutableStateOf(toolsInUse ?: toolNames.toSet()) }
    var toolsOpen by remember(initial) { mutableStateOf(false) }
    Column(Modifier.padding(start = GLYPH_INSET, end = 20.dp, bottom = 16.dp)) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Name") },
            placeholder = { Text("Todoist") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Next),
            shape = RoundedCornerShape(14.dp),
            colors = fieldColors(),
        )
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it.trim() },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            label = { Text("Address") },
            placeholder = { Text("https://…/mcp") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
            shape = RoundedCornerShape(14.dp),
            colors = fieldColors(),
        )
        Spacer(Modifier.height(10.dp))
        if (signedIn) {
            Text(
                "Signed in through the server's own sign-in page.",
                style = MaterialTheme.typography.bodyMedium,
                color = ClaudeColors.TextMuted,
            )
        } else {
            SecretField(token, label = if (hasToken) "New token (blank keeps it)" else "Token (blank if it has its own sign-in)") { token = it }
        }
        if (initial != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(value = enabled, role = Role.Switch, onValueChange = { enabled = it })
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Use it", style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text, modifier = Modifier.weight(1f))
                Switch(
                    checked = enabled,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = ClaudeColors.Coral,
                        checkedBorderColor = ClaudeColors.Coral,
                        uncheckedThumbColor = ClaudeColors.TextFaint,
                        uncheckedTrackColor = ClaudeColors.CardHigh,
                        uncheckedBorderColor = ClaudeColors.Outline,
                    ),
                )
            }
            if (toolNames.isNotEmpty()) {
                // Every tool offered rides along on every request, so fewer is faster and cheaper.
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(role = Role.Button) { toolsOpen = !toolsOpen }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Tools", style = MaterialTheme.typography.titleMedium, color = ClaudeColors.Text)
                        Text(
                            "${tools.size} of ${toolNames.size} in use.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ClaudeColors.TextMuted,
                        )
                    }
                    Text(if (toolsOpen) "Done" else "Choose", style = ROW_ACTION, color = ClaudeColors.Peach)
                }
                AnimatedVisibility(visible = toolsOpen) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        toolNames.sorted().forEach { t ->
                            OptionChip(t, t in tools) { tools = if (t in tools) tools - t else tools + t }
                        }
                    }
                }
            }
        } else {
            Spacer(Modifier.height(10.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    focus.clearFocus()
                    onSave(name.trim(), url.trimEnd('/'), token, enabled, if (toolNames.isEmpty() || tools.containsAll(toolNames)) null else tools)
                },
                enabled = name.isNotBlank() && url.startsWith("https://"),
                colors = ButtonDefaults.buttonColors(containerColor = ClaudeColors.Coral, contentColor = ON_CORAL),
            ) { Text("Save") }
            if (onSignIn != null) TextButton(onClick = onSignIn) { Text(if (signedIn) "Sign in again" else "Sign in", color = ClaudeColors.Peach) }
            Spacer(Modifier.weight(1f))
            if (onRemove != null) TextButton(onClick = onRemove) { Text("Remove", color = ClaudeColors.Error) }
        }
    }
}
