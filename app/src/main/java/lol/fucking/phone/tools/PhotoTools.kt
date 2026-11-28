package lol.fucking.phone.tools

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import lol.fucking.phone.core.LockAccess
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.core.ConvLog
import lol.fucking.phone.core.PendingPhotos
import lol.fucking.phone.core.PendingTexts
import android.content.Intent
import lol.fucking.phone.core.ToolContext
import lol.fucking.phone.core.ToolResult
import lol.fucking.phone.core.ToolSpec
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

// ---------------------------------------------------------------------------------------------
// Photos on the phone: find them by day and album, show them as a card, and let Claude look at one.
// Reads MediaStore only; nothing leaves the phone except an image Claude is asked to look at.

private const val MAX_EDGE = 1568

internal data class FoundPhoto(val id: Long, val uri: Uri, val takenAt: Long, val album: String?, val screenshot: Boolean)

/** The last find_photos result, so "look at the second one" works. In memory only. */
internal object RecentPhotos {
    @Volatile var list: List<FoundPhoto> = emptyList()
}

private fun query(context: Context, fromMs: Long?, toMs: Long?, kind: String, limit: Int): List<FoundPhoto> {
    val cols = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DATE_TAKEN,
        MediaStore.Images.Media.DATE_ADDED,
        MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Images.Media.RELATIVE_PATH,
    )
    val where = ArrayList<String>()
    val args = ArrayList<String>()
    // DATE_TAKEN is in ms; fall back to DATE_ADDED (seconds) for images without EXIF time.
    val taken = "COALESCE(${MediaStore.Images.Media.DATE_TAKEN}, ${MediaStore.Images.Media.DATE_ADDED} * 1000)"
    fromMs?.let { where += "$taken >= ?"; args += it.toString() }
    toMs?.let { where += "$taken < ?"; args += it.toString() }
    when (kind) {
        "screenshot" -> where += "(${MediaStore.Images.Media.RELATIVE_PATH} LIKE '%Screenshots%' OR ${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} LIKE 'Screenshots')"
        "photo" -> where += "(${MediaStore.Images.Media.RELATIVE_PATH} LIKE 'DCIM/%' AND ${MediaStore.Images.Media.RELATIVE_PATH} NOT LIKE '%Screenshots%')"
    }
    val out = ArrayList<FoundPhoto>()
    context.contentResolver.query(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols,
        where.joinToString(" AND ").ifEmpty { null }, args.toTypedArray().ifEmpty { null },
        "$taken DESC",
    )?.use { c ->
        while (c.moveToNext() && out.size < limit) {
            val id = c.getLong(0)
            val takenAt = if (!c.isNull(1)) c.getLong(1) else c.getLong(2) * 1000
            val path = c.getString(4).orEmpty()
            val album = c.getString(3)
            out += FoundPhoto(
                id = id,
                uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id),
                takenAt = takenAt,
                album = album,
                screenshot = "Screenshots" in path || album == "Screenshots",
            )
        }
    }
    return out
}

/**
 * Photos named the way the model names them: numbers from the last find_photos ("2", "1,3",
 * "1-4"), "all" of them, or latest / latest_photo / latest_screenshot. Empty when none match.
 */
internal fun pickPhotos(context: Context, which: String?): List<FoundPhoto> {
    val w = (which ?: "latest").trim().lowercase()
    when (w) {
        "latest_screenshot" -> return query(context, null, null, "screenshot", 1)
        "latest_photo" -> return query(context, null, null, "photo", 1)
        "latest", "" -> return query(context, null, null, "any", 1)
        "all" -> return RecentPhotos.list
    }
    val picked = LinkedHashSet<Int>()
    for (part in w.split(',', ' ', ';').filter { it.isNotBlank() }) {
        val range = part.split('-').mapNotNull { it.trim().toIntOrNull() }
        when (range.size) {
            1 -> picked += range[0]
            2 -> if (range[1] >= range[0] && range[1] - range[0] < 20) picked += range[0]..range[1]
        }
    }
    return picked.mapNotNull { RecentPhotos.list.getOrNull(it - 1) }
}

