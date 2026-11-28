package lol.fucking.phone.tools

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.provider.MediaStore
import kotlinx.coroutines.delay
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.notify.NotificationStore
import lol.fucking.phone.settings.Prefs
import lol.fucking.phone.spotify.Spotify
import org.json.JSONObject

private const val SPOTIFY = "com.spotify.music"
private const val YOUTUBE_MUSIC = "com.google.android.apps.youtube.music"
private val MUSIC_APPS = linkedMapOf("spotify" to SPOTIFY, "youtube_music" to YOUTUBE_MUSIC)
private val MUSIC_APP_ALIASES = mapOf("youtube" to "youtube_music", "yt_music" to "youtube_music",
    "ytmusic" to "youtube_music", "youtubemusic" to "youtube_music", "default" to "any", "auto" to "any")
private val MUSIC_KINDS = listOf("song", "artist", "album", "playlist", "genre", "any")

/** Media sessions, newest activity first. Empty without notification access. */
private fun mediaSessions(context: Context): List<MediaController> = runCatching {
    context.getSystemService(MediaSessionManager::class.java)
        ?.getActiveSessions(NotificationStore.component(context))
        .orEmpty()
}.getOrDefault(emptyList())

private fun appLabel(context: Context, pkg: String): String = runCatching {
    val pm = context.packageManager
    pm.getApplicationLabel(pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))).toString()
}.getOrDefault(pkg.substringAfterLast('.'))

internal class PlayMusicTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "play_music",
        description = "Searches for and plays music: a song, artist, album, playlist or genre " +
            "(\"play Mr. Brightside\", \"play some jazz\", \"play my Discover Weekly on Spotify\"). " +
            "Uses the app the user named, else the music app they used last. Leave query empty to " +
            "just start music. For pause, skip or resume use media_control. Instant: no lead-in, " +
            "confirm in a few words.",
        inputSchema = Schema.obj(
            "query" to Schema.string("What to play, as the user said it (song title, artist, album, playlist or genre)."),
            "kind" to Schema.string("What the query is, when clear. Default any.", MUSIC_KINDS),
            "artist" to Schema.string("The artist, when the user named one along with a song or album."),
            "app" to Schema.string("Music app, only if the user named one.", MUSIC_APPS.keys.toList() + "any"),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        input.str("query")?.let { "Playing $it" } ?: "Playing music"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        lol.fucking.phone.core.MediaHold.clear()
        val query = input.str("query").orEmpty()
        val kind = input.choice("kind", MUSIC_KINDS, mapOf("track" to "song", "band" to "artist", "station" to "genre")) ?: "any"
        val artist = input.str("artist")
        val appKey = input.choice("app", MUSIC_APPS.keys.toList() + "any", MUSIC_APP_ALIASES) ?: "any"

        val extras = searchExtras(query, kind, artist)
        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtras(extras)
        val pkg = if (appKey != "any") {
            val named = MUSIC_APPS.getValue(appKey)
            if (!context.canHandle(searchIntent, named)) {
                return fail("${if (appKey == "spotify") "Spotify" else "YouTube Music"} isn't installed.", "App not installed")
            }
            named
        } else {
            pickPlayer(context, searchIntent) ?: return fail(
                "No music app on this phone can search and play. Tell the user to install Spotify or YouTube Music.",
                "No music app",
            )
        }
        val label = appLabel(context, pkg)
        val what = describe(query, kind, artist)

        // Spotify ignores search requests from apps other than Google's; its Web API plays on this
        // phone without the app showing, once the user has connected it in settings.
        val prefs = Prefs(context)
        if (pkg == SPOTIFY && query.isNotEmpty() && Spotify.isConnected(prefs)) {
            return when (val r = Spotify.play(context, prefs, query, kind, artist)) {
                // Spotify's API accepted the play on this phone: say so at once instead of waiting for
                // its media session to catch up.
                is Spotify.PlayResult.Playing -> done(
                    "Playing ${r.item.spoken} on Spotify.",
                    spoken = "Playing ${r.item.spoken}.",
                    chip = "Playing on Spotify",
                ).copy(card = RichCard.Music(r.item.name, r.item.by, r.item.album, r.item.artUrl, "Spotify"))
                is Spotify.PlayResult.Failed -> when (r.reason) {
                    "nothing found" -> ok("Spotify found nothing for $what.", "Nothing found")
                    "premium" -> fail("Spotify only plays on request with Premium. Tell the user.", "Needs Premium")
                    "no device" -> fail("Spotify on this phone didn't respond. Tell the user to open Spotify once, then ask again.", "Spotify not responding")
                    "offline" -> fail("Couldn't reach Spotify: no internet, or the Spotify sign-in in Claude Phone's settings expired.", "Couldn't reach Spotify")
                    else -> fail("Spotify refused (${r.reason}).", "Spotify error")
                }
            }
        }

        // An existing session plays without opening the app, which also works on the lock screen.
        val session = mediaSessions(context).firstOrNull {
            it.packageName == pkg && (it.playbackState?.actions ?: 0L) and PlaybackState.ACTION_PLAY_FROM_SEARCH != 0L
        }
        if (session != null) {
            val before = session.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            runCatching { session.transportControls.playFromSearch(extras.getString(SearchManager.QUERY).orEmpty(), extras) }
            repeat(15) {
                delay(200)
                val state = session.playbackState?.state
                val title = session.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                if (state == PlaybackState.STATE_PLAYING && (query.isEmpty() || title != before || it >= 10)) {
                    val playing = title?.let { t -> nowPlayingText(session) ?: t }
                    return ok(if (playing != null) "Playing $playing on $label." else "Playing $what on $label.", "Playing on $label")
                }
            }
            if (ctx.isLocked()) {
                return ok("Asked $label to play $what. If nothing starts, the phone may need to be unlocked.", "Asked $label")
            }
        }
        if (!context.launch(Intent(searchIntent).setPackage(pkg))) return fail("$label couldn't be opened.", "Couldn't open $label")
        // Some apps (Spotify) only open on this intent without playing. Check before claiming it plays.
        repeat(20) {
            delay(250)
            val playing = mediaSessions(context).firstOrNull {
                it.packageName == pkg && it.playbackState?.state == PlaybackState.STATE_PLAYING
            }
            if (playing != null) {
                val text = nowPlayingText(playing)
                return ok(if (text != null) "Playing $text on $label." else "Playing $what on $label.", "Playing on $label")
            }
        }
        return ok(
            "$label opened but didn't start playing $what: it doesn't let other apps start a search. " +
                "Tell the user it's open and they can tap the song.",
            "Opened $label",
        )
    }

    private fun searchExtras(query: String, kind: String, artist: String?): Bundle = Bundle().apply {
        val full = if (artist != null && kind in listOf("song", "album", "any") && query.isNotEmpty()) "$query $artist" else query
        putString(SearchManager.QUERY, full)
        when (kind) {
            "song" -> {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Media.ENTRY_CONTENT_TYPE)
                putString(MediaStore.EXTRA_MEDIA_TITLE, query)
                artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
            }
            "artist" -> {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
                putString(MediaStore.EXTRA_MEDIA_ARTIST, artist ?: query)
            }
            "album" -> {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE)
                putString(MediaStore.EXTRA_MEDIA_ALBUM, query)
                artist?.let { putString(MediaStore.EXTRA_MEDIA_ARTIST, it) }
            }
            "playlist" -> {
                // The playlist constants are deprecated in MediaStore but still what music apps read.
                putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/playlist")
                putString("android.intent.extra.playlist", query)
            }
            "genre" -> {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE)
                putString(MediaStore.EXTRA_MEDIA_GENRE, query)
            }
            else -> if (query.isNotEmpty()) putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        }
    }

    private fun describe(query: String, kind: String, artist: String?): String = when {
        query.isEmpty() -> "music"
        artist != null && kind != "artist" -> "$query by $artist"
        kind == "playlist" -> "the $query playlist"
        else -> query
    }

    /** The app the user last played music in, else the system default, else Spotify / YouTube Music. */
    private fun pickPlayer(context: Context, intent: Intent): String? {
        mediaSessions(context).map { it.packageName }.distinct().firstOrNull { context.canHandle(intent, it) }?.let { return it }
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
        }.getOrNull()?.activityInfo?.packageName
        if (resolved != null && resolved != "android" && !resolved.contains("resolver")) return resolved
        return MUSIC_APPS.values.firstOrNull { context.canHandle(intent, it) }
            ?: runCatching {
                context.packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
                    .firstOrNull()?.activityInfo?.packageName
            }.getOrNull()
    }
}

