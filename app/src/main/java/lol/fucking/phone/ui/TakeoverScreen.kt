package lol.fucking.phone.ui

import android.view.HapticFeedbackConstants
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.runtime.State as AnimState
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import lol.fucking.phone.R
import lol.fucking.phone.core.Chip
import lol.fucking.phone.core.SessionPhase
import lol.fucking.phone.core.SessionState
import lol.fucking.phone.ui.theme.ClaudeColors
import lol.fucking.phone.ui.theme.ClaudeText

/** A message shown in place of the conversation (for example: microphone permission missing). */
@Immutable
data class TakeoverNotice(
    val title: String,
    val body: String,
    val actionLabel: String? = null,
)

private val CardShape = RoundedCornerShape(32.dp)
private val SheetColor = Color(0xFF1F1E1C)
private val Pill = RoundedCornerShape(percent = 50)
private const val TWO_PI = (2 * PI).toFloat()
private const val LISTENING_PLACEHOLDER = "Listening…"

private val ScrimBrush = Brush.verticalGradient(
    0f to Color.Transparent,
    0.40f to Color.Black.copy(alpha = 0.18f),
    0.75f to Color.Black.copy(alpha = 0.50f),
    1f to Color.Black.copy(alpha = 0.72f),
)

/**
 * The Gemini-style overlay: a scrim over whatever is on screen and a rounded card anchored to the
 * bottom that glows while listening, shows the live transcript, then streams Claude's reply.
 *
 * Dismiss gestures (tap the scrim, swipe the card down, back / predictive back) all call [onDismiss];
 * the caller flips [exiting] to play the exit animation.
 */
@Composable
fun TakeoverScreen(
    state: SessionState,
    exiting: Boolean,
    onMic: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    smartModelLabel: String = "Smarter model",
    notice: TakeoverNotice? = null,
    onNoticeAction: () -> Unit = {},
    onOpenNotification: (String) -> Unit = {},
    onOpenPhoto: (String) -> Unit = {},
) {
    // Start hidden so the very first frame animates in.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(exiting) { shown = !exiting }
    val currentDismiss by rememberUpdatedState(onDismiss)

    val scrimAlpha by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(if (shown) 320 else 220),
        label = "scrim",
    )

    var backProgress by remember { mutableFloatStateOf(0f) }
    val back = animateFloatAsState(backProgress, spring(stiffness = Spring.StiffnessHigh), label = "back")
    PredictiveBackHandler(enabled = !exiting) { events ->
        try {
            events.collect { backProgress = it.progress }
            currentDismiss()
        } catch (e: CancellationException) {
            backProgress = 0f
            throw e
        }
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val maxConversation = maxHeight * 0.45f

        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = scrimAlpha }
                .background(ScrimBrush)
                .pointerInput(Unit) { detectTapGestures(onTap = { currentDismiss() }) }
        )

        AnimatedVisibility(
            visible = shown,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(spring<IntOffset>(dampingRatio = 0.86f, stiffness = 420f)) { it } +
                fadeIn(tween(160)),
            exit = slideOutVertically(tween<IntOffset>(230, easing = FastOutLinearInEasing)) { it } +
                fadeOut(tween(200, delayMillis = 30)),
            label = "card",
        ) {
            TakeoverCard(
                state = state,
                notice = notice,
                onNoticeAction = onNoticeAction,
                smartModelLabel = smartModelLabel,
                maxConversation = maxConversation,
                back = back,
                onMic = onMic,
                onDismiss = onDismiss,
                onOpenNotification = onOpenNotification,
                onOpenPhoto = onOpenPhoto,
            )
        }
    }
}

/** Remembers the last non-empty values so exit animations don't show a blank line shrinking away. */
private class LastShown {
    var reply = ""
    var error = ""
    var chips: List<Chip> = emptyList()
    var cards: List<lol.fucking.phone.core.RichCard> = emptyList()
}

