package lol.fucking.phone.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.settings.Prefs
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
 * MCP's standard sign-in (OAuth 2.1 with PKCE and dynamic client registration), for servers like
 * Todoist that won't take a pasted token. The server's 401 points at its auth server; the phone
 * registers itself, opens the sign-in page in the browser and catches the redirect on a loopback
 * port that exists only while sign-in is open (5 min cap). The refresh token is Keystore-encrypted.
 */
internal object McpAuth {
    private const val TAG = "McpAuth"
    private const val PORT = 8766
    const val REDIRECT_URI = "http://127.0.0.1:$PORT/callback"

    sealed interface SignIn {
        data object Done : SignIn
        data class Failed(val reason: String) : SignIn
    }

    data class Discovery(val resource: String, val authorize: String, val token: String, val register: String?, val scope: String?)

    /** Asks the server without a token. A 401 naming its auth server means sign-in; anything else, null. */
    fun discover(url: String): Discovery? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 10_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json, text/event-stream")
        }
        conn.outputStream.use {
            it.write(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"${McpServer.PROTOCOL}","capabilities":{},"clientInfo":{"name":"claude-phone","version":"1"}}}"""
                    .toByteArray()
            )
        }
        val code = conn.responseCode
        val header = conn.getHeaderField("WWW-Authenticate").orEmpty()
        conn.disconnect()
        if (code != 401) return null
        val scope = Regex("""scope="([^"]*)"""").find(header)?.groupValues?.get(1)
        val metaUrl = Regex("""resource_metadata="([^"]*)"""").find(header)?.groupValues?.get(1)
            ?: (URL(url).let { "${it.protocol}://${it.authority}/.well-known/oauth-protected-resource" })
        val meta = getJson(metaUrl) ?: return null
        val issuer = meta.optJSONArray("authorization_servers")?.optString(0)?.trimEnd('/') ?: return null
        val asMeta = getJson("$issuer/.well-known/oauth-authorization-server")
            ?: getJson("$issuer/.well-known/openid-configuration") ?: return null
        Discovery(
            resource = meta.optString("resource").ifBlank { url },
            authorize = asMeta.getString("authorization_endpoint"),
            token = asMeta.getString("token_endpoint"),
            register = asMeta.optString("registration_endpoint").ifBlank { null },
            scope = scope ?: meta.optJSONArray("scopes_supported")?.let { a -> List(a.length()) { a.getString(it) }.joinToString(" ") },
        )
    }.onFailure { Log.w(TAG, "discover failed: ${it.javaClass.simpleName}") }.getOrNull()

    /** Full sign-in for server [id]: register, browser, code for tokens. Blocks up to 5 minutes. */
    suspend fun signIn(context: Context, id: String, url: String): SignIn = withContext(Dispatchers.IO) {
        val prefs = Prefs(context)
        val d = discover(url) ?: return@withContext SignIn.Failed("That server doesn't use sign-in. Paste a token instead.")
        val register = d.register ?: return@withContext SignIn.Failed("That server can't register new apps.")
        val clientId = runCatching {
            postJson(
                register,
                JSONObject()
                    .put("client_name", "Claude Phone")
                    .put("redirect_uris", org.json.JSONArray().put(REDIRECT_URI))
                    .put("grant_types", org.json.JSONArray().put("authorization_code").put("refresh_token"))
                    .put("response_types", org.json.JSONArray().put("code"))
                    .put("token_endpoint_auth_method", "none"),
            ).getString("client_id")
        }.getOrElse { return@withContext SignIn.Failed("The server wouldn't register Claude Phone.") }

        val verifier = random(48)
        val challenge = Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP,
        )
        val state = random(16)
        val server = try {
            ServerSocket(PORT, 1, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 1_000 }
        } catch (e: Exception) {
            return@withContext SignIn.Failed("Couldn't listen for the sign-in reply. Try again.")
        }
        try {
            val authUrl = d.authorize + (if ('?' in d.authorize) "&" else "?") + form(
                "response_type" to "code",
                "client_id" to clientId,
                "redirect_uri" to REDIRECT_URI,
                "code_challenge" to challenge,
                "code_challenge_method" to "S256",
                "state" to state,
                "resource" to d.resource,
                "scope" to d.scope,
            )
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val params = withTimeoutOrNull(5 * 60_000L) { awaitRedirect(server) }
                ?: return@withContext SignIn.Failed("Sign-in timed out.")
            if (params["state"] != state) return@withContext SignIn.Failed("The sign-in reply didn't match. Try again.")
            params["error"]?.let { return@withContext SignIn.Failed(if (it == "access_denied") "You declined access." else "Sign-in failed: $it") }
            val code = params["code"] ?: return@withContext SignIn.Failed("The server sent no code.")
            val tokens = runCatching {
                postForm(
                    d.token,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to REDIRECT_URI,
                    "client_id" to clientId,
                    "code_verifier" to verifier,
                    "resource" to d.resource,
                )
            }.getOrElse { return@withContext SignIn.Failed("The server didn't accept the sign-in.") }
            prefs.setMcpOauth(id, JSONObject().put("client_id", clientId).put("token_endpoint", d.token).put("resource", d.resource))
            save(prefs, id, tokens)
            SignIn.Done
        } finally {
            runCatching { server.close() }
        }
    }

    /** The access token for [id], refreshed first when it has expired. Null if it can't be had. */
    @Synchronized
    fun token(context: Context, id: String, forceRefresh: Boolean = false): String? {
        val prefs = Prefs(context)
        val info = prefs.mcpOauth(id) ?: return prefs.mcpToken(id)
        val current = prefs.mcpToken(id)
        if (!forceRefresh && current != null && System.currentTimeMillis() < info.optLong("expires_at", Long.MAX_VALUE)) return current
        val refresh = prefs.mcpRefresh(id) ?: return current
        return runCatching {
            val tokens = postForm(
                info.getString("token_endpoint"),
                "grant_type" to "refresh_token",
                "refresh_token" to refresh,
                "client_id" to info.getString("client_id"),
                "resource" to info.optString("resource").ifBlank { null },
            )
            save(prefs, id, tokens)
            prefs.mcpToken(id)
        }.onFailure { Log.w(TAG, "refresh failed for $id: ${it.javaClass.simpleName}") }.getOrNull()
    }

    fun signedIn(context: Context, id: String): Boolean = Prefs(context).mcpOauth(id) != null

    fun signOut(context: Context, id: String) {
        val prefs = Prefs(context)
        prefs.setMcpOauth(id, null)
        prefs.setMcpRefresh(id, null)
        prefs.setMcpToken(id, null)
    }

    private fun save(prefs: Prefs, id: String, tokens: JSONObject) {
        val access = tokens.getString("access_token")
        prefs.setMcpToken(id, access)
        tokens.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { prefs.setMcpRefresh(id, it) }
        val info = prefs.mcpOauth(id) ?: return
        val expiresIn = tokens.optLong("expires_in", 0)
        if (expiresIn > 0) info.put("expires_at", System.currentTimeMillis() + (expiresIn - 60) * 1000) else info.remove("expires_at")
        prefs.setMcpOauth(id, info)
    }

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
                    (if (ok) "<h2>Signed in</h2><p>You can close this tab and go back to Claude Phone.</p>"
                    else "<h2>Didn't sign in</h2><p>Go back to Claude Phone and try again.</p>") + "</body>"
                val bytes = body.toByteArray()
                s.getOutputStream().write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray() + bytes
                )
                return params
            }
        }
    }

    private fun getJson(url: String): JSONObject? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode !in 200..299) null else JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun postJson(url: String, body: JSONObject): JSONObject = send(url, "application/json", body.toString())

    private fun postForm(url: String, vararg pairs: Pair<String, String?>): JSONObject =
        send(url, "application/x-www-form-urlencoded", form(*pairs))

    private fun send(url: String, type: String, body: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", type)
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
    }

    private fun form(vararg pairs: Pair<String, String?>) =
        pairs.filter { it.second != null }.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }

    private fun random(n: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
        val r = SecureRandom()
        return String(CharArray(n) { chars[r.nextInt(chars.length)] })
    }
}
