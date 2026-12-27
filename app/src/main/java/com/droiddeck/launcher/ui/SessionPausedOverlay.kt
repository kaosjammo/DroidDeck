package com.droiddeck.launcher.ui

import android.os.Build
import android.view.KeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.droiddeck.launcher.R
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class PausedFrame(val image: ImageBitmap, val bounds: android.graphics.Rect)

private class HoldGestureState {
    var activePointers = 0
    var cancelled = false
    var holdJob: Job? = null
    var resetJob: Job? = null
}

private const val CARD_SCALE = 0.82f
private const val FRAME_WAIT_MS = 600L
internal const val HOLD_TO_RESUME_MS = 1000L
internal const val HOLD_UNENGAGED_RESET_MS = 400L
internal const val RESUME_ORB_TAG = "resume-session"
internal val ResumeHoldProgressKey = SemanticsPropertyKey<Float>("ResumeHoldProgress")
private val PopEasing = CubicBezierEasing(0.3f, 1.5f, 0.4f, 1f)

internal fun holdProgressFraction(elapsedNanos: Long, durationMs: Long = HOLD_TO_RESUME_MS): Float {
    if (durationMs <= 0L) return 1f
    return (elapsedNanos.coerceAtLeast(0L).toDouble() / (durationMs * 1_000_000.0)).toFloat().coerceIn(0f, 1f)
}