/** "Mr. Brightside by The Killers", or null when the session has no title. */
private fun nowPlayingText(c: MediaController): String? {
    val m = c.metadata ?: return null
    val title = m.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()?.ifEmpty { null }
        ?: m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()?.ifEmpty { null }
        ?: return null
    val artist = (m.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: m.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        ?: m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))?.trim()?.ifEmpty { null }
    return if (artist != null) "$title by $artist" else title
}

internal class NowPlayingTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "now_playing",
        description = "Says what the phone itself is playing or last played (song, artist, album and " +
            "app; also podcasts and videos), for \"what song is this?\" or \"who sings this?\". It can't " +
            "identify music playing around the user from another device.",
        inputSchema = Schema.obj(),
    )

    override fun chipFor(input: JSONObject) = "Checking what's playing"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val context = ctx.context
        if (!NotificationStore.isAccessGranted(context)) return fail(NO_NOTIFICATION_ACCESS, "Needs notification access")
        val sessions = mediaSessions(context)
        val playing = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val session = playing ?: sessions.firstOrNull { it.metadata != null }
            ?: return ok("Nothing is playing on the phone right now.", "Nothing playing")
        val app = appLabel(context, session.packageName)
        val what = nowPlayingText(session) ?: return ok("$app is ${if (playing != null) "playing" else "open"}, but it isn't saying what.", app)
        val album = session.metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim()?.ifEmpty { null }
        val albumText = album?.let { ", from $it" }.orEmpty()
        return if (playing != null) {
            ok("Playing $what$albumText, on $app.", "Now playing")
        } else {
            ok("Nothing is playing right now. Last played: $what$albumText, on $app (paused).", "Paused")
        }
    }
}