/** Coordinates for a place name, from the phone's geocoder (no API key), or null. */
@Suppress("DEPRECATION")
private fun geocode(context: Context, place: String): Pair<Double, Double>? = runCatching {
    if (!android.location.Geocoder.isPresent()) return null
    android.location.Geocoder(context).getFromLocationName(place, 1)?.firstOrNull()?.let { it.latitude to it.longitude }
}.getOrNull()

/** Where a photo was taken, from its EXIF (needs ACCESS_MEDIA_LOCATION, else Android strips it). */
private fun photoLatLng(context: Context, uri: Uri): Pair<Double, Double>? = runCatching {
    // A seekable descriptor lets ExifInterface jump to the header instead of streaming the file.
    context.contentResolver.openFileDescriptor(MediaStore.setRequireOriginal(uri), "r")?.use { pfd ->
        val ll = FloatArray(2)
        if (android.media.ExifInterface(pfd.fileDescriptor).getLatLong(ll)) ll[0].toDouble() to ll[1].toDouble() else null
    }
}.getOrNull()

/** The newest photos taken within [radiusKm] of [center], checking at most [scan] candidates. */
private fun nearPlace(
    context: Context, center: Pair<Double, Double>, radiusKm: Double,
    fromMs: Long?, toMs: Long?, kind: String, limit: Int, scan: Int = 300,
): List<FoundPhoto> {
    val out = ArrayList<FoundPhoto>()
    val dist = FloatArray(1)
    val started = System.currentTimeMillis()
    var checked = 0
    var located = 0
    for (p in query(context, fromMs, toMs, kind, scan)) {
        if (System.currentTimeMillis() - started > 12_000) break
        checked++
        val at = photoLatLng(context, p.uri) ?: continue
        located++
        android.location.Location.distanceBetween(center.first, center.second, at.first, at.second, dist)
        if (dist[0] <= radiusKm * 1000) {
            out += p
            if (out.size >= limit) break
        }
    }
    ConvLog.event("photo_place_scan", "checked", checked, "located", located, "found", out.size, "ms", System.currentTimeMillis() - started)
    return out
}

private fun dayStart(date: LocalDate): Long = date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

private fun mediaPermission(): String = Manifest.permission.READ_MEDIA_IMAGES