private fun tone(saturation: Float, brightness: Float): ColorMatrix =
    ColorMatrix().apply {
        setToSaturation(saturation)
        timesAssign(ColorMatrix().apply { setToScale(brightness, brightness, brightness, 1f) })
    }

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SessionPausedOverlay(
    suspended: Boolean,
    engaged: Boolean,
    failures: Int,
    frame: PausedFrame?,
    animateIn: Boolean,
    title: String,
    onResume: () -> Unit,
    onFrameNeeded: () -> Unit,
    onHidden: () -> Unit,
) {
    val currentFrame by rememberUpdatedState(frame)
    val currentOnResume by rememberUpdatedState(onResume)
    var shown by remember { mutableStateOf(suspended) }
    var holding by remember { mutableStateOf(false) }
    var pendingCompletedHold by remember { mutableStateOf(false) }
    val lift = remember { Animatable(if (suspended) 1f else 0f) }
    val orb = remember { Animatable(if (suspended) 1f else 0f) }
    val press = remember { Animatable(1f) }
    val ring = remember { Animatable(0f) }
    val holdProgress = remember { Animatable(0f) }
    val shake = remember { Animatable(0f) }
    val gestureState = remember { HoldGestureState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(suspended, engaged) {
        when {
            suspended && !engaged -> {
                if (!shown && animateIn) {
                    if (currentFrame == null) {
                        onFrameNeeded()
                        withTimeoutOrNull(FRAME_WAIT_MS) { snapshotFlow { currentFrame }.first { it != null } }
                    }
                    shown = true
                    launch { press.animateTo(1f, Motion.sp(0.5f, Spring.StiffnessMedium)) }
                    launch { ring.animateTo(0f, Motion.tw(200)) }
                    launch { holdProgress.animateTo(0f, Motion.tw(200)) }
                    launch { lift.animateTo(1f, Motion.tw(520)) }
                    orb.animateTo(1f, Motion.tw(380, delay = if (orb.value < 0.5f) 260 else 0, easing = PopEasing))
                    return@LaunchedEffect
                }
                if (!shown) {
                    if (currentFrame == null) {
                        onFrameNeeded()
                        withTimeoutOrNull(FRAME_WAIT_MS) { snapshotFlow { currentFrame }.first { it != null } }
                    }
                    press.snapTo(1f)
                    ring.snapTo(0f)
                    holdProgress.snapTo(0f)
                    lift.snapTo(1f)
                    orb.snapTo(1f)
                    shown = true
                    return@LaunchedEffect
                }
                launch { press.animateTo(1f, Motion.sp(0.5f, Spring.StiffnessMedium)) }
                launch { ring.animateTo(0f, Motion.tw(200)) }
                launch { holdProgress.animateTo(0f, Motion.tw(200)) }
                orb.animateTo(1f, Motion.tw(200))
            }
            suspended -> {
                if (!shown) return@LaunchedEffect
                // Carry forward the hold ring so completing a touch hold does not rewind to 0.25.
                val startRing = maxOf(ring.value, holdProgress.value)
                holdProgress.snapTo(0f)
                ring.snapTo(startRing)
                launch { orb.animateTo(1f, Motion.tw(200)) }
                launch { press.animateTo(0.92f, Motion.tw(140)) }
                if (startRing < 1f) {
                    if (startRing < 0.25f) ring.animateTo(0.25f, Motion.tw(140))
                    if (startRing < 0.8f) ring.animateTo(0.8f, Motion.tw(650, easing = CubicBezierEasing(0.1f, 0.6f, 0.3f, 1f)))
                    if (startRing < 0.92f) ring.animateTo(0.92f, Motion.tw(2000, easing = LinearOutSlowInEasing))
                }
            }
            shown -> {
                val startRing = maxOf(ring.value, holdProgress.value)
                holdProgress.snapTo(0f)
                ring.snapTo(startRing)
                ring.animateTo(1f, Motion.tw(110))
                coroutineScope {
                    launch { orb.animateTo(0f, Motion.tw(220, easing = FastOutLinearInEasing)) }
                    lift.animateTo(0f, Motion.sp(0.62f, 380f))
                }
                shown = false
                ring.snapTo(0f)
                holdProgress.snapTo(0f)
                press.snapTo(1f)
                holding = false
                onHidden()
            }
        }
    }

    val seenFailures = remember { mutableIntStateOf(failures) }
    LaunchedEffect(failures) {
        if (failures == seenFailures.intValue) return@LaunchedEffect
        seenFailures.intValue = failures
        if (!shown) return@LaunchedEffect
        if (suspended && !engaged) {
            pendingCompletedHold = false
            launch { holdProgress.animateTo(0f, Motion.tw(200)) }
            launch { ring.animateTo(0f, Motion.tw(200)) }
            launch { press.animateTo(1f, Motion.sp(0.5f, Spring.StiffnessMedium)) }
        }
        if (Motion.scale == 0f) return@LaunchedEffect
        shake.animateTo(0f, keyframes {
            durationMillis = Motion.ms(360)
            10f at Motion.ms(60)
            -8f at Motion.ms(140)
            5f at Motion.ms(220)
            -2f at Motion.ms(300)
        })
    }

    if (!shown) return

    val presence = lift.value.coerceIn(0f, 1f)
    val idle = suspended && !engaged
    val currentIdle by rememberUpdatedState(idle)

    fun cancelActiveHold(resetVisuals: Boolean) {
        val job = gestureState.holdJob
        if (job != null || holding) {
            gestureState.cancelled = true
            gestureState.holdJob = null
            job?.cancel()
            holding = false
            if (resetVisuals && currentIdle) {
                gestureState.resetJob?.cancel()
                gestureState.resetJob = scope.launch {
                    launch { holdProgress.animateTo(0f, Motion.tw(200)) }
                    launch { press.animateTo(1f, Motion.sp(0.5f, Spring.StiffnessMedium)) }
                }
            }
        }
    }

    LaunchedEffect(idle) {
        if (!idle) {
            pendingCompletedHold = false
            cancelActiveHold(resetVisuals = false)
        }
    }

    LaunchedEffect(pendingCompletedHold, suspended, engaged) {
        if (!pendingCompletedHold || !suspended || engaged) return@LaunchedEffect
        // Reset the ring if onResume never engages or dismisses the overlay.
        delay(HOLD_UNENGAGED_RESET_MS)
        if (pendingCompletedHold && suspended && !engaged && !holding) {
            coroutineScope {
                launch { holdProgress.animateTo(0f, Motion.tw(200)) }
                launch { press.animateTo(1f, Motion.sp(0.5f, Spring.StiffnessMedium)) }
            }
            pendingCompletedHold = false
        }
    }

    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    val resumeLabel = stringResource(R.string.resume_session)
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ringProgress = remember(ring, holdProgress) { { maxOf(ring.value, holdProgress.value) } }
    val orbPresence = remember(orb) { { orb.value } }
    val orbPress = remember(press) { { press.value } }
    val orbShake = remember(shake) { { shake.value } }
    fun directResume() {
        cancelActiveHold(resetVisuals = false)
        currentOnResume()
    }
    val holdModifier = Modifier
        .testTag(RESUME_ORB_TAG)
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = true)
                if (!currentIdle || gestureState.activePointers > 1) return@awaitEachGesture
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = minOf(size.width, size.height) / 2f
                if ((down.position - center).getDistance() > radius) return@awaitEachGesture
                down.consume()
                gestureState.resetJob?.cancel()
                gestureState.resetJob = null
                gestureState.cancelled = false
                pendingCompletedHold = false

                var completed = false
                val holdJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    holding = true
                    holdProgress.snapTo(0f)
                    val pressJob = launch { press.animateTo(0.92f, Motion.tw(140)) }
                    try {
                        // Measure wall frames directly so reduced motion still enforces a real hold.
                        var startNanos = Long.MIN_VALUE
                        while (currentIdle && !gestureState.cancelled) {
                            val now = withFrameNanos { it }
                            if (!currentIdle || gestureState.cancelled) break
                            if (startNanos == Long.MIN_VALUE) startNanos = now
                            val fraction = holdProgressFraction(now - startNanos)
                            holdProgress.snapTo(fraction)
                            if (fraction >= 1f) {
                                if (!currentIdle || gestureState.cancelled) break
                                completed = true
                                holding = false
                                gestureState.holdJob = null
                                pendingCompletedHold = true
                                currentOnResume()
                                break
                            }
                        }
                    } finally {
                        pressJob.cancel()
                        holding = false
                    }
                }
                if (holdJob.isActive) gestureState.holdJob = holdJob

                try {
                    val slop = viewConfiguration.touchSlop
                    fun withinHoldBounds(pos: Offset): Boolean =
                        (pos - down.position).getDistance() <= slop &&
                            (pos - center).getDistance() <= radius
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null || !change.pressed || change.isConsumed) {
                            change?.consume()
                            break
                        }
                        if (!currentIdle) {
                            change.consume()
                            break
                        }
                        if (completed) {
                            change.consume()
                            continue
                        }
                        if (gestureState.cancelled || event.changes.any { it.id != down.id && it.pressed }) {
                            break
                        }
                        if (!change.historical.all { withinHoldBounds(it.position) } || !withinHoldBounds(change.position)) {
                            break
                        }
                        change.consume()
                    }
                } finally {
                    if (!completed) cancelActiveHold(resetVisuals = true)
                }
            }
        }
    val interactiveModifier = Modifier
        .focusRequester(focus)
        .controllerConfirm(enabled = idle, onClick = { directResume() })
        .onPreviewKeyEvent { event ->
            val native = event.nativeKeyEvent
            if (native.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                native.keyCode == KeyEvent.KEYCODE_ENTER ||
                native.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            ) {
                if (idle && native.action == KeyEvent.ACTION_DOWN && native.repeatCount == 0) directResume()
                true
            } else {
                false
            }
        }
        .focusable(interactionSource = source)
        .semantics {
            role = Role.Button
            contentDescription = resumeLabel
            this[ResumeHoldProgressKey] = ringProgress()
            onClick(label = resumeLabel) {
                if (idle) directResume()
                true
            }
        }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.count { it.pressed }
                        gestureState.activePointers = pressed
                        if (pressed > 1) cancelActiveHold(resetVisuals = true)
                    }
                }
            }
            .blockTouches()
            .semantics { contentDescription = title },
    ) {
        if (frame != null) {
            PausedCard(frame, lift.value, presence)
        } else {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = presence }.background(Color.Black.copy(alpha = 0.55f)))
        }
        ResumeOrb(
            presence = orbPresence,
            press = orbPress,
            ring = ringProgress,
            shake = orbShake,
            idle = idle,
            holding = holding,
            focused = focused,
            touchModifier = holdModifier,
            interactiveModifier = interactiveModifier,
        )
        HoldResumeHint(presence = orbPresence, idle = idle, holding = holding)
    }
}

