package lol.fucking.phone.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.session.PlaybackState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import lol.fucking.phone.core.Approvals
import lol.fucking.phone.core.MediaHold
import lol.fucking.phone.core.PendingActions
import lol.fucking.phone.core.PendingPhotos
import lol.fucking.phone.core.PendingTexts
import lol.fucking.phone.tools.openMessagesWithPhoto
import lol.fucking.phone.tools.sendPhotoMms
import lol.fucking.phone.tools.SendTextTool
import lol.fucking.phone.core.RichCard
import lol.fucking.phone.tools.ClockTimers
import lol.fucking.phone.ui.theme.ClaudeColors
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

/** Rich result cards under Claude's reply: what's hard to say aloud, with buttons that work. */

private val CardBg = Color(0xFF2A2926)
private val Inner = RoundedCornerShape(22.dp)
private val Rain = Color(0xFF8FB6E8)

@Composable
fun RichCards(
    cards: List<RichCard>,
    modifier: Modifier = Modifier,
    onOpenNotification: (String) -> Unit = {},
    onOpenPhoto: (String) -> Unit = {},
) {
    if (cards.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // One card per kind (the newest): a second weather lookup replaces the first.
        cards.reversed().distinctBy { it::class }.reversed().forEach { card ->
            when (card) {
                is RichCard.Timer -> TimerCard(card)
                is RichCard.Music -> MusicCard(card)
                is RichCard.Weather -> WeatherCard(card)
                is RichCard.Events -> EventsCard(card)
                is RichCard.Alarm -> AlarmCard(card)
                is RichCard.Message -> MessageCard(card)
                is RichCard.MessageDraft -> MessageDraftCard(card)
                is RichCard.PhotoDraft -> PhotoDraftCard(card)
                is RichCard.Confirm -> ConfirmCard(card)
                is RichCard.Notifications -> NotificationsCard(card, onOpenNotification)
                is RichCard.Photos -> PhotosCard(card, onOpenPhoto)
            }
        }
    }
}

@Composable
private fun Panel(label: String, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(Inner)
            .background(CardBg)
            .semantics { contentDescription = label }
            .padding(16.dp)
    ) { content() }
}

@Composable
private fun PillButton(text: String, modifier: Modifier = Modifier, danger: Boolean = false, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = modifier
            .height(44.dp)
            .then(if (danger) Modifier.border(1.dp, Color(0xFF5C3A30), CircleShape) else Modifier),
        shape = CircleShape,
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (danger) Color.Transparent else ClaudeColors.CardHighest,
            contentColor = if (danger) ClaudeColors.Error else ClaudeColors.Text,
        ),
    ) { Text(text, style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium)) }
}

// ---------------------------------------------------------------------------------------------
// Timer: live countdown with working buttons (Clock's own notification buttons, no screen driving)

@Composable
private fun TimerCard(card: RichCard.Timer) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var running by remember(card) { mutableStateOf(card.running) }
    var endsAt by remember(card) { mutableLongStateOf(card.endsAtMs) }
    var pausedLeft by remember(card) { mutableLongStateOf(card.remainingMs) }
    var gone by remember(card) { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis(), running) {
        while (running) {
            value = System.currentTimeMillis()
            delay(250)
        }
    }
    val left = if (running) (endsAt - now).coerceAtLeast(0) else pausedLeft
    val total = card.totalMs.coerceAtLeast(1)
    val fraction = (left.toFloat() / total).coerceIn(0f, 1f)

    Panel(label = "Timer") {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(64.dp)) {
                    val stroke = 6.dp.toPx()
                    val inset = stroke / 2
                    val arcSize = Size(size.width - stroke, size.height - stroke)
                    drawArc(ClaudeColors.CardHighest, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                    drawArc(ClaudeColors.Coral, -90f, 360f * fraction, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
                }
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(
                        (card.label ?: "Timer").uppercase(),
                        style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp),
                        color = ClaudeColors.TextMuted,
                    )
                    Text(
                        if (gone) "Cancelled" else clockText(left),
                        style = TextStyle(fontSize = 40.sp, lineHeight = 44.sp, fontWeight = FontWeight.Medium),
                        color = ClaudeColors.Text,
                    )
                    Text(
                        when {
                            gone -> " "
                            running -> "Done at " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(endsAt))
                            else -> "Paused"
                        },
                        style = TextStyle(fontSize = 13.sp),
                        color = ClaudeColors.TextFaint,
                    )
                }
            }
            if (!gone) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(if (running) "Pause" else "Resume", Modifier.weight(1f)) {
                        scope.launch(Dispatchers.IO) {
                            val ok = if (running) ClockTimers.pause() else ClockTimers.resume()
                            if (ok) withContext(Dispatchers.Main) {
                                if (running) { pausedLeft = (endsAt - System.currentTimeMillis()).coerceAtLeast(0); running = false }
                                else { endsAt = System.currentTimeMillis() + pausedLeft; running = true }
                            }
                        }
                    }
                    PillButton("+1 min", Modifier.weight(1f)) {
                        scope.launch(Dispatchers.IO) {
                            if (ClockTimers.addMinute()) withContext(Dispatchers.Main) {
                                if (running) endsAt += 60_000 else pausedLeft += 60_000
                            }
                        }
                    }
                    PillButton("Cancel", Modifier.weight(1f), danger = true) {
                        scope.launch(Dispatchers.IO) {
                            if (ClockTimers.cancelAll()) withContext(Dispatchers.Main) { gone = true; running = false }
                        }
                    }
                }
            }
        }
    }
}

