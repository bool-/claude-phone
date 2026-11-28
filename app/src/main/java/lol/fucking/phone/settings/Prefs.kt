package lol.fucking.phone.settings

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A remote MCP server the user added in settings. */
data class McpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    /** The tools the phone offers from this server; null = all of them. */
    val tools: Set<String>? = null,
)

/** App settings. The API key is encrypted with a Keystore AES-GCM key and never leaves this class in logs. */
class Prefs(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("prefs", Context.MODE_PRIVATE)

    var apiKey: String?
        get() = prefs.getString(KEY_API, null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(value) = prefs.edit {
            if (value.isNullOrBlank()) remove(KEY_API) else putString(KEY_API, encrypt(value.trim()))
        }

    val hasApiKey: Boolean get() = prefs.contains(KEY_API)

    var fastModel: String
        get() = prefs.getString("fast_model", DEFAULT_FAST)!!
        set(v) = prefs.edit { putString("fast_model", v) }

    var smartModel: String
        get() = prefs.getString("smart_model", DEFAULT_SMART)!!
        set(v) = prefs.edit { putString("smart_model", v) }

    /** Desired state: watch for "Hey Google" whenever Shizuku is available. */
    var hotwordEnabled: Boolean
        get() = prefs.getBoolean("hotword", true)
        set(v) = prefs.edit { putBoolean("hotword", v) }

    /** Listen briefly after every answer, not only when Claude asked a question. */
    var continuedConversation: Boolean
        get() = prefs.getBoolean("continued", false)
        set(v) = prefs.edit { putBoolean("continued", v) }

    /** Minutes a new "Hey Google" keeps the last conversation going (0 = always start fresh). */
    var followUpMinutes: Int
        get() = prefs.getInt("follow_up_minutes", 10)
        set(v) = prefs.edit { putInt("follow_up_minutes", v) }

    /**
     * Smart Turn decides when the user has finished talking after "Hey Google" (a small on-phone model),
     * instead of stopping at the first second of quiet.
     */
    var smartTurn: Boolean
        get() = prefs.getBoolean("smart_turn", true)
        set(v) = prefs.edit { putBoolean("smart_turn", v) }

    /** "Hey Google" works on the lock screen at all (off: unlock first, like Gemini's setting). */
    var useWhenLocked: Boolean
        get() = prefs.getBoolean("use_locked", true)
        set(v) = prefs.edit { putBoolean("use_locked", v) }

    /** Calls and texts (and the contact lookup they need) without unlocking. */
    var callsTextsWhenLocked: Boolean
        get() = prefs.getBoolean("calls_texts_locked", true)
        set(v) = prefs.edit { putBoolean("calls_texts_locked", v) }

    /** Allow reading texts, calendar and contacts while the phone is locked. */
    var personalResultsWhenLocked: Boolean
        get() = prefs.getBoolean("personal_locked", false)
        set(v) = prefs.edit { putBoolean("personal_locked", v) }

    /** TextToSpeech voice name, or null for the engine default. */
    var voiceName: String?
        get() = prefs.getString("voice", null)
        set(v) = prefs.edit { if (v == null) remove("voice") else putString("voice", v) }

    var speechRate: Float
        get() = prefs.getFloat("rate", 1.05f)
        set(v) = prefs.edit { putFloat("rate", v.coerceIn(0.7f, 1.6f)) }

    /** Address of the Google Messages bridge (https://host:port). Empty = texts use SMS only. */
    var bridgeUrl: String?
        get() = prefs.getString("bridge_url", null)
        set(v) = prefs.edit { if (v.isNullOrBlank()) remove("bridge_url") else putString("bridge_url", v.trim().trimEnd('/')) }

    /** Bridge bearer token, Keystore-encrypted. */
    var bridgeToken: String?
        get() = prefs.getString("bridge_token", null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(v) = prefs.edit { if (v.isNullOrBlank()) remove("bridge_token") else putString("bridge_token", encrypt(v.trim())) }

    /** Read texts through the bridge's MCP server (list_texts) instead of the built-in read_texts. Off by default. */
    var mcpTexts: Boolean
        get() = prefs.getBoolean("mcp_texts", false)
        set(v) = prefs.edit { putBoolean("mcp_texts", v) }

    /** MCP servers the user added (Todoist and so on), beyond the bridge. Tokens are stored apart, encrypted. */
    var mcpServers: List<McpServerConfig>
        get() = runCatching {
            val arr = org.json.JSONArray(prefs.getString("mcp_servers", "[]"))
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val tools = o.optJSONArray("tools")?.let { a -> List(a.length()) { a.getString(it) }.toSet() }
                McpServerConfig(o.getString("id"), o.getString("name"), o.getString("url"), o.optBoolean("enabled", true), tools)
            }
        }.getOrDefault(emptyList())
        set(v) = prefs.edit {
            val arr = org.json.JSONArray()
            v.forEach { c ->
                val o = org.json.JSONObject().put("id", c.id).put("name", c.name).put("url", c.url).put("enabled", c.enabled)
                c.tools?.let { t -> o.put("tools", org.json.JSONArray(t.sorted())) }
                arr.put(o)
            }
            putString("mcp_servers", arr.toString())
        }

    fun mcpToken(id: String): String? =
        prefs.getString("mcp_token_$id", null)?.let { runCatching { decrypt(it) }.getOrNull() }

    fun setMcpToken(id: String, token: String?) = prefs.edit {
        if (token.isNullOrBlank()) remove("mcp_token_$id") else putString("mcp_token_$id", encrypt(token.trim()))
    }

    /**
     * A server's OAuth sign-in: plain details (client id, token endpoint, access token expiry) and the
     * refresh token, which is encrypted. The access token itself is kept with [setMcpToken].
     */
    fun mcpOauth(id: String): org.json.JSONObject? =
        prefs.getString("mcp_oauth_$id", null)?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }

    fun setMcpOauth(id: String, info: org.json.JSONObject?) = prefs.edit {
        if (info == null) remove("mcp_oauth_$id") else putString("mcp_oauth_$id", info.toString())
    }

    fun mcpRefresh(id: String): String? =
        prefs.getString("mcp_refresh_$id", null)?.let { runCatching { decrypt(it) }.getOrNull() }

    fun setMcpRefresh(id: String, token: String?) = prefs.edit {
        if (token.isNullOrBlank()) remove("mcp_refresh_$id") else putString("mcp_refresh_$id", encrypt(token))
    }

    /** Client ID of the user's own Spotify developer app (not a secret: PKCE needs no secret). */
    var spotifyClientId: String?
        get() = prefs.getString("spotify_client_id", null)
        set(v) = prefs.edit { if (v.isNullOrBlank()) remove("spotify_client_id") else putString("spotify_client_id", v.trim()) }

    /** Spotify refresh token, Keystore-encrypted like the API key. */
    var spotifyRefreshToken: String?
        get() = prefs.getString(KEY_SPOTIFY, null)?.let { runCatching { decrypt(it) }.getOrNull() }
        set(v) = prefs.edit { if (v.isNullOrBlank()) remove(KEY_SPOTIFY) else putString(KEY_SPOTIFY, encrypt(v)) }

    /** Display name of the connected Spotify account, for the settings screen. */
    var spotifyAccountName: String?
        get() = prefs.getString("spotify_name", null)
        set(v) = prefs.edit { if (v == null) remove("spotify_name") else putString("spotify_name", v) }

    /** Subscription id of the line texts go out from; -1 = the phone's default texting line. */
    var smsSubId: Int
        get() = prefs.getInt("sms_sub", -1)
        set(v) = prefs.edit { putInt("sms_sub", v) }

    /** Subscription id of the line calls go out from; -1 = the phone's default calling line. */
    var callSubId: Int
        get() = prefs.getInt("call_sub", -1)
        set(v) = prefs.edit { putInt("call_sub", v) }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = c.iv + c.doFinal(plain.toByteArray())
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(stored: String): String {
        val bytes = Base64.decode(stored, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return String(c.doFinal(bytes, 12, bytes.size - 12))
    }

    companion object {
        const val DEFAULT_FAST = "claude-haiku-5-5"
        /**
         * Sonnet, not Opus: the escalation path is web search, short multi-step answers and short
         * writing, all spoken in one to three sentences, where Sonnet 5.5 is as good and much faster.
         * Opus stays selectable in settings.
         */
        const val DEFAULT_SMART = "claude-sonnet-5-5"
        private const val KEY_API = "api_key"
        private const val KEY_SPOTIFY = "spotify_refresh"
        private const val ALIAS = "claude_phone_api_key"
    }
}