internal class FindPhotosTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "find_photos",
        description = "Finds photos and screenshots on the phone, newest first, and shows them on screen " +
            "as thumbnails the user can tap to open. Filter by day range (from/to as YYYY-MM-DD, worked " +
            "out from the context date: \"Saturday\", \"last week\", \"today\"), kind (photo = camera, " +
            "screenshot, any) and place (near: a place name or address, \"Yosemite\", \"Central Park\"; " +
            "checks the newest few hundred photos). Can't search by what's in the picture; to answer about a photo's content " +
            "use look_at_photo on one of the results. Results are numbered for look_at_photo.",
        inputSchema = Schema.obj(
            "from" to Schema.string("First day, YYYY-MM-DD. Leave both from and to out for the newest photos; only add dates when the user named a day."),
            "to" to Schema.string("Last day (inclusive), YYYY-MM-DD. Omit for up to now."),
            "kind" to Schema.string("photo (camera), screenshot, or any. Default any.", listOf("photo", "screenshot", "any")),
            "limit" to Schema.integer("How many, default 6.", 1, 12),
            "near" to Schema.string("Optional place name or address the photos were taken at. A specific place works best."),
            "radius_km" to Schema.integer("How far from that place counts, default 3. Bigger for a whole city or park.", 1, 50),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) =
        if (input.str("near").isNullOrBlank()) listOf(mediaPermission())
        else listOf(mediaPermission(), Manifest.permission.ACCESS_MEDIA_LOCATION)

    override fun chipFor(input: JSONObject) = input.str("near")?.let { "Finding photos from $it…" } ?:
        if (input.str("kind") == "screenshot") "Finding screenshots…" else "Finding photos…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val from = input.str("from")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val to = input.str("to")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val kind = input.choice("kind", listOf("photo", "screenshot", "any"), emptyMap()) ?: "any"
        val limit = (input.int("limit") ?: 6).coerceIn(1, 12)
        val near = input.str("near")?.takeIf { it.isNotBlank() }
        if (near != null) {
            val center = geocode(ctx.context, near)
                ?: return@withContext fail("Couldn't find a place called \"$near\". Ask for a more specific place or address.", "Unknown place")
            val radius = (input.int("radius_km") ?: 3).coerceIn(1, 50).toDouble()
            val found = nearPlace(ctx.context, center, radius, from?.let(::dayStart), to?.plusDays(1)?.let(::dayStart), kind, limit)
            RecentPhotos.list = found
            if (found.isEmpty()) return@withContext ok("No photos within ${radius.toInt()} km of $near among the recent ones.", "No photos there")
            val today = LocalDate.now()
            val lines = found.mapIndexed { i, p ->
                val t = Instant.ofEpochMilli(p.takenAt).atZone(ZoneId.systemDefault())
                "${i + 1}. ${if (p.screenshot) "Screenshot" else "Photo"}, ${TimeFmt.day(t.toLocalDate(), today)} at ${TimeFmt.clock(ctx.context, t)}"
            }
            return@withContext ok(
                "Found ${found.size} photos taken near $near (newest first), shown on screen:\n" + lines.joinToString("\n"),
                "${found.size} from $near",
            ).copy(card = RichCard.Photos(found.map { it.uri.toString() }))
        }
        val ranged = query(ctx.context, from?.let(::dayStart), to?.plusDays(1)?.let(::dayStart), kind, limit)
        // A range the model picked can miss recent photos; fall back to the newest rather than "none".
        val fellBack = ranged.isEmpty() && (from != null || to != null)
        val found = if (fellBack) query(ctx.context, null, null, kind, limit) else ranged
        RecentPhotos.list = found
        val what = when (kind) { "screenshot" -> "screenshots"; "photo" -> "photos"; else -> "photos or screenshots" }
        if (found.isEmpty()) return@withContext ok("No $what in that range.", "No photos")
        val today = LocalDate.now()
        val lines = found.mapIndexed { i, p ->
            val t = Instant.ofEpochMilli(p.takenAt).atZone(ZoneId.systemDefault())
            "${i + 1}. ${if (p.screenshot) "Screenshot" else "Photo"}, ${TimeFmt.day(t.toLocalDate(), today)} at ${TimeFmt.clock(ctx.context, t)}"
        }
        ok(
            (if (fellBack) "None in that range, so here are the newest. " else "") +
                "Found ${found.size} $what (newest first), shown on screen:\n" + lines.joinToString("\n"),
            "${found.size} ${if (found.size == 1) what.removeSuffix("s") else what}",
        ).copy(card = RichCard.Photos(found.map { it.uri.toString() }))
    }
}