private fun clockText(ms: Long): String {
    val s = (ms + 999) / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

// ---------------------------------------------------------------------------------------------
// Music: art, title, artist, pause and skip on the player's media session

@Composable
private fun MusicCard(card: RichCard.Music) {
    val context = LocalContext.current
    val art by produceState<Bitmap?>(null, card.artUrl) { value = card.artUrl?.let { loadImage(it) } }
    var playing by remember(card) { mutableStateOf(true) }
    Panel(label = "Now playing ${card.title}") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Brush.linearGradient(listOf(Color(0xFF6B4E3D), Color(0xFF2E2A3F))))
            ) {
                art?.let { Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(72.dp)) }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(card.title, style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(card.artist, card.album).joinToString(" · "),
                    style = TextStyle(fontSize = 14.sp), color = ClaudeColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text("${card.source} · this phone", style = TextStyle(fontSize = 12.sp), color = ClaudeColors.Success)
            }
            Spacer(Modifier.width(8.dp))
            RoundIcon(if (playing) "Pause" else "Play", filled = true) {
                transport(context) { if (playing) pause() else play() }
                playing = !playing
            }
            Spacer(Modifier.width(6.dp))
            RoundIcon("Next track", filled = false) { transport(context) { skipToNext() } }
        }
    }
}

@Composable
private fun RoundIcon(label: String, filled: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier
            .size(44.dp)
            .semantics { contentDescription = label },
        shape = CircleShape,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = if (filled) ClaudeColors.Text else ClaudeColors.CardHighest),
    ) {
        val tint = if (filled) ClaudeColors.Card else ClaudeColors.Text
        Canvas(Modifier.size(18.dp)) {
            val w = size.width
            val h = size.height
            when (label) {
                "Pause" -> {
                    drawRoundRect(tint, Offset(w * 0.22f, h * 0.18f), Size(w * 0.18f, h * 0.64f), androidx.compose.ui.geometry.CornerRadius(2f))
                    drawRoundRect(tint, Offset(w * 0.6f, h * 0.18f), Size(w * 0.18f, h * 0.64f), androidx.compose.ui.geometry.CornerRadius(2f))
                }
                "Play" -> drawPath(androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.28f, h * 0.16f); lineTo(w * 0.84f, h * 0.5f); lineTo(w * 0.28f, h * 0.84f); close()
                }, tint)
                else -> {
                    drawPath(androidx.compose.ui.graphics.Path().apply {
                        moveTo(w * 0.2f, h * 0.18f); lineTo(w * 0.66f, h * 0.5f); lineTo(w * 0.2f, h * 0.82f); close()
                    }, tint)
                    drawRect(tint, Offset(w * 0.7f, h * 0.18f), Size(w * 0.12f, h * 0.64f))
                }
            }
        }
    }
}

private fun transport(context: Context, action: android.media.session.MediaController.TransportControls.() -> Unit) {
    val c = MediaHold.sessions(context).firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        ?: MediaHold.sessions(context).firstOrNull()
    c?.let { runCatching { it.transportControls.action() } }
}