@Composable
private fun BoxScope.PausedCard(frame: PausedFrame, lift: Float, presence: Float) {
    val density = LocalDensity.current
    val bounds = frame.bounds
    val ambient = remember { ColorFilter.colorMatrix(tone(0.1f, 0.3f)) }
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = presence }.background(Color.Black)) {
        Image(
            frame.image, contentDescription = null, contentScale = ContentScale.Crop, colorFilter = ambient,
            modifier = Modifier.fillMaxSize().then(if (Build.VERSION.SDK_INT >= 31) Modifier.blur(32.dp) else Modifier),
        )
    }
    Image(
        frame.image, contentDescription = null, contentScale = ContentScale.FillBounds,
        colorFilter = ColorFilter.colorMatrix(tone(1f - 0.92f * presence, 1f - 0.45f * presence)),
        modifier = Modifier
            .align(Alignment.TopStart)
            .offset { IntOffset(bounds.left, bounds.top) }
            .size(with(density) { bounds.width().toDp() }, with(density) { bounds.height().toDp() })
            .graphicsLayer {
                val scale = 1f - (1f - CARD_SCALE) * lift
                scaleX = scale
                scaleY = scale
                shape = RoundedCornerShape((20f * presence).dp)
                clip = true
                shadowElevation = 24.dp.toPx() * presence
            },
    )
}