internal class LookAtPhotoTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "look_at_photo",
        description = "Shows you one photo or screenshot from the phone so you can answer about it " +
            "(\"what's in my last photo\", \"read the text in my last screenshot\", \"who's in the second " +
            "one\"). Pick it by its number from find_photos, or latest / latest_screenshot / latest_photo. " +
            "Lead-in: \"Let me look.\"",
        inputSchema = Schema.obj(
            "which" to Schema.string("A number from the last find_photos, or latest, latest_photo, latest_screenshot."),
            required = listOf("which"),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) = listOf(mediaPermission())

    override fun chipFor(input: JSONObject) = "Looking at the photo…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val which = input.requireStr("which").trim().lowercase()
        val photo = which.toIntOrNull()?.let { RecentPhotos.list.getOrNull(it - 1) }
            ?: when (which) {
                "latest_screenshot" -> query(ctx.context, null, null, "screenshot", 1).firstOrNull()
                "latest_photo" -> query(ctx.context, null, null, "photo", 1).firstOrNull()
                else -> query(ctx.context, null, null, "any", 1).firstOrNull()
            }
            ?: return@withContext fail("No such photo. Use find_photos first, or ask which one.", "No photo")
        val jpeg = runCatching { toJpeg(ctx.context, photo.uri) }.getOrNull()
            ?: return@withContext fail("That photo couldn't be opened.", "Couldn't open photo")
        val t = Instant.ofEpochMilli(photo.takenAt).atZone(ZoneId.systemDefault())
        ToolResult(
            "${if (photo.screenshot) "Screenshot" else "Photo"} from ${TimeFmt.day(t.toLocalDate(), LocalDate.now())} at " +
                "${TimeFmt.clock(ctx.context, t)}. Answer from what's visible.",
            chip = "Looked at the photo",
            imageJpeg = jpeg,
            card = RichCard.Photos(listOf(photo.uri.toString())),
        )
    }

    private fun toJpeg(context: Context, uri: Uri): ByteArray {
        val src = ImageDecoder.createSource(context.contentResolver, uri)
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        bmp.recycle()
        return out.toByteArray()
    }
}


/** A JPEG of the photo for MMS: longest edge [maxEdge], quality [quality]. */
internal fun jpegFor(context: Context, uri: Uri, maxEdge: Int, quality: Int): ByteArray {
    val src = ImageDecoder.createSource(context.contentResolver, uri)
    val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
        val scale = minOf(1f, maxEdge.toFloat() / maxOf(info.size.width, info.size.height))
        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    val out = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
    bmp.recycle()
    return out.toByteArray()
}

/**
 * Sends the photo as a picture message, the same way a text goes out. True when the phone accepted it.
 * Sized for carrier limits (about 300 KB).
 */
internal fun sendPhotoMms(context: Context, number: String, uri: Uri): Boolean = runCatching {
    val jpeg = jpegFor(context, uri, maxEdge = 1280, quality = 75)
    val subId = lol.fucking.phone.settings.Prefs(context).smsSubId
    // Through the bridge when it's set up (as RCS from the chosen line); MMS otherwise or on failure.
    if (BridgeClient.usable(context, subId) && BridgeClient.sendPhoto(context, subId, number, jpeg) == null) {
        lol.fucking.phone.core.ConvLog.event("photo_sent_via", "via", "bridge")
        RecentPeople.note(context, number)
        return@runCatching true
    }
    MmsSender.send(context, number, jpeg, "").also {
        lol.fucking.phone.core.ConvLog.event("photo_sent_via", "via", "mms", "ok", it)
        if (it) RecentPeople.note(context, number)
    }
}.getOrDefault(false)

internal const val MAX_SEND = 10

/** Sends each photo in turn (RCS through the bridge, else MMS). Returns the ones that didn't go. */
internal fun sendPhotos(context: Context, number: String, uris: List<Uri>): List<Uri> =
    uris.filterNot { sendPhotoMms(context, number, it) }

/**
 * Opens Messages with the photo attached; the user taps send there. Tries the SMS compose intent
 * first, then a share to Messages, then the normal share sheet. False only if nothing can take it.
 */
