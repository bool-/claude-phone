package lol.fucking.phone.tools

import android.content.Context
import android.util.Base64
import android.util.Log
import lol.fucking.phone.core.Approvals
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.PhoneTool
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.settings.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * The phone as an MCP client: remote MCP servers' tools become ordinary phone tools, so they get the
 * same lead-ins, logging and lock screen rules as built-in ones, and a call goes phone -> server in one
 * hop. Tool lists are cached in prefs and refreshed in the background, so a session never waits on them.
 * Nothing stays connected: one HTTPS request per call.
 */
internal class McpServer(val name: String, private val url: String, private val auth: (refresh: Boolean) -> String?) {
    /** A server with a fixed token (or none). */
    constructor(name: String, url: String, token: String?) : this(name, url, { _: Boolean -> token })

    /** [readOnly] and [destructive] are the server's MCP annotations (null when it didn't say). */
    data class Tool(
        val name: String,
        val description: String,
        val inputSchema: String,
        val readOnly: Boolean? = null,
        val destructive: Boolean? = null,
    )
    data class CallResult(val text: String, val imageJpeg: ByteArray?, val isError: Boolean)

    @Volatile private var sessionId: String? = null

    private fun post(body: JSONObject, timeoutMs: Int): JSONObject? = try {
        postOnce(body, timeoutMs, refresh = false)
    } catch (e: Unauthorized) {
        // An expired sign-in: refresh the token once and try again.
        postOnce(body, timeoutMs, refresh = true)
    }

    private class Unauthorized : Exception()

    private fun postOnce(body: JSONObject, timeoutMs: Int, refresh: Boolean): JSONObject? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json, text/event-stream")
                setRequestProperty("MCP-Protocol-Version", PROTOCOL)
                auth(refresh)?.let { setRequestProperty("Authorization", "Bearer $it") }
                sessionId?.let { setRequestProperty("Mcp-Session-Id", it) }
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            conn.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
            if (code == 401 && !refresh) throw Unauthorized()
            if (code == 202 || code == 204) return null
            if (code !in 200..299) throw McpException("$name answered HTTP $code")
            val raw = conn.inputStream.bufferedReader().use { it.readText() }
            // A streamable-HTTP server may answer as an event stream: the reply is the last data line.
            val json = if (conn.contentType?.startsWith("text/event-stream") == true) {
                raw.lineSequence().filter { it.startsWith("data:") }.map { it.removePrefix("data:").trim() }
                    .lastOrNull { it.startsWith("{") } ?: throw McpException("$name sent no reply")
            } else raw
            val reply = JSONObject(json)
            reply.optJSONObject("error")?.let { throw McpException("$name: ${it.optString("message")}") }
            return reply.optJSONObject("result")
        } finally {
            conn?.disconnect()
        }
    }

    private var nextId = 1
    private fun request(method: String, params: JSONObject = JSONObject(), timeoutMs: Int = 20_000): JSONObject? =
        post(JSONObject().put("jsonrpc", "2.0").put("id", nextId++).put("method", method).put("params", params), timeoutMs)

    private fun ensureSession() {
        request(
            "initialize",
            JSONObject().put("protocolVersion", PROTOCOL).put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "claude-phone").put("version", "1")),
        )
        post(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), 10_000)
    }

    fun listTools(): List<Tool> {
        ensureSession()
        val tools = request("tools/list")?.optJSONArray("tools") ?: JSONArray()
        return List(tools.length()) { i ->
            val t = tools.getJSONObject(i)
            val a = t.optJSONObject("annotations")
            Tool(
                t.getString("name"),
                t.optString("description"),
                (t.optJSONObject("inputSchema") ?: JSONObject().put("type", "object")).toString(),
                readOnly = a?.takeIf { it.has("readOnlyHint") }?.optBoolean("readOnlyHint"),
                destructive = a?.takeIf { it.has("destructiveHint") }?.optBoolean("destructiveHint"),
            )
        }
    }

    fun call(tool: String, args: JSONObject): CallResult {
        val result = try {
            request("tools/call", JSONObject().put("name", tool).put("arguments", args), timeoutMs = CALL_TIMEOUT_MS)
        } catch (e: McpException) {
            // A stateful server may have forgotten our session: start one and try once more.
            ensureSession()
            request("tools/call", JSONObject().put("name", tool).put("arguments", args), timeoutMs = CALL_TIMEOUT_MS)
        } ?: return CallResult("(no result)", null, true)
        val content = result.optJSONArray("content") ?: JSONArray()
        val text = StringBuilder()
        var image: ByteArray? = null
        for (i in 0 until content.length()) {
            val c = content.getJSONObject(i)
            when (c.optString("type")) {
                "text" -> text.append(if (text.isEmpty()) "" else "\n").append(c.optString("text"))
                "image" -> if (image == null && c.optString("mimeType") == "image/jpeg") {
                    image = runCatching { Base64.decode(c.optString("data"), Base64.DEFAULT) }.getOrNull()
                }
            }
        }
        return CallResult(text.toString().ifBlank { "(no text)" }, image, result.optBoolean("isError", false))
    }

    class McpException(message: String) : Exception(message)

    companion object {
        const val PROTOCOL = "2025-06-18"

        /**
         * Read timeout for one tools/call. Real calls finish in 0.3-8 s (30 texts from the bridge is the
         * slowest); a hung server used to hold the turn silent until the 30 s tool cap or the screen
         * went off. Two tries (session restart) still fit inside ToolRegistry's 30 s cap.
         */
        const val CALL_TIMEOUT_MS = 14_000
    }
}

