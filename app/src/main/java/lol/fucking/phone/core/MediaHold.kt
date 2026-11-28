package lol.fucking.phone.core

import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import kotlinx.coroutines.delay
import lol.fucking.phone.notify.NotificationStore

/**
 * Makes a spoken "pause" stick. While the card is up it holds audio focus, so music is already in a
 * transient pause; when the card closes and gives focus back, players resume on their own, which
 * would undo the user's pause. A pause records the players to keep paused, and [enforce] (run once
 * when the card releases focus) pauses any of them that start again within a short window.
 */
object MediaHold {
    private val keep = mutableSetOf<String>()

    fun sessions(context: Context): List<MediaController> = runCatching {
        context.getSystemService(MediaSessionManager::class.java)
            ?.getActiveSessions(NotificationStore.component(context))
            .orEmpty()
    }.getOrDefault(emptyList())

    /** The user asked to pause or stop: keep these players paused after the card closes. */
    @Synchronized fun keepPaused(packages: Collection<String>) { keep += packages }

    /** The user asked to play again: forget any pause. */
    @Synchronized fun clear() { keep.clear() }

    @Synchronized private fun take(): Set<String> = keep.toSet().also { keep.clear() }

    /** Call right after the card abandons audio focus. Bounded: ~2 s, then done. */
    suspend fun enforce(context: Context) {
        val pkgs = take()
        if (pkgs.isEmpty()) return
        repeat(14) {
            delay(150)
            sessions(context).filter { it.packageName in pkgs && it.playbackState?.state == PlaybackState.STATE_PLAYING }
                .forEach { runCatching { it.transportControls.pause() } }
        }
    }
}