internal fun openMessagesWithPhoto(context: Context, number: String, uri: Uri): Boolean {
    val clip = android.content.ClipData.newRawUri("photo", uri)
    val attempts = listOf(
        Intent(Intent.ACTION_SENDTO).apply {
            setDataAndType(Uri.parse("smsto:$number"), "image/*")
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra("address", number)
        },
        Intent(Intent.ACTION_SEND).apply {
            type = "image/*"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra("address", number)
            setPackage("com.google.android.apps.messaging")
        },
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
            },
            "Send photo",
        ),
    )
    for ((i, intent) in attempts.withIndex()) {
        intent.clipData = clip
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { context.startActivity(intent) }
            .onFailure { ConvLog.event("photo_handoff_failed", "attempt", i, "error", it.javaClass.simpleName, "detail", it.message) }
            .isSuccess
        if (ok) {
            ConvLog.event("photo_handoff", "attempt", i)
            return true
        }
    }
    return false
}

internal class SendPhotoTool(app: Context) : BaseTool(app) {
    override val lockAccess = LockAccess.MESSAGING

    override val spec = ToolSpec(
        name = "send_photo",
        description = "Sends photos or screenshots from the phone to a contact (up to $MAX_SEND). Pick them by " +
            "number from the last find_photos (\"2\", \"1,3\", \"1-4\", \"all\"), or latest / latest_screenshot / " +
            "latest_photo. The first call only drafts it on " +
            "screen with Send and Cancel: nothing goes out. Read it back and ask. Call again with confirmed true " +
            "only in a later turn, after the user says yes. Sending opens Messages with the photo attached, so " +
            "the user taps send there.",
        inputSchema = Schema.obj(
            "to" to Schema.string("Contact name or phone number."),
            "which" to Schema.string("Numbers from the last find_photos (\"2\", \"1,3\", \"1-4\", \"all\"), or latest, latest_photo, latest_screenshot. Default latest."),
            "confirmed" to Schema.boolean("Only true in a later turn, after the user said yes to the read-back. Omit on the first call."),
            required = listOf("to"),
        ),
    )

    override fun permissionsFor(input: JSONObject) = listOf(mediaPermission())

    override fun chipFor(input: JSONObject) = "Preparing the photo…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val to = input.requireStr("to")
        val found = when (val r = resolveRecipient(ctx.context, to, null, Purpose.TEXT)) {
            is Recipient.Problem -> return@withContext fail(r.message, "Which $to?")
            is Recipient.Found -> r
        }
        val photos = pickPhotos(ctx.context, input.str("which"))
        if (photos.isEmpty()) return@withContext fail("No such photo. Use find_photos first, or ask which one.", "No photo")
        if (photos.size > MAX_SEND) {
            return@withContext fail("That's ${photos.size} photos; send at most $MAX_SEND at once. Ask which ones.", "Too many photos")
        }
        val kind = when {
            photos.size > 1 -> "${photos.size} photos"
            photos[0].screenshot -> "screenshot"
            else -> "photo"
        }
        val uris = photos.joinToString("\n") { it.uri.toString() }
        val app = ctx.context.applicationContext

