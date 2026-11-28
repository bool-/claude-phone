package lol.fucking.phone.shell;

import android.os.ParcelFileDescriptor;

// Runs in a Shizuku UserService as the shell user. Fixed operations only: nothing here takes a
// command string. The trigger agent may add methods but must keep these.
interface IShellService {

    // Transaction code Shizuku uses to tear the service down.
    void destroy() = 16777114;

    // Start/stop the statsd atom-433 hotword watch. takeoverComponent is a flattened
    // ComponentName inside lol.fucking.phone (validated by the service).
    void startHotwordWatch(String takeoverComponent) = 1;
    void stopHotwordWatch() = 2;
    boolean isWatching() = 3;

    // Gemini's overlay is vetoed by the shell's activity controller after each trigger. Without one
    // (the system refused it), checks once for Gemini's overlay task and removes it, but only inside
    // the 2.5 s window after a trigger; a no-op otherwise.
    void hideAssistant() = 4;

    // Point the "assistant" secure setting (power-button long press) at our component,
    // or restore it to Google's when component is empty. Returns false if refused.
    boolean setAssistSetting(String component) = 5;

    // Milliseconds-since-boot of the last hotword trigger, or -1.
    long lastTriggerUptime() = 6;

    // APK path the running service was loaded from ("" if unknown). The app compares it with its
    // own sourceDir to replace a daemon left over from a previous install.
    String apkPath() = 7;

    // One-line human-readable state of the watch (subprocess, restarts, last error). No personal data.
    String diagnostics() = 8;

    // One-breath capture: read end of a pipe carrying 16 kHz mono PCM 16-bit little-endian from the
    // microphone, recorded by the shell since the last hotword trigger. It replays everything buffered
    // since the trigger, then streams live audio until the reader closes it, 12 s after the trigger
    // pass, or stopTriggerAudio(). Null when no capture is active.
    ParcelFileDescriptor openTriggerAudio() = 9;

    // Stops and discards the trigger capture (the app no longer needs it).
    void stopTriggerAudio() = 10;

    // Device toggles apps can't change themselves. Each runs one fixed command with a validated
    // argument and returns "" on success, else a short reason (no personal data).
    String setWifiEnabled(boolean on) = 11;            // svc wifi enable|disable
    String setBluetoothEnabled(boolean on) = 12;       // svc bluetooth enable|disable
    String setAirplaneMode(boolean on) = 13;           // cmd connectivity airplane-mode enable|disable
    // Manual brightness at percent 0..100 of the brightness slider (turns adaptive brightness off).
    String setBrightnessPercent(int percent) = 14;
    String setAutoBrightness(boolean on) = 15;         // settings put system screen_brightness_mode 1|0
    // The brightness slider position, 0..100, or -1 when unknown.
    float brightnessPercent() = 16;
    String setAutoRotate(boolean on) = 17;             // settings put system accelerometer_rotation 1|0
    String setLocationEnabled(boolean on) = 18;        // cmd location set-location-enabled true|false


    // Writes a PNG screenshot of the display (screencap -p) into the write end of a pipe, then closes
    // it. Returns at once; the copy runs on a worker so the caller can read while it streams.
    // Secure windows (FLAG_SECURE) come out black.
    void captureScreen(in ParcelFileDescriptor sink) = 20;

    // Puts Spotify on the power temp-allowlist for 20 s so it may start its playback service from
    // the background (what a headset play button grants). Without it Android 17 mutes its audio.
    // "" on success, else a short reason.
    String allowSpotifyBackgroundStart() = 21;

    // Sends a media key (play when true, else pause) through the system's media-key routing, the
    // way a headset button does, but only when that routing points at Spotify. The system then lets
    // Spotify start and play audibly. "" when sent, "not spotify" when another app would get it.
    String dispatchSpotifyMediaKey(boolean play) = 22;

    // Starts Spotify's exported alarm warm-up service (what Clock uses before a Spotify alarm). It
    // brings Spotify's player up headless, even after a force-stop, and, started by the shell, lets
    // it play audibly. "" on success, else a short reason.
    String warmUpSpotify() = 23;
    // Opens the Claude app's voice mode: brings Claude forward with its launcher intent, waits until
    // it's resumed, then starts its "Start voice" shortcut (quick_action_voice) the way a launcher
    // does. Google stays the default assistant. "" on success, else a short reason.
    String openClaudeVoice() = 24;

    // The same for Claude Duet (com.anthropic.aibo): its launcher activity, then its "Voice chat"
    // shortcut (aibo.quick-action.converse). "" on success, else a short reason.
    String openDuetVoice() = 25;
}