@Composable
private fun TakeoverCard(
    state: SessionState,
    notice: TakeoverNotice?,
    onNoticeAction: () -> Unit,
    smartModelLabel: String,
    maxConversation: Dp,
    back: AnimState<Float>,
    onMic: () -> Unit,
    onDismiss: () -> Unit,
    onOpenNotification: (String) -> Unit,
    onOpenPhoto: (String) -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val drag = remember(density) {
        CardDrag(
            scope = scope,
            dismissPx = with(density) { 110.dp.toPx() },
            maxUpPx = with(density) { 18.dp.toPx() },
        )
    }
    SideEffect { drag.onDismiss = onDismiss }

    val listening = state.phase == SessionPhase.Starting || state.phase == SessionPhase.Listening
    val glow = animateFloatAsState(glowStrengthFor(state, notice != null), tween(520), label = "glow")
    val level = animateFloatAsState(
        targetValue = if (listening) state.level.coerceIn(0f, 1f) else 0f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 260f),
        label = "level",
    )
    val time = rememberInfiniteTransition(label = "aurora").animateFloat(
        initialValue = 0f,
        targetValue = TWO_PI,
        animationSpec = infiniteRepeatable(tween(7_200, easing = LinearEasing)),
        label = "t",
    )
    val backOffsetPx = with(density) { 56.dp.toPx() }
    val cornerPx = with(density) { 32.dp.toPx() }
    val hairlinePx = with(density) { 1.25.dp.toPx() }
    val last = remember { LastShown() }
    if (state.chips.isNotEmpty()) last.chips = state.chips

    Box(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .widthIn(max = 640.dp)
            .offset { IntOffset(0, (drag.offset + back.value * backOffsetPx).roundToInt()) }
            .graphicsLayer {
                val s = 1f - 0.05f * back.value
                scaleX = s
                scaleY = s
                transformOrigin = TransformOrigin(0.5f, 1f)
            }
            .auroraGlow(glow, level, time, cornerPx, hairlinePx)
            .nestedScroll(drag.connection)
            .draggable(
                state = rememberDraggableState { drag.dragBy(it) },
                orientation = Orientation.Vertical,
                onDragStopped = { velocity -> drag.settle(velocity) },
            )
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = CardShape,
            color = SheetColor,
            contentColor = ClaudeColors.Text,
            shadowElevation = 12.dp,
        ) {
            Column(
                Modifier
                    .padding(start = 22.dp, end = 18.dp, top = 8.dp, bottom = 16.dp)
                    .animateContentSize(spring(stiffness = Spring.StiffnessMediumLow))
            ) {
                TopRow(escalated = state.escalated && notice == null, label = smartModelLabel)

                if (notice != null) {
                    NoticeContent(notice, onNoticeAction)
                } else {
                    Conversation(state, maxConversation)
                    // Tool activity lives in the status line while it runs; no chips once it's done.
                    // Rich results (timer, music, weather...): what's hard to say, with working buttons.
                    if (state.cards.isNotEmpty()) last.cards = state.cards
                    AnimatedVisibility(
                        visible = state.cards.isNotEmpty(),
                        enter = fadeIn(tween(260)) + expandVertically(spring<IntSize>(stiffness = Spring.StiffnessMediumLow)),
                        exit = fadeOut(tween(150)) + shrinkVertically(),
                    ) {
                        RichCards(state.cards.ifEmpty { last.cards }, Modifier.padding(top = 12.dp, end = 4.dp), onOpenNotification, onOpenPhoto)
                    }
                }

                BottomRow(
                    state = state,
                    hasNotice = notice != null,
                    level = level,
                    glow = glow,
                    onMic = onMic,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Gestures

/** Swipe-down-to-dismiss for the card, including drags that start inside the scrolling transcript. */
@Stable
private class CardDrag(
    private val scope: CoroutineScope,
    private val dismissPx: Float,
    private val maxUpPx: Float,
) {
    var offset by mutableFloatStateOf(0f)
        private set
    var onDismiss: () -> Unit = {}
    private var settleJob: Job? = null
    private var dismissed = false

    fun dragBy(delta: Float) {
        if (dismissed) return
        settleJob?.cancel()
        // Rubber-band when pulled upward: the card is anchored, it only gives a little.
        val step = if (offset + delta < 0f) delta * 0.3f else delta
        offset = (offset + step).coerceAtLeast(-maxUpPx)
    }

    fun settle(velocity: Float) {
        if (dismissed) return
        if (offset > dismissPx || (velocity > FLING_DISMISS_VELOCITY && offset > 0f)) {
            dismissed = true
            onDismiss()
            return
        }
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(
                initialValue = offset,
                targetValue = 0f,
                initialVelocity = velocity,
                animationSpec = spring(dampingRatio = 0.75f, stiffness = 520f),
            ) { value, _ -> offset = value }
        }
    }

    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            // Card pulled down and the finger goes back up: move the card first, then scroll.
            if (available.y < 0f && offset > 0f) {
                val used = max(available.y, -offset)
                offset += used
                return Offset(0f, used)
            }
            return Offset.Zero
        }

        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            // Transcript is at the top and the finger keeps pulling down: drag the card.
            if (available.y > 0f && source == NestedScrollSource.UserInput) {
                dragBy(available.y)
                return Offset(0f, available.y)
            }
            return Offset.Zero
        }

        override suspend fun onPreFling(available: Velocity): Velocity {
            if (offset != 0f) {
                settle(available.y)
                return available
            }
            return Velocity.Zero
        }
    }

    private companion object {
        const val FLING_DISMISS_VELOCITY = 1_600f
    }
}