@Composable
private fun ResumeOrb(
    presence: () -> Float,
    press: () -> Float,
    ring: () -> Float,
    shake: () -> Float,
    idle: Boolean,
    holding: Boolean,
    focused: Boolean,
    touchModifier: Modifier = Modifier,
    interactiveModifier: Modifier = Modifier,
) {
    val ringActive by remember(ring) { derivedStateOf { ring() > 0f } }
    val glintAlpha = animateFloatAsState(if (idle && !holding && !ringActive) 1f else 0f, Motion.tw(160), label = "glintAlpha")
    val glint: State<Float>? = if (Motion.scale > 0f) {
        rememberInfiniteTransition(label = "glint").animateFloat(
            0f, 360f, infiniteRepeatable(tween(Motion.ms(3600), easing = LinearEasing)), label = "glintAngle",
        )
    } else null
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(96.dp)
            .then(touchModifier)
            .graphicsLayer {
                val p = presence()
                val scale = press() * (0.4f + 0.6f * p)
                scaleX = scale
                scaleY = scale
                alpha = p.coerceIn(0f, 1f)
                translationX = shake().dp.toPx()
            }
            .drawBehind {
                val halo = size.minDimension * 0.8f
                drawCircle(Brush.radialGradient(0.6f to Color.Black.copy(alpha = 0.35f), 1f to Color.Transparent, radius = halo), radius = halo)
            }
            .clip(CircleShape)
            .background(Color.White.copy(alpha = 0.08f))
            .glideBorder(focused && !holding && !ringActive, CircleShape, Color.White, hotFillAlpha = 0f)
            .then(interactiveModifier)
            .drawWithContent {
                drawContent()
                val stroke = 2.5.dp.toPx()
                val radius = size.minDimension / 2f * 0.92f
                val ga = glintAlpha.value
                if (glint != null && ga > 0f) {
                    rotate(glint.value) {
                        drawCircle(
                            Brush.sweepGradient(
                                0f to Color.Transparent,
                                0.083f to Color.White.copy(alpha = 0.4f * ga),
                                0.166f to Color.Transparent,
                                1f to Color.Transparent,
                            ),
                            radius = radius, style = Stroke(stroke),
                        )
                    }
                }
                val r = ring()
                if (r > 0f) {
                    drawCircle(Color.White.copy(alpha = 0.18f), radius = radius, style = Stroke(stroke))
                    drawArc(
                        Color.White, startAngle = -90f, sweepAngle = 360f * r.coerceAtMost(1f), useCenter = false,
                        topLeft = Offset(center.x - radius, center.y - radius), size = Size(radius * 2f, radius * 2f),
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
            },
    ) {
        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(48.dp))
    }
}

@Composable
private fun BoxScope.HoldResumeHint(presence: () -> Float, idle: Boolean, holding: Boolean) {
    val targetAlpha = when {
        !idle -> 0f
        holding -> 0.95f
        else -> 0.72f
    }
    val hintAlpha = animateFloatAsState(targetAlpha, Motion.tw(160), label = "holdHintAlpha")
    val visible by remember(presence) { derivedStateOf { (hintAlpha.value * presence()) > 0f } }
    if (!visible) return
    Text(
        text = stringResource(R.string.resume_hold_hint),
        color = Color.White,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        style = TextStyle(shadow = Shadow(color = Color.Black.copy(alpha = 0.65f), offset = Offset(0f, 1f), blurRadius = 8f)),
        modifier = Modifier
            .align(Alignment.Center)
            .offset(y = 72.dp)
            .padding(horizontal = 24.dp)
            .graphicsLayer { alpha = (hintAlpha.value * presence()).coerceIn(0f, 1f) },
    )
}

@Composable
internal fun SessionPausedStill(frame: PausedFrame?, ring: Float = 0f, holding: Boolean = ring > 0f) {
    val press = if (holding) 0.92f else 1f
    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
        if (frame != null) {
            PausedCard(frame, lift = 1f, presence = 1f)
        } else {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
        }
        ResumeOrb(
            presence = { 1f },
            press = { press },
            ring = { ring },
            shake = { 0f },
            idle = true,
            holding = holding,
            focused = false,
        )
        HoldResumeHint(presence = { 1f }, idle = true, holding = holding)
    }
}
