package lol.fucking.phone.tools

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.util.Locale

// ---------------------------------------------------------------------------------------------
// Browser
// ---------------------------------------------------------------------------------------------

private val DOMAIN_LIKE = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+(:\\d+)?(/.*)?$")

/** An http(s) URL from what the model gave, adding https:// to a bare domain; null if not web. */
private fun webUri(raw: String): Uri? {
    val s = raw.trim()
    val withScheme = when {
        s.startsWith("http://", ignoreCase = true) || s.startsWith("https://", ignoreCase = true) -> s
        !s.contains("://") && DOMAIN_LIKE.matches(s) -> "https://$s"
        else -> return null
    }
    val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if (scheme != "http" && scheme != "https") return null
    if (uri.host.isNullOrBlank()) return null
    return uri
}

private suspend fun openInBrowser(ctx: ToolContext, uri: Uri, spoken: String): ToolResult {
    if (!ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to open the browser")
    val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
    if (!ctx.context.launch(intent)) return fail("No browser on this phone can open that.", "No browser")
    return ok("Opened $spoken.", "Opened $spoken")
}

internal class OpenUrlTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "open_url",
        description = "Opens a web page in the browser (http or https only), e.g. a site the user " +
            "named (\"open the weather.gov site\"). Asks the user to unlock first when locked. The " +
            "assistant screen closes so the page is visible, so keep the reply to a few words and " +
            "never read the address aloud.",
        inputSchema = Schema.obj(
            "url" to Schema.string("Full http(s) URL, or a bare domain like example.com."),
            required = listOf("url"),
        ),
    )

    override fun chipFor(input: JSONObject): String =
        input.str("url")?.let { webUri(it)?.host }?.let { "Opening $it" } ?: "Opening page"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val raw = input.requireStr("url")
        val uri = webUri(raw) ?: throw BadInput("\"url\" must be an http or https web address.")
        return openInBrowser(ctx, uri, uri.host!!.removePrefix("www."))
    }
}

internal class SearchWebTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "search_web",
        description = "Opens Google search results in the browser for the user to look at. Use only " +
            "when the user wants to see results on the screen (\"search for running shoes\", \"show me " +
            "pictures of...\", \"look up ... on my phone\"). When they want an answer, answer it " +
            "yourself (or hand off for current information) instead of opening a page. Asks the user to " +
            "unlock first when locked.",
        inputSchema = Schema.obj(
            "query" to Schema.string("What to search for."),
            required = listOf("query"),
        ),
    )

    override fun chipFor(input: JSONObject) = "Searching for ${input.str("query") ?: "that"}"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val query = input.requireStr("query")
        if (query.length > 500) throw BadInput("\"query\" is too long.")
        val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
        return openInBrowser(ctx, uri, "search results for $query")
    }
}

// ---------------------------------------------------------------------------------------------
// Camera
// ---------------------------------------------------------------------------------------------

private const val GOOGLE_CAMERA = "com.google.android.GoogleCamera"
private val CAMERA_MODES = listOf("photo", "video", "selfie")

internal class OpenCameraTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "open_camera",
        description = "Opens the camera ready to shoot: photo (default), video, or selfie (front " +
            "camera). Photo and selfie open over the lock screen; video asks to unlock first. The " +
            "assistant screen closes so the viewfinder is visible: confirm in two or three words.",
        inputSchema = Schema.obj(
            "mode" to Schema.string("photo, video, or selfie.", CAMERA_MODES),
        ),
    )

    override fun chipFor(input: JSONObject): String = when (input.str("mode")?.lowercase()) {
        "video" -> "Opening the video camera"
        "selfie" -> "Opening the selfie camera"
        else -> "Opening the camera"
    }

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val mode = input.choice("mode", CAMERA_MODES,
            mapOf("picture" to "photo", "camera" to "photo", "still" to "photo", "record" to "video",
                "front" to "selfie", "front_camera" to "selfie")) ?: "photo"
        val context = ctx.context
        val locked = ctx.isLocked()
        if (mode == "video" && locked && !ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to record video")
        val action = when {
            mode == "video" -> MediaStore.INTENT_ACTION_VIDEO_CAMERA
            ctx.isLocked() -> MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE
            else -> MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
        }
        val intent = Intent(action)
        if (mode == "selfie") {
            intent.putExtra("android.intent.extras.CAMERA_FACING", 1)
                .putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                .putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
                .putExtra("com.google.assistant.extra.USE_FRONT_CAMERA", true)
        }
        if (context.canHandle(intent, GOOGLE_CAMERA)) intent.setPackage(GOOGLE_CAMERA)
        if (!context.launch(intent)) return fail("No camera app on this phone opens that way.", "No camera app")
        val text = when (mode) {
            "video" -> "Video camera's open."
            "selfie" -> "Selfie camera's open."
            else -> "Camera's open."
        }
        return ok(text, text.removeSuffix("."))
    }
}
