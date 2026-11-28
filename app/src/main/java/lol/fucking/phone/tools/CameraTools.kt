package lol.fucking.phone.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lol.fucking.phone.core.ConvLog
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor

/**
 * "What am I looking at?": one still from the back camera, no preview, for Claude to look at.
 * The camera is open only for the capture (about a second, capped at 6 s), never kept or saved.
 */
internal class LookThroughCameraTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "look_through_camera",
        description = "Takes one picture with the phone's back camera and shows it to you, for questions " +
            "about what the user is pointing the phone at (\"what am I looking at?\", \"what plant is this?\", " +
            "\"read this sign\", \"how much is this worth?\"). The picture isn't saved. If it's too dark or " +
            "blurry to tell, say so and ask them to hold steady and try again.",
        inputSchema = Schema.obj(),
    )

    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.CAMERA)

    override fun chipFor(input: JSONObject) = "Looking through the camera…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val started = System.currentTimeMillis()
        val raw = withTimeoutOrNull(6_000L) { OneShotCamera.capture(ctx.context) }
            ?: return@withContext fail("The camera couldn't take a picture right now. Say so in a few words.", "Camera unavailable")
        val jpeg = runCatching { scaled(raw) }.getOrNull()
            ?: return@withContext fail("The picture couldn't be read. Say so in a few words.", "Camera failed")
        ConvLog.event("camera_shot", "ms", System.currentTimeMillis() - started, "bytes", jpeg.size)
        ToolResult(
            "A picture just taken with the back camera, of what the user is pointing the phone at. " +
                "Answer their question from what's visible, briefly.",
            chip = "Looked through the camera",
            imageJpeg = jpeg,
        )
    }

    /** At most 1568 px on the long side (what Claude reads at full detail); applies EXIF rotation. */
    private fun scaled(bytes: ByteArray): ByteArray {
        val src = ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val scale = minOf(1f, 1568f / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            bmp.recycle()
            out.toByteArray()
        }
    }
}

/**
 * Camera2 still capture without a preview: small YUV frames run auto-exposure and focus until they
 * settle (or 1.5 s), then one JPEG. Everything is closed before returning.
 */
internal object OneShotCamera {
    private const val SETTLE_MS = 1_500L

    @SuppressLint("MissingPermission")
    suspend fun capture(context: Context): ByteArray? {
        val manager = context.getSystemService(CameraManager::class.java) ?: return null
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return null
        val chars = manager.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        // A still around 2 MP is plenty once it's scaled to 1568 px, and much faster than full size.
        val jpegSize = map.getOutputSizes(ImageFormat.JPEG).filter { it.width * it.height <= 2_400_000 }
            .maxByOrNull { it.width * it.height } ?: map.getOutputSizes(ImageFormat.JPEG).minBy { it.width * it.height }
        val yuvSize = map.getOutputSizes(ImageFormat.YUV_420_888).filter { it.width <= 640 }
            .maxByOrNull { it.width * it.height } ?: Size(640, 480)

        val thread = HandlerThread("one-shot-camera").apply { start() }
        val handler = Handler(thread.looper)
        val executor = Executor { handler.post(it) }
        val preview = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 2)
        val still = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 1)
        preview.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close() }, handler)
        var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        try {
            val opened = CompletableDeferred<CameraDevice?>()
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { opened.complete(camera) }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); opened.complete(null) }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); opened.complete(null) }
            })
            device = opened.await() ?: return null

            val configured = CompletableDeferred<CameraCaptureSession?>()
            device.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(preview.surface), OutputConfiguration(still.surface)),
                    executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) { configured.complete(s) }
                        override fun onConfigureFailed(s: CameraCaptureSession) { configured.complete(null) }
                    },
                )
            )
            session = configured.await() ?: return null

            // Let exposure and focus settle on the small frames.
            val settled = CompletableDeferred<Unit>()
            val warm = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }.build()
            session.setRepeatingRequest(warm, object : CameraCaptureSession.CaptureCallback() {
                private var frames = 0
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    frames++
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    val af = result.get(CaptureResult.CONTROL_AF_STATE)
                    val aeOk = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                    val afOk = af == null || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                        af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_INACTIVE
                    if (frames >= 4 && aeOk && afOk) settled.complete(Unit)
                }
            }, handler)
            withTimeoutOrNull(SETTLE_MS) { settled.await() }

            val shot = CompletableDeferred<ByteArray?>()
            still.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img == null) { shot.complete(null); return@setOnImageAvailableListener }
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                img.close()
                shot.complete(bytes)
            }, handler)
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(still.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                // Upright for a phone held in portrait, the way people point it at things.
                set(CaptureRequest.JPEG_ORIENTATION, sensor)
                set(CaptureRequest.JPEG_QUALITY, 90.toByte())
            }.build()
            session.capture(request, null, handler)
            return shot.await()
        } catch (e: Exception) {
            ConvLog.event("camera_failed", "error", e.javaClass.simpleName)
            return null
        } finally {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { preview.close() }
            runCatching { still.close() }
            thread.quitSafely()
        }
    }
}