private suspend fun loadImage(url: String): Bitmap? = withContext(Dispatchers.IO) {
    if (!url.startsWith("https://")) return@withContext null
    runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 4_000; readTimeout = 6_000 }
        try { conn.inputStream.use { BitmapFactory.decodeStream(it) } } finally { conn.disconnect() }
    }.getOrNull()
}

// ---------------------------------------------------------------------------------------------
// Weather, calendar, alarm, message

@Composable
private fun WeatherCard(card: RichCard.Weather) {
    Panel(label = "Weather in ${card.place}") {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${card.place} · ${card.day}", style = TextStyle(fontSize = 13.sp), color = ClaudeColors.TextMuted)
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            card.now?.let { "$it°" } ?: card.high?.let { "$it°" } ?: "",
                            style = TextStyle(fontSize = 34.sp, lineHeight = 38.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text,
                        )
                        Spacer(Modifier.width(8.dp))
                        val hiLo = listOfNotNull(card.high?.let { "H $it°" }, card.low?.let { "L $it°" }).joinToString("  ")
                        Text(if (card.now != null) hiLo else card.low?.let { "/ $it°" } ?: "", style = TextStyle(fontSize = 15.sp), color = ClaudeColors.TextFaint, modifier = Modifier.padding(bottom = 5.dp))
                    }
                    Text(card.condition, style = TextStyle(fontSize = 14.sp), color = ClaudeColors.TextMuted)
                }
                card.rainChance?.let { Text("$it% rain", style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Medium), color = Rain) }
            }
            if (card.hours.isNotEmpty()) {
                HorizontalDivider(color = ClaudeColors.CardHighest)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    card.hours.forEach { h ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(h.label, style = TextStyle(fontSize = 12.sp), color = ClaudeColors.TextFaint)
                            Text("${h.temp}°", style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
                            Text(h.rainChance?.let { "$it%" } ?: " ", style = TextStyle(fontSize = 11.sp), color = Rain)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EventsCard(card: RichCard.Events) {
    Panel(label = "${card.day}'s events") {
        Column {
            card.items.forEachIndexed { i, e ->
                if (i > 0) HorizontalDivider(color = ClaudeColors.CardHighest, modifier = Modifier.padding(vertical = 10.dp))
                Row {
                    Text(e.time, style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Peach, modifier = Modifier.width(96.dp))
                    Column(Modifier.weight(1f)) {
                        Text(e.title, style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        e.detail?.let { Text(it, style = TextStyle(fontSize = 13.sp), color = ClaudeColors.TextFaint, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AlarmCard(card: RichCard.Alarm) {
    val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(card.atMs))
    val mins = ((card.atMs - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)
    val inText = if (mins >= 60) "${mins / 60} hr ${mins % 60} min" else "$mins min"
    Panel(label = "Alarm at $time") {
        Column {
            Text(time, style = TextStyle(fontSize = 38.sp, lineHeight = 42.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
            Text(
                listOfNotNull(card.label, "rings in $inText").joinToString(" · "),
                style = TextStyle(fontSize = 13.sp), color = ClaudeColors.TextFaint,
            )
        }
    }
}

@Composable
private fun PhotosCard(card: RichCard.Photos, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val uris = card.uris.take(6)
    val single = uris.size == 1
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        uris.chunked(if (single) 1 else 3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { u ->
                    val thumb by produceState<Bitmap?>(null, u) {
                        value = withContext(Dispatchers.IO) {
                            runCatching {
                                context.contentResolver.loadThumbnail(android.net.Uri.parse(u), android.util.Size(if (single) 900 else 360, if (single) 900 else 360), null)
                            }.getOrNull()
                        }
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .aspectRatio(if (single) 4f / 3f else 1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(CardBg)
                            .clickable(onClickLabel = "Open photo") { onOpen(u) }
                    ) {
                        thumb?.let { Image(it.asImageBitmap(), contentDescription = "Photo", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                    }
                }
                // Keep a short last row's tiles the same size.
                repeat(if (single) 0 else 3 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun NotificationsCard(card: RichCard.Notifications, onOpen: (String) -> Unit) {
    Panel(label = "Missed notifications") {
        Column {
            card.items.forEachIndexed { i, n ->
                if (i > 0) HorizontalDivider(color = ClaudeColors.CardHighest, modifier = Modifier.padding(vertical = 6.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClickLabel = "Open") { onOpen(n.key) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(ClaudeColors.CardHighest),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text((n.who ?: n.app).take(1).uppercase(), style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.SemiBold), color = ClaudeColors.Peach)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(n.who ?: n.app, style = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            Text("  ${n.app} · ${n.ago}", style = TextStyle(fontSize = 12.sp), color = ClaudeColors.TextFaint, maxLines = 1)
                        }
                        if (n.text.isNotBlank()) Text(n.text, style = TextStyle(fontSize = 14.sp, lineHeight = 19.sp), color = ClaudeColors.TextMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (n.needsYou) Text("Waiting on you", style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Peach, modifier = Modifier.padding(top = 3.dp))
                    }
                }
            }
            if (card.otherCount > 0) {
                Text(
                    "+ ${card.otherCount} from apps",
                    style = TextStyle(fontSize = 13.sp), color = ClaudeColors.TextFaint,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
    }
}

@Composable
private fun MessageDraftCard(card: RichCard.MessageDraft) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember(card) { mutableStateOf<String?>(null) }
    // A spoken "no" cancels the draft; show it on the card.
    val voiceCancels by lol.fucking.phone.core.DraftEvents.voiceCancels.collectAsState()
    val cancelsAtStart = remember(card) { voiceCancels }
    LaunchedEffect(voiceCancels) { if (voiceCancels != cancelsAtStart && status == null) status = "Cancelled" }
    Panel(label = "Text to ${card.to}, waiting for your yes") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Text ${card.to}?", style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
            Box(
                Modifier
                    .align(Alignment.End)
                    .clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                    .background(ClaudeColors.Coral)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(card.body, style = TextStyle(fontSize = 15.sp, lineHeight = 20.sp), color = Color(0xFFFFF8F4))
            }
            val shown = status
            if (shown != null) {
                Text(shown, style = TextStyle(fontSize = 14.sp), color = ClaudeColors.TextMuted)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Send", Modifier.weight(1f)) {
                        val draft = PendingTexts.takeTapped(card.to, card.body)
                        if (draft == null) {
                            status = "This text expired. Ask Claude again."
                        } else {
                            status = "Sending…"
                            lol.fucking.phone.core.DraftEvents.tapped()
                            scope.launch {
                                val app = context.applicationContext
                                val r = withContext(Dispatchers.IO) {
                                    SendTextTool(app).deliver(app, draft.number, draft.short, draft.spoken, draft.body)
                                }
                                status = when {
                                    r.isError -> "Didn't send: ${r.text}"
                                    r.text.contains("bridge is disconnected") -> "Sent to ${card.to} as SMS. The Messages bridge is down: re-pair it."
                                    r.text.contains("regular SMS") -> "Sent to ${card.to} as SMS"
                                    else -> "Sent to ${card.to}"
                                }
                            }
                        }
                    }
                    PillButton("Cancel", Modifier.weight(1f), danger = true) {
                        Approvals.clear()
                        status = "Cancelled"
                        lol.fucking.phone.core.DraftEvents.tapped()
                    }
                }
            }
        }
    }
}

/** A reply, a call to a bare number or a long link waiting for a yes: exactly what will happen, in full. */
@Composable
private fun ConfirmCard(card: RichCard.Confirm) {
    val scope = rememberCoroutineScope()
    var status by remember(card) { mutableStateOf<String?>(null) }
    // A spoken "no" cancels it; show it on the card.
    val voiceCancels by lol.fucking.phone.core.DraftEvents.voiceCancels.collectAsState()
    val cancelsAtStart = remember(card) { voiceCancels }
    LaunchedEffect(voiceCancels) { if (voiceCancels != cancelsAtStart && status == null) status = "Cancelled" }
    Panel(label = "${card.title} Waiting for your yes") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(card.title, style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
            // Never shortened: the end of a long link is the part that matters.
            Text(card.body, style = TextStyle(fontSize = 15.sp, lineHeight = 20.sp), color = ClaudeColors.Text)
            val shown = status
            if (shown != null) {
                Text(shown, style = TextStyle(fontSize = 14.sp), color = ClaudeColors.TextMuted)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton(card.button, Modifier.weight(1f)) {
                        val held = PendingActions.takeTapped(card.key)
                        if (held == null) {
                            status = "This expired. Ask Claude again."
                        } else {
                            status = "One moment…"
                            lol.fucking.phone.core.DraftEvents.tapped()
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { runCatching { held.run() }.getOrNull() }
                                status = r?.chip ?: "That didn't work."
                            }
                        }
                    }
                    PillButton("Cancel", Modifier.weight(1f), danger = true) {
                        Approvals.clear()
                        status = "Cancelled"
                        lol.fucking.phone.core.DraftEvents.tapped()
                    }
                }
            }
        }
    }
}

@Composable
private fun PhotoDraftCard(card: RichCard.PhotoDraft) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // One draft can hold several photos (their URIs joined by newlines).
    val uris = remember(card.uri) { card.uri.split('\n') }
    val thumbs by produceState<List<Bitmap>>(emptyList(), card.uri) {
        value = withContext(Dispatchers.IO) {
            uris.take(4).mapNotNull { u ->
                runCatching {
                    context.contentResolver.loadThumbnail(android.net.Uri.parse(u), android.util.Size(360, 360), null)
                }.getOrNull()
            }
        }
    }
    var status by remember(card) { mutableStateOf<String?>(null) }
    val voiceCancels by lol.fucking.phone.core.DraftEvents.voiceCancels.collectAsState()
    val cancelsAtStart = remember(card) { voiceCancels }
    LaunchedEffect(voiceCancels) { if (voiceCancels != cancelsAtStart && status == null) status = "Cancelled" }
    Panel(label = "Photo to ${card.to}, waiting for your yes") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (uris.size > 1) "Send ${uris.size} photos to ${card.to}?" else "Send the photo to ${card.to}?", style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
            if (thumbs.size == 1) {
                Image(
                    thumbs[0].asImageBitmap(), contentDescription = "Photo to send",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(16.dp)),
                )
            } else if (thumbs.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    thumbs.forEach {
                        Image(
                            it.asImageBitmap(), contentDescription = "Photo to send",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.weight(1f).height(96.dp).clip(RoundedCornerShape(12.dp)),
                        )
                    }
                }
                if (uris.size > 4) Text("and ${uris.size - 4} more", style = TextStyle(fontSize = 13.sp), color = ClaudeColors.TextMuted)
            }
            val shown = status
            if (shown != null) {
                Text(shown, style = TextStyle(fontSize = 14.sp), color = ClaudeColors.TextMuted)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("Send", Modifier.weight(1f)) {
                        val draft = PendingPhotos.takeTapped(card.to, card.uri)
                        if (draft == null) {
                            status = "This photo expired. Ask Claude again."
                        } else {
                            status = "Sending…"
                            lol.fucking.phone.core.DraftEvents.tapped()
                            scope.launch {
                                val app = context.applicationContext
                                val all = draft.uri.split('\n').map(android.net.Uri::parse)
                                val uri = all[0]
                                val unsent = withContext(Dispatchers.IO) { lol.fucking.phone.tools.sendPhotos(app, draft.number, all) }
                                val sent = unsent.isEmpty()
                                status = when {
                                    !sent && unsent.size < all.size -> "Sent ${all.size - unsent.size} of ${all.size}; the rest didn't go."
                                    !sent && all.size > 1 -> "Couldn't send."
                                    sent && lol.fucking.phone.tools.BridgeClient.configured(app) && lol.fucking.phone.tools.BridgeClient.downRecently() ->
                                        "Sent to ${card.to} as MMS. The Messages bridge is down: re-pair it."
                                    sent -> "Sent to ${card.to}"
                                    openMessagesWithPhoto(context, draft.number, uri) -> "Couldn't send directly. Opened Messages; tap send there."
                                    else -> "Couldn't send."
                                }
                            }
                        }
                    }
                    PillButton("Cancel", Modifier.weight(1f), danger = true) {
                        Approvals.clear()
                        status = "Cancelled"
                        lol.fucking.phone.core.DraftEvents.tapped()
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageCard(card: RichCard.Message) {
    Panel(label = "Text sent to ${card.to}") {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF3D6B4E)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(card.to.take(1).uppercase(), style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.SemiBold), color = ClaudeColors.Text)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(card.to, style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium), color = ClaudeColors.Text)
                    Text("Sent" + (card.via?.let { " from $it" } ?: ""), style = TextStyle(fontSize = 13.sp), color = ClaudeColors.Success)
                }
            }
            Box(
                Modifier
                    .align(Alignment.End)
                    .clip(RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp))
                    .background(ClaudeColors.Coral)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(card.body, style = TextStyle(fontSize = 15.sp, lineHeight = 20.sp), color = Color(0xFFFFF8F4))
            }
        }
    }
}