        if (input.bool("confirmed") != true) {
            PendingPhotos.draft(found.number, found.short, found.spoken, uris)
            ConvLog.event("photo_draft", "to", found.short, "count", photos.size)
            return@withContext ok(
                "Drafted on a card with Send and Cancel; nothing is sent yet. In one short sentence say " +
                    "it's the $kind to ${found.spoken}, ask \"Send ${if (photos.size > 1) "them" else "it"}?\", and call " +
                    "listen_for_reply. Don't say it hasn't been sent. Call again with " +
                    "confirmed true only in a later turn, after they say yes.",
                "Confirm the photo",
            ).copy(card = RichCard.PhotoDraft(found.short, uris))
        }
        val draft = PendingPhotos.take(found.number, uris)
            ?: return@withContext fail("No photo to ${found.spoken} is waiting for a yes. Read it back and ask first.", "Confirm first")
        if (!PendingPhotos.answeredSince(draft)) {
            return@withContext fail("The user hasn't said yes yet. Ask them first.", "Confirm first")
        }
        PendingPhotos.clear()
        val all = draft.uri.split('\n').map(Uri::parse)
        val unsent = sendPhotos(app, draft.number, all)
        if (unsent.isEmpty()) {
            ConvLog.event("photo_sent", "to", draft.short, "count", all.size)
            val viaMms = BridgeClient.configured(app) && BridgeClient.downRecently()
            return@withContext ok(
                "Sent the $kind to ${found.spoken}." + if (viaMms) " " + BridgeClient.DOWN_NOTE else "",
                if (viaMms) "Sent as MMS" else if (all.size > 1) "${all.size} photos sent" else "Photo sent",
            )
                .copy(card = RichCard.Photos(all.map { it.toString() }))
        }
        if (unsent.size < all.size) {
            return@withContext fail(
                "Sent ${all.size - unsent.size} of the ${all.size} photos to ${found.spoken}; ${unsent.size} didn't go through. Say so.",
                "Some photos didn't send",
            )
        }
        val uri = all[0]
        // MMS refused: hand it to Messages so the user can still send it in one tap.
        if (all.size > 1 || !openMessagesWithPhoto(app, draft.number, uri)) {
            return@withContext fail("Couldn't send the photo to ${found.spoken}.", "Couldn't send")
        }
        ConvLog.event("photo_opened", "to", draft.short)
        ok("Couldn't send it directly, so I opened Messages with the $kind to ${found.spoken}. Tell the user to tap send there.", "Photo ready to send")
    }
}

/** Lets Claude see a photo someone texted the user (through the Google Messages bridge). */
internal class LookAtTextPhotoTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "look_at_text_photo",
        description = "Shows you a photo someone texted the user, so you can say what's in it (\"what's " +
            "the picture Jamie sent?\", \"can you see the image from Mom?\"). Picks the newest photo, or " +
            "the newest from a person. Works for texts received through Google Messages.",
        inputSchema = Schema.obj(
            "from" to Schema.string("Only photos from this contact name or number. Leave out for the newest from anyone."),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) = listOf(Manifest.permission.READ_CONTACTS)

    override fun chipFor(input: JSONObject) = input.str("from")?.let { "Looking at $it's photo…" } ?: "Looking at the photo…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val context = ctx.context
        if (!BridgeClient.configured(context)) {
            return@withContext fail("Photos in texts can only be seen through the Google Messages bridge, which isn't set up.", "Can't see it")
        }
        val from = input.str("from")
        val numbers = from?.let { name ->
            if (looksLikeNumber(name)) listOf(name)
            else ContactBook.search(context, name, limit = 1).firstOrNull()?.numbers?.map { it.number }
        }
        val messages = BridgeClient.inbound(context, 40)
            ?: return@withContext fail(BridgeClient.READ_DOWN_NOTE, "Bridge down")
        val photo = messages.filter { it.media.startsWith("image/") }.firstOrNull { m ->
            when {
                from == null -> true
                numbers != null && numbers.any { sameNumber(it, m.from) } -> true
                else -> Fuzzy.score(from, m.fromName) >= 70
            }
        } ?: return@withContext ok(
            "No photo ${from?.let { "from $it " }.orEmpty()}in the recent texts. Say so in a few words.",
            "No photo",
        )
        val bytes = BridgeClient.media(context, photo.id)
            ?: return@withContext fail("The photo couldn't be downloaded right now. Say so in a few words.", "Couldn't get photo")
        val jpeg = runCatching { scaledJpeg(bytes) }.getOrNull()
            ?: return@withContext fail("That photo couldn't be opened.", "Couldn't open photo")
        val t = Instant.ofEpochMilli(photo.time).atZone(ZoneId.systemDefault())
        val who = photo.fromName.ifBlank { prettyNumber(photo.from) }
        ConvLog.event("text_photo_seen", "from", who, "bytes", jpeg.size)
        ToolResult(
            "Photo $who texted ${TimeFmt.day(t.toLocalDate(), LocalDate.now())} at ${TimeFmt.clock(context, t)}" +
                (if (photo.text.isNotBlank()) ", with the caption \"${photo.text}\"" else "") + ". Answer from what's visible.",
            chip = "Looked at the photo",
            imageJpeg = jpeg,
        )
    }

    /** The photo as a JPEG no bigger than MAX_EDGE on its long side, like look_at_photo. */
    private fun scaledJpeg(bytes: ByteArray): ByteArray {
        val src = ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))
        val bmp = ImageDecoder.decodeBitmap(src) { decoder, info, _ ->
            val scale = minOf(1f, MAX_EDGE.toFloat() / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
            out.toByteArray()
        }
    }
}

