package lol.fucking.phone.core

/**
 * Debug-build testing over adb without a voice: a typed request instead of the mic, and no sound
 * (no speech, no tones, no pausing the user's media). Set per card launch by TakeoverActivity,
 * and only from its shell-only entry.
 */
object TestMode {
    @Volatile var silent: Boolean = false
}