// ---------------------------------------------------------------------------------------------
// Glow

private fun glowStrengthFor(state: SessionState, hasNotice: Boolean): Float {
    if (hasNotice || state.error != null) return 0f
    return when (state.phase) {
        SessionPhase.Starting -> 0.75f
        SessionPhase.Listening -> 1f
        SessionPhase.Thinking, SessionPhase.Acting -> 0.6f
        SessionPhase.Speaking -> 0.32f
        SessionPhase.AwaitingUnlock -> 0.3f
        SessionPhase.Error, SessionPhase.Closing -> 0f
    }
}

/**
 * Soft coral / peach / violet light that drifts along the card's top edge and swells with the mic
 * level, plus a slowly travelling gradient hairline around the card. All state is read in the
 * draw phase, so animating it never recomposes the card.
 */
private fun Modifier.auroraGlow(
    strength: AnimState<Float>,
    level: AnimState<Float>,
    time: AnimState<Float>,
    cornerPx: Float,
    hairlinePx: Float,
): Modifier = drawWithContent {
    val s = strength.value
    if (s > 0.01f) drawAurora(s, level.value, time.value)
    drawContent()
    if (s > 0.01f) drawHairline(s, time.value, cornerPx, hairlinePx)
}

private fun DrawScope.drawAurora(strength: Float, level: Float, t: Float) {
    val w = size.width
    val colors = ClaudeColors.Aurora
    for (i in colors.indices) {
        // Integer frequencies keep the motion seamless when t wraps from 2π back to 0.
        val k = i % 3 + 1
        val phase = i * 1.7f
        val cx = w * (0.5f + 0.40f * sin(k * t + phase))
        val wobble = 0.5f + 0.5f * sin((k + 1) * t + phase * 2f)
        val radius = w * (0.24f + 0.08f * wobble) * (0.8f + 0.6f * level)
        val alpha = (strength * (0.42f + 0.40f * level)).coerceIn(0f, 0.9f)
        val center = Offset(cx, 0f)
        val color = colors[i]
        withTransform({ scale(scaleX = 1f, scaleY = 0.38f + 0.30f * level, pivot = center) }) {
            drawCircle(
                brush = Brush.radialGradient(
                    0f to color.copy(alpha = alpha),
                    0.55f to color.copy(alpha = alpha * 0.35f),
                    1f to Color.Transparent,
                    center = center,
                    radius = radius,
                ),
                radius = radius,
                center = center,
            )
        }
    }
}

private fun DrawScope.drawHairline(strength: Float, t: Float, cornerPx: Float, stroke: Float) {
    val w = size.width
    if (w <= 0f) return
    val shift = (t / TWO_PI) * w
    val brush = Brush.linearGradient(
        colors = ClaudeColors.Aurora,
        start = Offset(shift, 0f),
        end = Offset(shift + w, 0f),
        tileMode = TileMode.Repeated,
    )
    val inset = stroke / 2f
    drawRoundRect(
        brush = brush,
        topLeft = Offset(inset, inset),
        size = Size(w - stroke, size.height - stroke),
        cornerRadius = CornerRadius(cornerPx - inset),
        alpha = (strength * 0.85f).coerceIn(0f, 1f),
        style = Stroke(width = stroke),
    )
}

