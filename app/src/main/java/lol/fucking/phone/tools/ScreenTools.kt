package lol.fucking.phone.tools

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import lol.fucking.phone.ui.CardWindow
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * "What's on my screen?": hides the Claude card for a moment, screenshots what's under it through the
 * shell, and hands the model the image. Only runs when the user asks; nothing is kept on the phone.
 */
internal class LookAtScreenTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "look_at_screen",
        description = "Takes a screenshot of whatever app is open under you (the user's screen) and " +
            "shows it to you. Use it whenever the user refers to something on their screen: \"what's on " +
            "my screen\", \"summarize this\", \"what does this say\", \"who is this\", \"reply to this\", " +
            "\"add this to my calendar\", \"translate this\". Not for \"what am I looking at\" with the phone pointed at something: that's look_through_camera. Then answer about what you see; act on it " +
            "with your other tools when asked. Banking and password screens come back black. " +
            "Lead-in: \"Let me look.\"",
        inputSchema = Schema.obj(),
    )

    // Screen content is personal: on the lock screen it follows the personal-results setting.
    override val lockAccess = LockAccess.UNLOCK

    override fun chipFor(input: JSONObject) = "Looking at your screen"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val png = try {
            CardWindow.setHidden(true)
            ctx.shell.captureScreen()
        } finally {
            CardWindow.setHidden(false)
        }
            ?: return fail(
                "Couldn't take a screenshot: the Shizuku helper isn't running. Tell the user to open Shizuku and tap Start.",
                "Shizuku not running",
            )
        val jpeg = withContext(Dispatchers.Default) { toJpeg(png) }
            ?: return fail("The screenshot couldn't be read.", "Screenshot failed")
        if (jpeg.blank) {
            return ok(
                "The screenshot came back black: the app on screen blocks screenshots (banking, passwords, " +
                    "some video apps). Tell the user you can't see that app.",
                "Screen is protected",
            )
        }
        Log.d(TAG, "screenshot ${png.size / 1024} KB png -> ${jpeg.bytes.size / 1024} KB jpeg ${jpeg.width}x${jpeg.height}")
        return ToolResult(
            "Screenshot of the user's screen (the app under you; your own card was hidden). " +
                "Answer from what's visible; if text is too small to read, say so.",
            chip = "Looked at your screen",
            imageJpeg = jpeg.bytes,
        )
    }

    private class Jpeg(val bytes: ByteArray, val width: Int, val height: Int, val blank: Boolean)

    /** Downscales to <= 1568 px long edge (the model's sweet spot) and re-encodes as JPEG. */
    private fun toJpeg(png: ByteArray): Jpeg? {
        val full = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return null
        val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(full.width, full.height))
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true)
                .also { full.recycle() }
        } else full
        val blank = isBlank(bmp)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        val result = Jpeg(out.toByteArray(), bmp.width, bmp.height, blank)
        bmp.recycle()
        return result
    }

    /** True when nearly every sampled pixel is black (a FLAG_SECURE window). Ignores the status bar. */
    private fun isBlank(bmp: Bitmap): Boolean {
        val top = bmp.height / 10
        var dark = 0
        var total = 0
        for (y in top until bmp.height step maxOf(1, bmp.height / 40)) {
            for (x in 0 until bmp.width step maxOf(1, bmp.width / 20)) {
                val c = bmp.getPixel(x, y)
                val lum = ((c shr 16) and 0xff) + ((c shr 8) and 0xff) + (c and 0xff)
                if (lum < 24) dark++
                total++
            }
        }
        return total > 0 && dark > total * 0.98
    }

    private companion object {
        const val TAG = "LookAtScreen"
        const val MAX_EDGE = 1568
    }
}