/** One remote MCP tool, run like any phone tool. Tools that delete, send or pay need a spoken yes first. */
internal class McpPhoneTool(private val server: McpServer, private val tool: McpServer.Tool) : PhoneTool {
    private val askFirst = askFirstVerb(tool.name)
    private val id = "${server.name}/${tool.name}"

    // The model just calls the tool; the phone itself holds these until the user says yes, so
    // there's no "confirmed" flag for the model to get wrong.
    override val spec = ToolSpec(tool.name, tool.description, tool.inputSchema)
    override val lockAccess = LockAccess.PERSONAL

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        if (askFirst != null && !PendingMcp.takeApproved(id, input)) {
            PendingMcp.ask(id, input, askFirst)
            return ToolResult(
                "Held: this needs the user's yes first, and nothing was changed or sent. Ask one short question " +
                    "naming exactly what will happen, and to whom if it goes to someone (\"Delete the task Buy milk?\", " +
                    "\"Email Sam that you're running late?\"), and call listen_for_reply. If they say yes, call this " +
                    "tool again with exactly the same input; if not, drop it.",
            )
        }
        return call(input)
    }

    private fun call(args: JSONObject): ToolResult {
        val r = try {
            server.call(spec.name, args)
        } catch (e: Exception) {
            return ToolResult("${server.name} couldn't be reached (${e.javaClass.simpleName}). Say so in a few words.", isError = true)
        }
        return ToolResult(r.text, isError = r.isError, imageJpeg = r.imageJpeg)
    }

    companion object {
        /** Always the action itself, wherever it is in the name. */
        private val ACTIONS = setOf(
            "delete", "remove", "archive", "purge", "destroy", "erase", "trash", "clear", "send", "publish", "pay",
        )

        /** An action too ("post_update"), unless the name is about looking at or marking one ("get_message"). */
        private val ACTIONS_OR_THINGS = setOf("post", "share", "invite", "transfer", "email", "message")
        private val HARMLESS_FIRST = setOf(
            "get", "list", "read", "search", "find", "fetch", "view", "look", "show", "count", "check", "describe",
            "download", "summarize", "mark", "label", "star", "pin", "flag", "mute", "edit", "update",
        )

        /**
         * The verb that makes a tool wait for a yes, or null when it runs right away: deleting, and
         * anything that goes out to other people or moves money. Only the tool's name decides. The server's
         * own labels can't: servers call every edit "destructive" (Todoist does for completing or
         * rescheduling a task), and asking before those would make the assistant tiresome, while a server
         * that calls a deletion "read-only" must not get to skip the question.
         */
        fun askFirstVerb(name: String): String? {
            val words = nameWords(name)
            return words.withIndex().firstOrNull { (i, w) ->
                w in ACTIONS || (w in ACTIONS_OR_THINGS && words.take(i).none { it in HARMLESS_FIRST })
            }?.value
        }

        /** "deleteTask", "delete-task" and "todo.delete_task" all have the word "delete". */
        private fun nameWords(name: String): List<String> = name
            .replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            .replace(Regex("([A-Z])([A-Z][a-z])"), "$1 $2")
            .lowercase(java.util.Locale.ROOT)
            .split(Regex("[^a-z]+"))
            .filter { it.isNotEmpty() }
    }
}

/** The MCP call waiting for a yes: which tool, with exactly what input. [Approvals] holds it. */
internal object PendingMcp {
    private data class Ask(val tool: String, val args: String)

    fun ask(tool: String, args: JSONObject, verb: String) = Approvals.ask(Ask(tool, canonical(args)), listOf(verb))

    /** True, once, when the user said yes to this exact call. */
    fun takeApproved(tool: String, args: JSONObject): Boolean {
        val wanted = Ask(tool, canonical(args))
        return Approvals.takeApproved { it.takeIf { waiting -> waiting == wanted } } != null
    }

    private fun canonical(o: JSONObject): String = o.keys().asSequence().sorted().joinToString(",") { "$it=${o.opt(it)}" }
}

/** Which MCP servers the phone uses, and their cached tool lists. */
internal object McpTools {
    private const val TAG = "Mcp"
    private const val PREFS = "mcp_tools"
    private const val REFRESH_MS = 24L * 60 * 60 * 1000
    const val BRIDGE_ID = "bridge"