/** Hands photos to another app's share screen ("post my last photo to Instagram"). */
internal class SharePhotoTool(app: Context) : BaseTool(app) {
    override val spec = ToolSpec(
        name = "share_photo",
        description = "Opens another app's share screen with photos attached, for posting or sending somewhere " +
            "other than a text (\"post my last photo to Instagram\", \"send that screenshot on WhatsApp\", " +
            "\"share these to Drive\"). The user finishes in that app; nothing is posted by you. Pick photos like " +
            "send_photo. For a text to a contact use send_photo instead. Needs the phone unlocked.",
        inputSchema = Schema.obj(
            "app" to Schema.string("The app, as the user said it."),
            "which" to Schema.string("Numbers from the last find_photos (\"2\", \"1,3\", \"all\"), or latest, latest_photo, latest_screenshot. Default latest."),
            required = listOf("app"),
        ),
    )
    override val lockAccess = LockAccess.PERSONAL

    override fun permissionsFor(input: JSONObject) = listOf(mediaPermission())

    override fun chipFor(input: JSONObject) = "Sharing to ${input.str("app") ?: "app"}…"

    override suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult {
        val name = input.requireStr("app")
        val photos = withContext(Dispatchers.IO) { pickPhotos(ctx.context, input.str("which")) }
        if (photos.isEmpty()) return fail("No such photo. Use find_photos first, or ask which one.", "No photo")
        val multiple = photos.size > 1
        val probe = Intent(if (multiple) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setType("image/*")
        val pm = ctx.context.packageManager
        data class Hit(val label: String, val pkg: String, val activity: String, val score: Int)
        val hits = pm.queryIntentActivities(probe, android.content.pm.PackageManager.ResolveInfoFlags.of(0L)).mapNotNull { ri ->
            val info = ri.activityInfo ?: return@mapNotNull null
            val appLabel = info.applicationInfo.loadLabel(pm).toString()
            val target = ri.loadLabel(pm).toString()
            val score = maxOf(Fuzzy.appScore(name, appLabel), Fuzzy.appScore(name, target) - 5)
            if (score < Fuzzy.MIN_SCORE) null else Hit(appLabel, info.packageName, info.name, score)
        }.sortedByDescending { it.score }
        val top = hits.firstOrNull()
            ?: return fail("No app called \"$name\" can take photos. Ask which app.", "No app $name")
        if (!ensureUnlocked(ctx)) return fail(UNLOCK_DECLINED, "Unlock to share")
        val uris = ArrayList(photos.map { it.uri })
        val intent = Intent(probe).setClassName(top.pkg, top.activity).apply {
            if (multiple) putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris) else putExtra(Intent.EXTRA_STREAM, uris[0])
            clipData = android.content.ClipData.newRawUri("photo", uris[0]).also { c -> uris.drop(1).forEach { c.addItem(android.content.ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!ctx.context.launch(intent)) return fail("${top.label} couldn't be opened.", "Couldn't open ${top.label}")
        ConvLog.event("photo_shared", "app", top.label, "count", photos.size)
        val what = if (multiple) "${photos.size} photos" else if (photos[0].screenshot) "the screenshot" else "the photo"
        return ok("Opened ${top.label} with $what attached; the user finishes there.", "Shared to ${top.label}")
            .copy(spoken = "Opened ${top.label}.")
    }
}