// ---------------------------------------------------------------------------------------------
// Card content

@Composable
private fun TopRow(escalated: Boolean, label: String) {
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 24.dp)
    ) {
        // Drag handle: says "swipe me down" without words.
        Box(
            Modifier
                .align(Alignment.Center)
                .size(width = 36.dp, height = 4.dp)
                .clip(Pill)
                .background(ClaudeColors.Outline)
        )
        AnimatedVisibility(
            visible = escalated,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = fadeIn(tween(300)) + scaleIn(spring(dampingRatio = 0.6f, stiffness = 500f), initialScale = 0.85f),
            exit = fadeOut(tween(200)),
            label = "escalated",
        ) {
            EscalationBadge(label)
        }
    }
}

@Composable
private fun EscalationBadge(label: String) {
    Row(
        Modifier
            .clip(Pill)
            .background(ClaudeColors.Violet.copy(alpha = 0.14f))
            .border(1.dp, ClaudeColors.Violet.copy(alpha = 0.35f), Pill)
            .padding(horizontal = 9.dp, vertical = 3.dp)
            .semantics { contentDescription = "Answered by $label" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ui_spark),
            contentDescription = null,
            tint = ClaudeColors.Violet,
            modifier = Modifier.size(12.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(label, style = ClaudeText.Badge, color = ClaudeColors.Violet, maxLines = 1)
    }
}

@Composable
private fun Conversation(state: SessionState, maxHeight: Dp) {
    val scroll = rememberScrollState()
    AutoFollow(scroll, turnKey = state.userText)
    val last = remember { LastShown() }
    if (state.reply.isNotBlank()) last.reply = state.reply
    state.error?.let { if (it.isNotBlank()) last.error = it }

    val phase = state.phase
    val listening = phase == SessionPhase.Starting || phase == SessionPhase.Listening
    // A follow-up keeps Claude's question on screen and listens underneath it.
    val followUp = listening && state.reply.isNotBlank()
    val firstListen = listening && !followUp

    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .heightIn(max = maxHeight)
            .verticalScroll(scroll)
    ) {
        // The user's words: big and light while they talk, then they shrink into a caption above the answer.
        val userLine = if (firstListen) state.partial else state.userText
        val placeholder = firstListen && userLine.isBlank()
        val shownLine = if (placeholder) LISTENING_PLACEHOLDER else userLine
        val size by animateFloatAsState(
            targetValue = if (firstListen) 26f else 16f,
            animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            label = "userSize",
        )
        val color by animateColorAsState(
            targetValue = when {
                placeholder -> ClaudeColors.TextFaint
                firstListen -> ClaudeColors.Text
                else -> ClaudeColors.TextMuted
            },
            animationSpec = tween(300),
            label = "userColor",
        )
        if (shownLine.isNotBlank()) {
            Text(
                text = shownLine,
                style = TextStyle(
                    fontSize = size.sp,
                    lineHeight = (size * 1.3f).sp,
                    fontWeight = if (firstListen) FontWeight.Light else FontWeight.Normal,
                ),
                color = color,
            )
        }

        AnimatedVisibility(
            visible = (phase == SessionPhase.Thinking || phase == SessionPhase.Acting) &&
                state.reply.isBlank() && state.error == null,
            enter = fadeIn(tween(250, delayMillis = 80)) + expandVertically(),
            exit = fadeOut(tween(150)) + shrinkVertically(),
        ) {
            ThinkingShimmer(Modifier.padding(top = 14.dp))
        }

        AnimatedVisibility(
            visible = state.reply.isNotBlank(),
            enter = fadeIn(tween(220)) + expandVertically(spring<IntSize>(stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut(tween(150)) + shrinkVertically(),
        ) {
            Text(
                text = state.reply.ifBlank { last.reply },
                style = ClaudeText.Reply,
                color = ClaudeColors.Text,
                modifier = Modifier.padding(top = if (shownLine.isNotBlank()) 10.dp else 0.dp),
            )
        }

        AnimatedVisibility(
            visible = followUp,
            enter = fadeIn(tween(220)) + expandVertically(),
            exit = fadeOut(tween(150)) + shrinkVertically(),
        ) {
            val blank = state.partial.isBlank()
            Text(
                text = if (blank) LISTENING_PLACEHOLDER else state.partial,
                style = TextStyle(fontSize = 24.sp, lineHeight = 31.sp, fontWeight = FontWeight.Light),
                color = if (blank) ClaudeColors.TextFaint else ClaudeColors.Text,
                modifier = Modifier.padding(top = 16.dp),
            )
        }

        AnimatedVisibility(
            visible = phase == SessionPhase.AwaitingUnlock,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            StatusLine(
                iconRes = R.drawable.ui_lock,
                tint = ClaudeColors.Peach,
                text = "Unlock your phone to continue",
                modifier = Modifier.padding(top = 14.dp),
            )
        }

        AnimatedVisibility(
            visible = state.error != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            StatusLine(
                iconRes = R.drawable.ui_error,
                tint = ClaudeColors.Error,
                text = state.error?.takeIf { it.isNotBlank() } ?: last.error.ifBlank { "Something went wrong" },
                modifier = Modifier.padding(top = 14.dp),
            )
        }
    }
}

@Composable
private fun StatusLine(iconRes: Int, tint: Color, text: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.Top) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = tint,
            modifier = Modifier
                .padding(top = 3.dp)
                .size(20.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(text, style = ClaudeText.Reply.copy(fontSize = 18.sp, lineHeight = 25.sp), color = ClaudeColors.Text)
    }
}

/**
 * Keeps the newest text in view while the reply streams, unless the user has scrolled up to reread
 * something. A new turn (new [turnKey]) re-pins to the bottom.
 */
@Composable
private fun AutoFollow(scroll: ScrollState, turnKey: String) {
    val density = LocalDensity.current
    val slopPx = with(density) { 32.dp.toPx() }
    var pinned by remember { mutableStateOf(true) }
    var touching by remember { mutableStateOf(false) }

    LaunchedEffect(turnKey) { pinned = true }

    LaunchedEffect(scroll) {
        scroll.interactionSource.interactions.collectLatest { interaction ->
            when (interaction) {
                is DragInteraction.Start -> touching = true
                is DragInteraction.Stop, is DragInteraction.Cancel -> {
                    touching = false
                    // Let any fling settle, then decide whether the user left us at the bottom.
                    snapshotFlow { scroll.isScrollInProgress }.first { !it }
                    pinned = scroll.value >= scroll.maxValue - slopPx
                }
            }
        }
    }

    LaunchedEffect(scroll) {
        snapshotFlow { if (pinned && !touching) scroll.maxValue else -1 }.collectLatest { target ->
            if (target > 0 && scroll.value < target) {
                try {
                    scroll.animateScrollTo(target, spring(stiffness = Spring.StiffnessMediumLow))
                } catch (e: CancellationException) {
                    // A user drag outranks our scroll; only rethrow if this effect itself is going away.
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }
}

@Composable
private fun ThinkingShimmer(modifier: Modifier = Modifier) {
    val progress = rememberInfiniteTransition(label = "shimmer").animateFloat(
        initialValue = -0.6f,
        targetValue = 1.6f,
        animationSpec = infiniteRepeatable(tween(1_500, easing = LinearEasing)),
        label = "p",
    )
    Column(
        modifier
            .fillMaxWidth()
            .semantics { contentDescription = "Thinking" },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Thinking",
            style = ClaudeText.Thinking,
            color = Color.White,
            modifier = Modifier.shimmer(progress, ClaudeColors.TextFaint, ClaudeColors.Peach),
        )
        ShimmerBar(progress, Modifier.fillMaxWidth(0.94f))
        ShimmerBar(progress, Modifier.fillMaxWidth(0.62f))
    }
}

@Composable
private fun ShimmerBar(progress: AnimState<Float>, modifier: Modifier) {
    Box(
        modifier
            .height(10.dp)
            .clip(Pill)
            .shimmer(progress, ClaudeColors.CardHigh, ClaudeColors.Coral.copy(alpha = 0.55f))
            .background(Color.White)
    )
}

/** Paints whatever is drawn inside with a moving highlight band (text glyphs, bar shapes). */
private fun Modifier.shimmer(progress: AnimState<Float>, base: Color, highlight: Color): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val w = size.width.coerceAtLeast(1f)
            val cx = progress.value * w
            val band = max(w * 0.45f, 120f)
            drawRect(
                brush = Brush.linearGradient(
                    colors = listOf(base, highlight, base),
                    start = Offset(cx - band, 0f),
                    end = Offset(cx + band, 0f),
                ),
                blendMode = BlendMode.SrcIn,
            )
        }

private enum class ChipStatus { Running, Done, Error }

@Composable
private fun ToolChips(chips: List<Chip>) {
    val listState = rememberLazyListState()
    LaunchedEffect(chips.size) {
        if (chips.isNotEmpty()) listState.animateScrollToItem(chips.lastIndex)
    }
    LazyRow(
        state = listState,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp),
    ) {
        itemsIndexed(chips, key = { index, _ -> index }) { _, chip ->
            ToolChip(chip, Modifier.animateItem())
        }
    }
}

@Composable
private fun ToolChip(chip: Chip, modifier: Modifier = Modifier) {
    val status = when {
        chip.isError -> ChipStatus.Error
        chip.done -> ChipStatus.Done
        else -> ChipStatus.Running
    }
    val background by animateColorAsState(
        if (status == ChipStatus.Error) ClaudeColors.Error.copy(alpha = 0.12f) else ClaudeColors.CardHigh,
        label = "chipBg",
    )
    val border by animateColorAsState(
        when (status) {
            ChipStatus.Error -> ClaudeColors.Error.copy(alpha = 0.45f)
            ChipStatus.Done -> ClaudeColors.Success.copy(alpha = 0.30f)
            ChipStatus.Running -> ClaudeColors.Outline
        },
        label = "chipBorder",
    )
    Row(
        modifier
            .clip(Pill)
            .background(background)
            .border(1.dp, border, Pill)
            .padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            AnimatedContent(
                targetState = status,
                transitionSpec = {
                    (fadeIn(tween(180)) + scaleIn(spring(dampingRatio = 0.5f, stiffness = 600f), initialScale = 0.5f)) togetherWith
                        fadeOut(tween(90))
                },
                label = "chipIcon",
            ) { s ->
                when (s) {
                    ChipStatus.Running -> CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        color = ClaudeColors.Peach,
                        strokeWidth = 1.75.dp,
                    )
                    ChipStatus.Done -> Icon(
                        painter = painterResource(R.drawable.ui_check),
                        contentDescription = "Done",
                        tint = ClaudeColors.Success,
                        modifier = Modifier.size(16.dp),
                    )
                    ChipStatus.Error -> Icon(
                        painter = painterResource(R.drawable.ui_error),
                        contentDescription = "Failed",
                        tint = ClaudeColors.Error,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
        Spacer(Modifier.width(7.dp))
        Text(
            text = chip.text,
            style = ClaudeText.Chip,
            color = if (status == ChipStatus.Error) ClaudeColors.Error else ClaudeColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun NoticeContent(notice: TakeoverNotice, onAction: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, end = 6.dp)
    ) {
        Text(notice.title, style = ClaudeText.Notice, color = ClaudeColors.Text)
        Spacer(Modifier.height(8.dp))
        Text(notice.body, style = ClaudeText.Reply.copy(fontSize = 16.sp, lineHeight = 23.sp), color = ClaudeColors.TextMuted)
        if (notice.actionLabel != null) {
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onAction,
                shape = Pill,
                colors = ButtonDefaults.buttonColors(
                    containerColor = ClaudeColors.Coral,
                    contentColor = Color.White,
                ),
            ) {
                Text(notice.actionLabel)
            }
        }
    }
}

private fun statusLabel(state: SessionState, hasNotice: Boolean): String {
    if (hasNotice || state.error != null) return ""
    return when (state.phase) {
        SessionPhase.Starting, SessionPhase.Listening -> if (state.expectsReply) "Your turn" else "Listening"
        // While nothing has streamed yet the shimmer already says "Thinking".
        SessionPhase.Thinking -> if (state.reply.isBlank()) "" else "Thinking"
        // What Claude is doing right now ("Checking the weather…"); finished tools show nothing.
        SessionPhase.Acting -> state.chips.lastOrNull { !it.done }?.text ?: "Working on it"
        SessionPhase.Speaking -> "Tap the mic to interrupt"
        SessionPhase.AwaitingUnlock -> "Waiting for unlock"
        SessionPhase.Error, SessionPhase.Closing -> ""
    }
}

@Composable
private fun BottomRow(
    state: SessionState,
    hasNotice: Boolean,
    level: AnimState<Float>,
    glow: AnimState<Float>,
    onMic: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedContent(
            targetState = statusLabel(state, hasNotice),
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
            transitionSpec = {
                (fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(120)))
                    .using(SizeTransform(clip = false))
            },
            label = "status",
        ) { label ->
            Text(
                text = label,
                style = ClaudeText.Status,
                color = ClaudeColors.TextFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MicOrb(
            active = !hasNotice && (state.phase == SessionPhase.Starting || state.phase == SessionPhase.Listening),
            level = level,
            glow = glow,
            onClick = onMic,
        )
    }
}

/** Tap to talk / interrupt. Breathes and swells with the voice level while listening. */
@Composable
private fun MicOrb(
    active: Boolean,
    level: AnimState<Float>,
    glow: AnimState<Float>,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.9f else 1f,
        animationSpec = spring(dampingRatio = 0.5f, stiffness = 700f),
        label = "press",
    )
    val activeAmount = animateFloatAsState(if (active) 1f else 0f, tween(350), label = "orbActive")
    val fill by animateColorAsState(if (active) ClaudeColors.Coral else ClaudeColors.CardHigh, tween(300), label = "orbFill")
    val tint by animateColorAsState(if (active) Color.White else ClaudeColors.Coral, tween(300), label = "orbTint")
    val breath = rememberInfiniteTransition(label = "breath").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_700, easing = LinearEasing)),
        label = "b",
    )

    Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .matchParentSize()
                .drawBehind {
                    val a = activeAmount.value * glow.value.coerceAtLeast(0.4f)
                    if (a <= 0.01f) return@drawBehind
                    val base = 28.dp.toPx()
                    val lv = level.value
                    val haloRadius = base * (1.05f + 0.22f * lv)
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to ClaudeColors.Coral.copy(alpha = 0.45f * a * (0.4f + lv)),
                            1f to Color.Transparent,
                            center = center,
                            radius = haloRadius * 1.25f,
                        ),
                        radius = haloRadius * 1.25f,
                    )
                    for (i in 0..1) {
                        val p = (breath.value + i * 0.5f) % 1f
                        val r = base * (1f + p * (0.18f + 0.16f * lv))
                        drawCircle(
                            color = ClaudeColors.Peach.copy(alpha = (1f - p) * 0.35f * a),
                            radius = r,
                            style = Stroke(width = 1.5.dp.toPx()),
                        )
                    }
                }
        )
        Box(
            Modifier
                .size(56.dp)
                .graphicsLayer {
                    val s = pressScale * (1f + 0.10f * level.value * activeAmount.value)
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .background(fill)
                .clickable(
                    interactionSource = interaction,
                    indication = ripple(color = Color.White),
                    role = Role.Button,
                    onClickLabel = "Talk to Claude",
                ) {
                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    onClick()
                }
                .semantics { contentDescription = "Talk to Claude" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ui_mic),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

/** "claude-opus-5-5" -> "Opus 5.5", "anthropic/claude-sonnet-5-5" -> "Sonnet 5.5". Falls back to the raw id. */
internal fun modelLabel(id: String): String {
    val base = id.trim().substringAfterLast('/').removePrefix("claude-")
    val parts = base.split('-', '_').filter { p -> p.isNotBlank() && !(p.length >= 8 && p.all(Char::isDigit)) }
    val name = parts.filter { p -> p.any(Char::isLetter) }
        .joinToString(" ") { p -> p.replaceFirstChar { it.titlecase() } }
    val version = parts.filter { p -> p.all { it.isDigit() || it == '.' } }.joinToString(".")
    return listOf(name, version).filter { it.isNotBlank() }.joinToString(" ").ifBlank { id.ifBlank { "Smarter model" } }
}