    /** The bridge's texts MCP: reads only. Sending stays on the phone's own draft card and spoken yes. */
    private val BRIDGE_TOOLS = setOf("list_texts", "look_at_text_photo", "bridge_status")

    /** Phone tools that the bridge MCP replaces when it's on. */
    val REPLACED_BY_BRIDGE = setOf("read_texts", "look_at_text_photo")

    fun bridgeEnabled(context: Context): Boolean {
        val prefs = Prefs(context)
        return prefs.mcpTexts && BridgeClient.configured(context)
    }

    private fun bridgeServer(context: Context): McpServer? {
        val prefs = Prefs(context)
        val base = prefs.bridgeUrl ?: return null
        return McpServer("the Google Messages bridge", "$base/mcp", prefs.bridgeToken)
    }

    /** The tools in use for a server: the user's pick, or null for all of them (the default). */
    fun selected(c: lol.fucking.phone.settings.McpServerConfig): Set<String>? = c.tools

    /** Every tool name a server offered last time it answered. */
    fun cachedNames(context: Context, id: String): List<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("tools_$id", null)
            ?.let { runCatching { JSONArray(it) }.getOrNull() }
            ?.let { a -> List(a.length()) { a.getJSONObject(it).getString("name") } }
            .orEmpty()

    /** Every server switched on, with the id its tool list is cached under. */
    private fun activeServers(context: Context): List<Pair<String, McpServer>> {
        val prefs = Prefs(context)
        val out = mutableListOf<Pair<String, McpServer>>()
        if (bridgeEnabled(context)) bridgeServer(context)?.let { out += BRIDGE_ID to it }
        prefs.mcpServers.filter { it.enabled }.forEach { s -> out += s.id to McpServer(s.name, s.url) { r -> McpAuth.token(context, s.id, r) } }
        return out
    }

    /**
     * The MCP tools to offer this session, from the cache; a stale or missing list refreshes in the
     * background for next time. A tool whose name another tool already has is skipped.
     */
    fun phoneTools(context: Context, taken: Set<String>): List<PhoneTool> {
        val store = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val names = taken.toMutableSet()
        val picked = Prefs(context).mcpServers.associate { it.id to selected(it) }
        val out = mutableListOf<PhoneTool>()
        var stale = false
        for ((id, server) in activeServers(context)) {
            val cached = store.getString("tools_$id", null)
            if (cached == null || System.currentTimeMillis() - store.getLong("at_$id", 0) > REFRESH_MS) stale = true
            val list = runCatching { JSONArray(cached ?: "[]") }.getOrDefault(JSONArray())
            for (i in 0 until list.length()) {
                val t = list.getJSONObject(i)
                val name = t.getString("name")
                if (id == BRIDGE_ID && name !in BRIDGE_TOOLS) continue
                picked[id]?.let { if (name !in it) continue }
                if (!names.add(name)) continue
                out += McpPhoneTool(
                    server,
                    McpServer.Tool(
                        name, t.optString("description"), t.optString("schema"),
                        readOnly = if (t.isNull("read_only")) null else t.optBoolean("read_only"),
                        destructive = if (t.isNull("destructive")) null else t.optBoolean("destructive"),
                    ),
                )
            }
        }
        if (stale) refresh(context)
        return out
    }

    /** How many tools a server offered last time, or null if it never answered. */
    fun cachedCount(context: Context, id: String): Int? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("tools_$id", null)
            ?.let { runCatching { JSONArray(it).length() }.getOrNull() }

    fun forget(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("tools_$id").remove("at_$id").apply()
    }

    /** Connects to one server now and caches its tools. Blocking: call off the main thread. Returns the tool count. */
    fun check(context: Context, id: String): Result<Int> {
        val server = if (id == BRIDGE_ID) bridgeServer(context) else Prefs(context).mcpServers.firstOrNull { it.id == id }
            ?.let { s -> McpServer(s.name, s.url) { r -> McpAuth.token(context, s.id, r) } }
        server ?: return Result.failure(IllegalStateException("not set up"))
        return runCatching { server.listTools() }.map { tools ->
            save(context, id, tools)
            tools.size
        }
    }

    private fun save(context: Context, id: String, tools: List<McpServer.Tool>) {
        val arr = JSONArray()
        tools.forEach {
            arr.put(
                JSONObject().put("name", it.name).put("description", it.description).put("schema", it.inputSchema)
                    .put("read_only", it.readOnly ?: JSONObject.NULL).put("destructive", it.destructive ?: JSONObject.NULL)
            )
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("tools_$id", arr.toString()).putLong("at_$id", System.currentTimeMillis()).apply()
    }

    /** Fetches every active server's tool list in the background and caches it for the next session. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        thread(name = "mcp-refresh", isDaemon = true) {
            for ((id, server) in activeServers(app)) {
                runCatching { server.listTools() }
                    .onSuccess { save(app, id, it); Log.i(TAG, "$id tools cached: ${it.size}") }
                    .onFailure { Log.w(TAG, "$id tools refresh failed: ${it.javaClass.simpleName}") }
            }
        }
    }
}
