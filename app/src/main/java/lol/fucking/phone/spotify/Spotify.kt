package lol.fucking.phone.spotify

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.settings.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Spotify through its own Web API: search, then play on this phone's Spotify app as a Connect
 * device, without Spotify ever showing. The user registers their own developer app (Premium needed)
 * and signs in once with PKCE; the refresh token is Keystore-encrypted in [Prefs].
 *
 * Nothing runs in the background: the sign-in listener exists only while the browser sign-in is
 * open (5 min cap), and API calls happen only when the user asks for music.
 */
object Spotify {
    const val REDIRECT_URI = "http://127.0.0.1:8765/callback"
    const val DASHBOARD_URL = "https://developer.spotify.com/dashboard"
    private const val PORT = 8765
    private const val TAG = "Spotify"
    private const val PACKAGE = "com.spotify.music"
    private const val RECEIVER = "com.spotify.mediasession.mediasession.receiver.MediaButtonReceiver"
    private const val SCOPES = "user-read-playback-state user-modify-playback-state playlist-read-private user-library-read"

    private val tokenLock = Mutex()
    @Volatile private var accessToken: String? = null
    @Volatile private var accessExpiresAt = 0L

    fun isConnected(prefs: Prefs) = prefs.spotifyClientId != null && prefs.spotifyRefreshToken != null

    fun disconnect(prefs: Prefs) {
        prefs.spotifyRefreshToken = null
        prefs.spotifyAccountName = null
        accessToken = null
    }

    // -----------------------------------------------------------------------------------------
    // Sign-in (PKCE with a loopback redirect)

    sealed interface SignIn {
        data class Done(val name: String) : SignIn
        data class Failed(val reason: String) : SignIn
    }

    /**
     * Opens Spotify's sign-in page in the browser and waits (up to 5 minutes) for its redirect to
     * the loopback listener, then trades the code for tokens.
     */
    suspend fun signIn(context: Context, prefs: Prefs): SignIn = withContext(Dispatchers.IO) {
        val clientId = prefs.spotifyClientId ?: return@withContext SignIn.Failed("Add your Client ID first.")
        val verifier = randomString(64)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        val state = randomString(16)
        val server = try {
            ServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 1_000 }
        } catch (e: Exception) {
            return@withContext SignIn.Failed("Couldn't listen for Spotify's reply (port $PORT busy).")
        }
        try {
            val url = "https://accounts.spotify.com/authorize?" + form(
                "client_id" to clientId,
                "response_type" to "code",
                "redirect_uri" to REDIRECT_URI,
                "code_challenge_method" to "S256",
                "code_challenge" to challenge,
                "state" to state,
                "scope" to SCOPES,
            )
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val params = withTimeoutOrNull(5 * 60_000L) { awaitRedirect(server) }
                ?: return@withContext SignIn.Failed("Sign-in timed out.")
            if (params["state"] != state) return@withContext SignIn.Failed("Sign-in reply didn't match. Try again.")
            params["error"]?.let { return@withContext SignIn.Failed(if (it == "access_denied") "You declined access." else "Spotify said: $it") }
            val code = params["code"] ?: return@withContext SignIn.Failed("Spotify sent no code.")
            val tokens = post(
                "https://accounts.spotify.com/api/token",
                "grant_type" to "authorization_code",
                "code" to code,
                "redirect_uri" to REDIRECT_URI,
                "client_id" to clientId,
                "code_verifier" to verifier,
            ) ?: return@withContext SignIn.Failed("Spotify didn't accept the sign-in. Check the Client ID and redirect URI.")
            saveTokens(prefs, tokens)
            val me = api(prefs, "GET", "/me")?.json
            val name = me?.optString("display_name")?.takeIf { it.isNotBlank() } ?: me?.optString("id") ?: "Spotify"
            prefs.spotifyAccountName = name
            SignIn.Done(name)
        } finally {
            runCatching { server.close() }
        }
    }

    /** Accepts connections until one is the OAuth redirect; answers it with a short page. */
    private suspend fun awaitRedirect(server: ServerSocket): Map<String, String> {
        while (true) {
            val socket = try {
                withContext(Dispatchers.IO) { server.accept() }
            } catch (_: SocketTimeoutException) {
                kotlinx.coroutines.yield()
                continue
            }
            socket.use { s ->
                s.soTimeout = 5_000
                val line = runCatching { s.getInputStream().bufferedReader().readLine() }.getOrNull().orEmpty()
                val path = line.split(" ").getOrNull(1).orEmpty()
                if (!path.startsWith("/callback")) {
                    s.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    return@use
                }
                val params = Uri.parse("http://x$path").let { u -> u.queryParameterNames.associateWith { u.getQueryParameter(it).orEmpty() } }
                val ok = params.containsKey("code")
                val body = "<!doctype html><meta name=viewport content='width=device-width'>" +
                    "<body style='font:18px sans-serif;background:#1f1e1d;color:#eee;padding:40px'>" +
                    (if (ok) "<h2>Spotify connected</h2><p>You can close this tab and go back to Claude Phone.</p>"
                    else "<h2>Spotify didn't connect</h2><p>Go back to Claude Phone and try again.</p>") + "</body>"
                val bytes = body.toByteArray()
                s.getOutputStream().write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes
                )
                return params
            }
        }
    }

    private fun saveTokens(prefs: Prefs, tokens: JSONObject) {
        accessToken = tokens.optString("access_token").takeIf { it.isNotEmpty() }
        accessExpiresAt = SystemClock.elapsedRealtime() + (tokens.optLong("expires_in", 3600) - 60) * 1000
        tokens.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { prefs.spotifyRefreshToken = it }
    }

    private suspend fun token(prefs: Prefs): String? = tokenLock.withLock {
        accessToken?.takeIf { SystemClock.elapsedRealtime() < accessExpiresAt }?.let { return it }
        val clientId = prefs.spotifyClientId ?: return null
        val refresh = prefs.spotifyRefreshToken ?: return null
        val tokens = post(
            "https://accounts.spotify.com/api/token",
            "grant_type" to "refresh_token",
            "refresh_token" to refresh,
            "client_id" to clientId,
        ) ?: return null
        saveTokens(prefs, tokens)
        accessToken
    }

    // -----------------------------------------------------------------------------------------
    // Search and play

    data class Item(val uri: String, val type: String, val name: String, val by: String?, val album: String? = null, val artUrl: String? = null) {
        /** "Dreams - 2004 Remaster" is spoken as "Dreams". */
        val spoken: String get() {
            val title = name.replace(Regex("""\s*(-\s*|\()(\d{4}\s+)?(remaster(ed)?|digital remaster)[^)]*\)?\s*$""", RegexOption.IGNORE_CASE), "").ifBlank { name }
            return if (by != null) "$title by $by" else title
        }
    }

    sealed interface PlayResult {
        data class Playing(val item: Item) : PlayResult
        data class Failed(val reason: String) : PlayResult
    }

    private val LIKED = Regex("""\b(liked|saved|favou?rite)\s+(songs|tracks|music)\b|^my (likes|library)$""", RegexOption.IGNORE_CASE)

    /** Finds [query] and plays it on this phone. kind: song, artist, album, playlist, genre or any. */
    suspend fun play(context: Context, prefs: Prefs, query: String, kind: String, artist: String?): PlayResult {
        // Android 17 mutes an app that plays from the background without a foreground service, and
        // Spotify may only start one when allowed. Grant the same short window a headset button does.
        val allowed = lol.fucking.phone.shell.ShellBridge.allowSpotifyBackgroundStart()
        if (allowed !is lol.fucking.phone.shell.ShellBridge.ToggleResult.Done) Log.w(TAG, "allow-start: $allowed")
        // Search while the phone's player wakes up; waking is the slow part.
        val (item, device) = kotlinx.coroutines.coroutineScope {
            val dev = async { phoneDevice(context, prefs) }
            val found = find(prefs, query, kind, artist)
            if (found == null) dev.cancel()
            found to (if (found == null) null else dev.await())
        }
        try {
            if (item == null) return PlayResult.Failed("nothing found")
            if (device == null) return PlayResult.Failed("no device")
            return start(prefs, item, device)
        } finally {
            if (mutedForWake) {
                // Let Spotify swap the resumed song for the requested one before sound comes back.
                withContext(kotlinx.coroutines.NonCancellable) {
                    delay(1_200)
                    unmute(context)
                }
            }
        }
    }

    private suspend fun start(prefs: Prefs, item: Item, device: String): PlayResult {
        val body = JSONObject()
        if (item.type == "track") body.put("uris", JSONArray().put(item.uri)) else body.put("context_uri", item.uri)
        val r = api(prefs, "PUT", "/me/player/play?device_id=${enc(device)}", body)
        return when {
            r == null -> PlayResult.Failed("offline")
            r.code in 200..299 -> PlayResult.Playing(item)
            r.code == 403 -> PlayResult.Failed("premium")
            r.code == 404 -> PlayResult.Failed("no device")
            else -> PlayResult.Failed("http ${r.code}")
        }.also { Log.i(TAG, "play ${item.type} -> ${if (it is PlayResult.Playing) "ok" else (it as PlayResult.Failed).reason}") }
    }

    private suspend fun find(prefs: Prefs, query: String, kind: String, artist: String?): Item? {
        val q = query.trim()
        if (LIKED.containsMatchIn(q)) {
            val id = api(prefs, "GET", "/me")?.json?.optString("id")?.takeIf { it.isNotEmpty() } ?: return null
            return Item("spotify:user:$id:collection", "collection", "your Liked Songs", null)
        }
        // "my <name> playlist" or a playlist the user follows: match their own list first.
        if (kind == "playlist" || q.startsWith("my ", ignoreCase = true)) {
            myPlaylist(prefs, q)?.let { return it }
        }
        val type = when (kind) {
            "song" -> "track"
            "artist" -> "artist"
            "album" -> "album"
            "playlist", "genre" -> "playlist"
            else -> if (artist != null) "track" else "track,artist,playlist"
        }
        val text = when {
            artist != null && type == "track" -> "track:$q artist:$artist"
            artist != null && type == "album" -> "album:$q artist:$artist"
            else -> q
        }
        val json = api(prefs, "GET", "/search?" + form("q" to text, "type" to type, "limit" to "5"))?.json ?: return null
        val tracks = json.optJSONObject("tracks")?.optJSONArray("items")
        val artists = json.optJSONObject("artists")?.optJSONArray("items")
        val albums = json.optJSONObject("albums")?.optJSONArray("items")
        val playlists = json.optJSONObject("playlists")?.optJSONArray("items")
        if (type == "track,artist,playlist") {
            // An exact artist name beats a song that merely mentions it ("play Fleetwood Mac").
            val a = artists?.firstObj()
            if (a != null && a.optString("name").equals(q, ignoreCase = true)) return a.toItem("artist")
            tracks?.firstObj()?.let { return it.toItem("track") }
            a?.let { return it.toItem("artist") }
            return playlists?.firstObj()?.toItem("playlist")
        }
        return (tracks ?: artists ?: albums ?: playlists)?.firstObj()?.toItem(type)
    }

    private suspend fun myPlaylist(prefs: Prefs, query: String): Item? {
        val want = norm(query.replace(Regex("""^my\s+""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s+playlist$""", RegexOption.IGNORE_CASE), ""))
        if (want.isEmpty()) return null
        val items = api(prefs, "GET", "/me/playlists?limit=50")?.json?.optJSONArray("items") ?: return null
        val all = (0 until items.length()).mapNotNull { items.optJSONObject(it) }
        val hit = all.firstOrNull { norm(it.optString("name")) == want }
            ?: all.firstOrNull { norm(it.optString("name")).contains(want) || want.contains(norm(it.optString("name"))) }
        return hit?.toItem("playlist")
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("""[^\p{L}\p{N}]+"""), " ").trim()

    private fun JSONArray.firstObj(): JSONObject? = (0 until length()).firstNotNullOfOrNull { optJSONObject(it) }

    private fun JSONObject.toItem(type: String): Item {
        val by = when (type) {
            "track", "album" -> optJSONArray("artists")?.firstObj()?.optString("name")
            "playlist" -> null
            else -> null
        }
        // Album art: a track's album images, else the item's own (album, playlist, artist).
        val images = (if (type == "track") optJSONObject("album")?.optJSONArray("images") else optJSONArray("images"))
        val art = images?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .minByOrNull { kotlin.math.abs(it.optInt("width", 300) - 300) }?.optString("url") }
        val album = if (type == "track") optJSONObject("album")?.optString("name")?.takeIf { it.isNotBlank() } else null
        return Item(optString("uri"), type, optString("name"), by?.takeIf { it.isNotBlank() }, album, art?.takeIf { it.isNotBlank() })
    }

    /**
     * This phone's Spotify Connect device id. Spotify only lists the phone while its app is alive,
     * so when it's missing, nudge Spotify awake with a media-button press (its receiver starts the
     * player in the background, nothing shows) and wait for it to register.
     */
    private suspend fun phoneDevice(context: Context, prefs: Prefs): String? {
        val name = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            ?: android.os.Build.MODEL
        // Only ever this phone: matched by its name among Spotify's smartphones (never a computer
        // or speaker), or the only smartphone on the account. Never a remembered id.
        suspend fun look(): String? {
            val list = api(prefs, "GET", "/me/player/devices")?.json?.optJSONArray("devices") ?: return null
            val all = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            val phones = all.filter { it.optString("type").equals("Smartphone", true) && !it.optBoolean("is_restricted") }
            val mine = phones.firstOrNull { it.optString("name") == name } ?: phones.singleOrNull()
            return mine?.optString("id")
        }
        look()?.let { return it }
        // Spotify's alarm warm-up service (started by the shell) brings its player up headless, even
        // after a force-stop, and allowed to play audibly. Media keys are the fallback.
        val warmed = lol.fucking.phone.shell.ShellBridge.warmUpSpotify()
        Log.i(TAG, "warm-up: ${if (warmed is lol.fucking.phone.shell.ShellBridge.ToggleResult.Done) "started" else warmed}")
        val start = SystemClock.elapsedRealtime()
        var step = 0
        try {
            while (SystemClock.elapsedRealtime() - start < 14_000) {
                delay(250)
                look()?.let { Log.i(TAG, "device up after ${SystemClock.elapsedRealtime() - start} ms"); return it }
                val elapsed = SystemClock.elapsedRealtime() - start
                when {
                    // The warm-up brings the player and its media session up, but the phone only
                    // joins Spotify Connect once the player is poked: pause it as soon as it exists.
                    step == 0 && (elapsed > 3_000 || hasSession(context)) -> { wake(context, KeyEvent.KEYCODE_MEDIA_PAUSE, 0); step = 1 }
                    step == 1 && elapsed > 7_000 -> {
                        // Play resumes the last song, so keep music silent until ours takes over.
                        mute(context)
                        wake(context, KeyEvent.KEYCODE_MEDIA_PLAY, 1)
                        step = 2
                    }
                    step == 2 && elapsed > 10_000 -> { wake(context, KeyEvent.KEYCODE_MEDIA_PLAY, 2); step = 3 }
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            unmute(context)
            throw e
        }
        return null
    }


    @Volatile private var mutedForWake = false

    private fun mute(context: Context) {
        val am = context.getSystemService(android.media.AudioManager::class.java) ?: return
        if (am.isStreamMute(android.media.AudioManager.STREAM_MUSIC)) return
        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)
        mutedForWake = true
    }

    private fun unmute(context: Context) {
        if (!mutedForWake) return
        mutedForWake = false
        context.getSystemService(android.media.AudioManager::class.java)
            ?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_UNMUTE, 0)
    }

    /**
     * Presses pause/play on Spotify in a way Android 17 lets it play audibly afterwards: the system
     * grants "while in use" only to media commands it routes itself. In order: Spotify's media
     * session from our foreground card, the system media-key route, then a direct message (may be
     * muted, but it re-registers Spotify for next time).
     */
    private suspend fun wake(context: Context, key: Int, attempt: Int) {
        val play = key == KeyEvent.KEYCODE_MEDIA_PLAY
        val how = when {
            attempt == 0 && sessionCommand(context, play) -> "session"
            attempt <= 1 && lol.fucking.phone.shell.ShellBridge.dispatchSpotifyMediaKey(play) is lol.fucking.phone.shell.ShellBridge.ToggleResult.Done -> "system"
            else -> {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    context.sendBroadcast(
                        Intent(Intent.ACTION_MEDIA_BUTTON).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                            .setClassName(PACKAGE, RECEIVER)
                            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, key))
                    )
                }
                "direct"
            }
        }
        Log.i(TAG, "waking Spotify (${KeyEvent.keyCodeToString(key)}, $how)")
    }

    private fun hasSession(context: Context): Boolean = runCatching {
        context.getSystemService(android.media.session.MediaSessionManager::class.java)
            ?.getActiveSessions(lol.fucking.phone.notify.NotificationStore.component(context))
            ?.any { it.packageName == PACKAGE } == true
    }.getOrDefault(false)

    private fun sessionCommand(context: Context, play: Boolean): Boolean = runCatching {
        val c = context.getSystemService(android.media.session.MediaSessionManager::class.java)
            ?.getActiveSessions(lol.fucking.phone.notify.NotificationStore.component(context))
            ?.firstOrNull { it.packageName == PACKAGE } ?: return false
        if (play) c.transportControls.play() else c.transportControls.pause()
        true
    }.getOrDefault(false)

    // -----------------------------------------------------------------------------------------
    // HTTP

    private class Response(val code: Int, val json: JSONObject?)

    private suspend fun api(prefs: Prefs, method: String, path: String, body: JSONObject? = null): Response? {
        val t = token(prefs) ?: return null
        val r = request(method, "https://api.spotify.com/v1$path", t, body)
        if (r?.code == 401) {
            accessToken = null
            val again = token(prefs) ?: return r
            return request(method, "https://api.spotify.com/v1$path", again, body)
        }
        return r
    }

    private suspend fun request(method: String, url: String, token: String, body: JSONObject?): Response? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("Authorization", "Bearer $token")
                if (body != null || method == "PUT") {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    outputStream.use { it.write((body ?: JSONObject()).toString().toByteArray()) }
                }
            }
            val code = conn.responseCode
            val text = runCatching { (if (code < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            if (code >= 400) Log.w(TAG, "$method ${url.substringBefore('?').substringAfter("/v1")} -> $code")
            Response(code, text?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() })
        } catch (e: Exception) {
            Log.w(TAG, "$method failed: ${e.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun post(url: String, vararg fields: Pair<String, String>): JSONObject? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 6_000
                readTimeout = 8_000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                outputStream.use { it.write(form(*fields).toByteArray()) }
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "token request -> ${conn.responseCode}")
                return@withContext null
            }
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            Log.w(TAG, "token request failed: ${e.javaClass.simpleName}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") { (k, v) -> "$k=${enc(v)}" }

    private fun randomString(bytes: Int): String {
        val b = ByteArray(bytes).also { SecureRandom().nextBytes(it) }
        return Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP).take(bytes)
    }
}
