package com.joeblau.flashpaper.core.editor

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Suppresses Android's floating Copy / Paste / Select All toolbar over the camera preview,
 * matching Apple's `TextOverlayView.canPerformAction(_:withSender:)` guardrails.
 */
private object SuppressingTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden

    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?,
    ) = Unit

    override fun hide() = Unit
}

/**
 * Reconciles synchronous IME edits in [BasicTextField] with asynchronous [StateFlow] updates so
 * fast or bilingual IME composition is never clobbered by stale echoes, while genuine external
 * updates (Clear edits, Lock restore) synchronize immediately.
 */
internal class CaptionTextSyncBuffer(
    initialText: String,
    initialResetRevision: Int = 0,
    initialEditRevision: Long = 0L,
) {
    private var lastObservedExternal: String = initialText
    private var lastObservedResetRevision: Int = initialResetRevision
    private var lastObservedEditRevision: Long = initialEditRevision
    private var nextLocalEditRevision: Long = maxOf(0L, initialEditRevision)
    private var activeLocalMinRevision: Long = nextLocalEditRevision + 1L
    private var latestLocalEditRevision: Long = initialEditRevision
    private val pendingDispatched = ArrayDeque<String>()

    fun recordLocalEdit(text: String): Long {
        nextLocalEditRevision += 1L
        latestLocalEditRevision = nextLocalEditRevision
        pendingDispatched.addLast(text)
        if (pendingDispatched.size > 64) {
            pendingDispatched.removeFirst()
        }
        return latestLocalEditRevision
    }

    fun reconcileExternal(
        externalText: String,
        currentLocalText: String,
        externalResetRevision: Int = lastObservedResetRevision,
        externalEditRevision: Long? = null,
    ): String? {
        if (externalResetRevision != lastObservedResetRevision) {
            lastObservedResetRevision = externalResetRevision
            lastObservedExternal = externalText
            pendingDispatched.clear()
            val nextRev = externalEditRevision ?: 0L
            lastObservedEditRevision = nextRev
            nextLocalEditRevision = maxOf(nextLocalEditRevision, nextRev)
            activeLocalMinRevision = nextLocalEditRevision + 1L
            latestLocalEditRevision = nextRev
            return if (externalText != currentLocalText) externalText else null
        }

        if (externalEditRevision != null) {
            if (externalEditRevision == lastObservedEditRevision && externalText == lastObservedExternal) {
                return null
            }
            val isLocalEcho = externalEditRevision in activeLocalMinRevision..latestLocalEditRevision &&
                (externalEditRevision != lastObservedEditRevision || externalText == lastObservedExternal)
            lastObservedExternal = externalText
            lastObservedEditRevision = externalEditRevision
            if (isLocalEcho) {
                if (externalEditRevision == latestLocalEditRevision) {
                    pendingDispatched.clear()
                }
                return null
            }
            pendingDispatched.clear()
            nextLocalEditRevision = maxOf(nextLocalEditRevision, externalEditRevision)
            activeLocalMinRevision = nextLocalEditRevision + 1L
            latestLocalEditRevision = externalEditRevision
            return if (externalText != currentLocalText) externalText else null
        }

        if (externalText == lastObservedExternal) return null
        lastObservedExternal = externalText
        val idx = pendingDispatched.lastIndexOf(externalText)
        if (idx >= 0) {
            repeat(idx + 1) { pendingDispatched.removeFirst() }
            return null
        }
        pendingDispatched.clear()
        return if (externalText != currentLocalText) externalText else null
    }
}

internal fun isCaptionWithinLineLimit(
    text: String,
    maxLines: Int,
    renderedLineCount: Int,
): Boolean = maxLines == Int.MAX_VALUE ||
    (text.count { it == '\n' } < maxLines && renderedLineCount in 1..maxLines)

/**
 * Whether a caption edit may be applied. An edit within the line limit is always allowed. A caption
 * that already renders past the limit (for example after the viewport narrowed or the font scale
 * grew) may still be shortened, as long as the edit removes text and adds no rendered lines or
 * hard line breaks, so the user is never stuck unable to delete.
 */
internal fun isCaptionEditAllowed(
    proposedText: String,
    proposedRenderedLineCount: Int,
    currentText: String,
    currentRenderedLineCount: () -> Int,
    maxLines: Int,
): Boolean {
    if (isCaptionWithinLineLimit(proposedText, maxLines, proposedRenderedLineCount)) return true
    if (proposedText.length >= currentText.length) return false
    if (proposedText.count { it == '\n' } > currentText.count { it == '\n' }) return false
    return proposedRenderedLineCount in 1..currentRenderedLineCount()
}

/**
 * Font padding for exported caption and song badge [StaticLayout]s. The on-screen preview is drawn
 * by Compose `Text`/`BasicTextField` without a `PlatformTextStyle`, so it uses Compose's default
 * (`includeFontPadding = false`). Exports must match, or captions render taller and shifted down.
 */
internal const val EXPORT_TEXT_INCLUDE_FONT_PADDING: Boolean = false

internal fun captionLineProbe(text: String): String = if (text.endsWith('\n')) "$text " else text

internal fun captionTextWidthBoundsPx(
    widthPx: Int,
    referenceWidthDp: Float,
): Pair<Int, Int> {
    val safeRefWidth = if (referenceWidthDp.isFinite() && referenceWidthDp > 0f) {
        referenceWidthDp
    } else {
        DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    val pxPerDp = widthPx.toFloat() / safeRefWidth
    val maxTextWidth = ((TextOverlayState.maxBoxWidthDp(safeRefWidth) - 16f).coerceAtLeast(1f) * pxPerDp)
        .roundToInt()
        .coerceIn(1, widthPx)
    val minTextWidth = ((TextOverlayState.MIN_BOX_WIDTH_DP - 16f).coerceAtLeast(1f) * pxPerDp)
        .roundToInt()
        .coerceIn(1, maxTextWidth)
    return minTextWidth to maxTextWidth
}

internal fun fitCaptionTextWidthPx(
    maxLineWidthPx: Float,
    minTextWidthPx: Int,
    maxTextWidthPx: Int,
): Int = ceil(maxLineWidthPx.coerceAtLeast(0f))
    .toInt()
    .coerceIn(minTextWidthPx, maxTextWidthPx)

/**
 * Pass-through, dynamically auto-sizing, draggable, pinch-scalable, two-finger rotatable
 * caption overlay mirroring Apple's `TextOverlayView.swift` & `CameraOverlayView.swift`.
 *
 * - Default typography: `44sp` ExtraBold (weight 800 = `.heavy`) crisp white with centered
 *   alignment and `3dp` radius `85%` black drop shadow (`offset = 0`).
 * - Messages companion passes `state.fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP` (`36f`)
 *   and `maxLines = 4`.
 * - When [isEditingText] is `false`: renders a non-focusable, pass-through [Text] node so Android
 *   never restores keyboard focus on launch or after backgrounding and never blocks camera gestures.
 * - When [isEditingText] is `true`: activates live [BasicTextField] editing with white caret,
 *   autocorrect enabled, suppressed copy/paste toolbar, and simultaneous pan/pinch/rotate transforms.
 */
@Composable
fun TextOverlayCanvas(
    state: TextOverlayState,
    isEditingText: Boolean,
    onTextChanged: (String, Int) -> Unit,
    onTransformChanged: (
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) -> Unit,
    modifier: Modifier = Modifier,
    maxLines: Int = state.maxLines,
    captionResetRevision: Int = 0,
    onBackgroundTap: (() -> Unit)? = null,
    onTextEdited: ((text: String, lineCount: Int, editRevision: Long) -> Unit)? = null,
) {
    if (!isEditingText && !state.hasText) return

    val effectiveMaxLines = when {
        maxLines != Int.MAX_VALUE && maxLines > 0 -> maxLines
        state.maxLines > 0 -> state.maxLines
        else -> Int.MAX_VALUE
    }

    // Pin canvas artwork typography to image-space dp (fontScale = 1f) so live preview,
    // maxLines enforcement, and StaticLayout export match 1:1 across all Android font scales.
    val hostDensity = LocalDensity.current
    val imageSpaceDensity = remember(hostDensity.density) {
        Density(density = hostDensity.density, fontScale = 1f)
    }

    CompositionLocalProvider(LocalDensity provides imageSpaceDensity) {
        TextOverlayCanvasContent(
            state = state,
            isEditingText = isEditingText,
            onTextChanged = onTextChanged,
            onTextEdited = onTextEdited,
            onTransformChanged = onTransformChanged,
            modifier = modifier,
            maxLines = effectiveMaxLines,
            captionResetRevision = captionResetRevision,
            onBackgroundTap = onBackgroundTap,
        )
    }
}

@Composable
private fun TextOverlayCanvasContent(
    state: TextOverlayState,
    isEditingText: Boolean,
    onTextChanged: (String, Int) -> Unit,
    onTextEdited: ((text: String, lineCount: Int, editRevision: Long) -> Unit)?,
    onTransformChanged: (
        deltaNormalizedX: Float,
        deltaNormalizedY: Float,
        scaleFactor: Float,
        rotationDeltaDegrees: Float,
    ) -> Unit,
    modifier: Modifier,
    maxLines: Int,
    captionResetRevision: Int,
    onBackgroundTap: (() -> Unit)?,
) {
    val density = LocalDensity.current
    val shadowBlurPx = with(density) { TextOverlayState.SHADOW_RADIUS_DP.dp.toPx() }
    val captionTextStyle = remember(state.colorArgb, state.fontSizeSp, shadowBlurPx) {
        TextStyle(
            color = Color(state.colorArgb),
            fontSize = state.fontSizeSp.sp,
            fontWeight = FontWeight.ExtraBold,
            textAlign = TextAlign.Center,
            shadow = Shadow(
                color = Color.Black.copy(alpha = TextOverlayState.SHADOW_OPACITY),
                offset = Offset.Zero,
                blurRadius = shadowBlurPx,
            ),
        )
    }

    val currentState by rememberUpdatedState(state)
    val currentOnTextChanged by rememberUpdatedState(onTextChanged)
    val currentOnTextEdited by rememberUpdatedState(onTextEdited)
    val currentOnTransform by rememberUpdatedState(onTransformChanged)
    val currentOnBackgroundTap by rememberUpdatedState(onBackgroundTap)
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    // Live pan/pinch/rotate deltas read exclusively inside graphicsLayer so gesture tracking
    // runs at display refresh rate with zero CameraScreen / BasicTextField recompositions.
    val liveDeltaNormX = remember { mutableFloatStateOf(0f) }
    val liveDeltaNormY = remember { mutableFloatStateOf(0f) }
    val liveScaleMul = remember { mutableFloatStateOf(1f) }
    val liveRotationDelta = remember { mutableFloatStateOf(0f) }

    val transformAndTapModifier = if (isEditingText) {
        Modifier
            .pointerInput(captionResetRevision) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var zoom = 1f
                    var rotation = 0f
                    var pan = Offset.Zero
                    var pastTouchSlop = false
                    var didTransform = false
                    var completedGesture = false
                    var canceledGesture = false
                    val touchSlop = viewConfiguration.touchSlop

                    try {
                        do {
                            val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                            val canceled = event.changes.any { it.isConsumed }
                            if (canceled) {
                                canceledGesture = true
                                break
                            }

                            val zoomChange = event.calculateZoom()
                            val rotationChange = event.calculateRotation()
                            val panChange = event.calculatePan()

                            if (!pastTouchSlop) {
                                zoom *= zoomChange
                                rotation += rotationChange
                                pan += panChange

                                val centroidSize = event.calculateCentroidSize(useCurrent = false)
                                val zoomMotion = abs(1f - zoom) * centroidSize
                                val rotationMotion = abs(rotation * PI.toFloat() * centroidSize / 180f)
                                val panMotion = pan.getDistance()

                                if (zoomMotion > touchSlop ||
                                    rotationMotion > touchSlop ||
                                    panMotion > touchSlop
                                ) {
                                    pastTouchSlop = true
                                }
                            }

                            if (pastTouchSlop) {
                                val width = size.width.toFloat()
                                val height = size.height.toFloat()
                                if (width > 0f && height > 0f &&
                                    (rotationChange != 0f || zoomChange != 1f || panChange != Offset.Zero)
                                ) {
                                    didTransform = true
                                    liveDeltaNormX.floatValue += panChange.x / width
                                    liveDeltaNormY.floatValue += panChange.y / height
                                    liveScaleMul.floatValue *= zoomChange
                                    liveRotationDelta.floatValue += rotationChange
                                }
                                event.changes.forEach { change ->
                                    if (change.positionChanged()) {
                                        change.consume()
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })
                        completedGesture = !canceledGesture
                    } finally {
                        if (completedGesture && didTransform) {
                            val dx = liveDeltaNormX.floatValue
                            val dy = liveDeltaNormY.floatValue
                            val scaleMul = liveScaleMul.floatValue
                            val rotDelta = liveRotationDelta.floatValue
                            if (dx != 0f || dy != 0f || scaleMul != 1f || rotDelta != 0f) {
                                currentOnTransform(dx, dy, scaleMul, rotDelta)
                            }
                        }
                        liveDeltaNormX.floatValue = 0f
                        liveDeltaNormY.floatValue = 0f
                        liveScaleMul.floatValue = 1f
                        liveRotationDelta.floatValue = 0f
                    }
                }
            }
            .then(
                if (onBackgroundTap != null) {
                    Modifier.pointerInput(Unit) {
                        detectTapGestures(onTap = { currentOnBackgroundTap?.invoke() })
                    }
                } else {
                    Modifier
                },
            )
    } else {
        Modifier
    }

    val overlayWidthDp = if (containerSize.width > 0) {
        with(density) { containerSize.width.toDp().value }
    } else {
        DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    val maxTextBoxWidthDp = TextOverlayState.maxBoxWidthDp(overlayWidthDp)

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { containerSize = it }
            .then(transformAndTapModifier),
        contentAlignment = Alignment.Center,
    ) {
        val transformedModifier = Modifier
            .graphicsLayer {
                val widthPx = containerSize.width.toFloat()
                val heightPx = containerSize.height.toFloat()
                val effectiveX = (currentState.normalizedX + liveDeltaNormX.floatValue)
                    .coerceIn(TextOverlayState.MIN_NORMALIZED_X, TextOverlayState.MAX_NORMALIZED_X)
                val effectiveY = (currentState.normalizedY + liveDeltaNormY.floatValue)
                    .coerceIn(TextOverlayState.MIN_NORMALIZED_Y, TextOverlayState.MAX_NORMALIZED_Y)
                val effectiveScale = currentState.zoomedScale(liveScaleMul.floatValue)
                val effectiveRot = currentState.rotationDegrees + liveRotationDelta.floatValue
                translationX = (effectiveX - 0.5f) * widthPx
                translationY = (effectiveY - 0.5f) * heightPx
                scaleX = effectiveScale
                scaleY = effectiveScale
                rotationZ = effectiveRot
            }
            .then(if (maxLines == Int.MAX_VALUE) Modifier.wrapContentHeight(unbounded = true) else Modifier)
            .widthIn(
                min = TextOverlayState.MIN_BOX_WIDTH_DP.dp,
                max = maxTextBoxWidthDp.dp,
            )
            .heightIn(min = TextOverlayState.MIN_BOX_HEIGHT_DP.dp)
            .padding(horizontal = 8.dp, vertical = 4.dp)

        if (isEditingText) {
            val focusRequester = remember { FocusRequester() }
            val keyboardController = LocalSoftwareKeyboardController.current
            val textMeasurer = rememberTextMeasurer()
            val syncBuffer = remember {
                CaptionTextSyncBuffer(
                    initialText = state.text,
                    initialResetRevision = captionResetRevision,
                    initialEditRevision = state.editRevision,
                )
            }
            var textFieldValue by remember {
                mutableStateOf(
                    TextFieldValue(
                        text = state.text,
                        selection = TextRange(state.text.length),
                    ),
                )
            }
            LaunchedEffect(state.text, state.editRevision, captionResetRevision) {
                val externalUpdate = syncBuffer.reconcileExternal(
                    externalText = state.text,
                    currentLocalText = textFieldValue.text,
                    externalResetRevision = captionResetRevision,
                    externalEditRevision = state.editRevision.takeIf { currentOnTextEdited != null || it > 0L },
                )
                if (externalUpdate != null) {
                    textFieldValue = TextFieldValue(
                        text = externalUpdate,
                        selection = TextRange(externalUpdate.length),
                    )
                }
            }
            val innerMaxWidthPx = with(density) {
                ((maxTextBoxWidthDp - 16f).coerceAtLeast(1f)).dp.roundToPx()
            }.coerceAtLeast(1)

            LaunchedEffect(Unit) {
                focusRequester.requestFocus()
                keyboardController?.show()
            }

            CompositionLocalProvider(LocalTextToolbar provides SuppressingTextToolbar) {
                BasicTextField(
                    value = textFieldValue,
                    onValueChange = { proposed ->
                        val textChanged = proposed.text != textFieldValue.text
                        var renderedLineCount = proposed.text.count { it == '\n' } + 1
                        if (textChanged && maxLines != Int.MAX_VALUE) {
                            val measured = textMeasurer.measure(
                                text = captionLineProbe(proposed.text),
                                style = captionTextStyle,
                                constraints = Constraints(maxWidth = innerMaxWidthPx),
                            )
                            renderedLineCount = measured.lineCount
                            val allowed = isCaptionEditAllowed(
                                proposedText = proposed.text,
                                proposedRenderedLineCount = renderedLineCount,
                                currentText = textFieldValue.text,
                                currentRenderedLineCount = {
                                    textMeasurer.measure(
                                        text = captionLineProbe(textFieldValue.text),
                                        style = captionTextStyle,
                                        constraints = Constraints(maxWidth = innerMaxWidthPx),
                                    ).lineCount
                                },
                                maxLines = maxLines,
                            )
                            if (!allowed) return@BasicTextField
                        }
                        textFieldValue = proposed
                        if (textChanged) {
                            val editRevision = syncBuffer.recordLocalEdit(proposed.text)
                            val revisionCallback = currentOnTextEdited
                            if (revisionCallback != null) {
                                revisionCallback(proposed.text, renderedLineCount, editRevision)
                            } else {
                                currentOnTextChanged(proposed.text, renderedLineCount)
                            }
                        }
                    },
                    textStyle = captionTextStyle,
                    cursorBrush = SolidColor(Color.White),
                    maxLines = maxLines,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        autoCorrectEnabled = true,
                        imeAction = ImeAction.Default,
                    ),
                    modifier = transformedModifier
                        .focusRequester(focusRequester)
                        .semantics { contentDescription = "Caption text" },
                    decorationBox = { innerTextField ->
                        Box(
                            contentAlignment = Alignment.Center,
                        ) {
                            innerTextField()
                        }
                    },
                )
            }
        } else {
            Box(
                modifier = transformedModifier.focusable(false),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = state.text,
                    style = captionTextStyle,
                    maxLines = maxLines,
                )
            }
        }
    }
}

/**
 * Renders [TextOverlayState] onto a transparent ARGB_8888 [Bitmap] matching the live on-screen
 * position, scale, rotation, typography, and drop shadow for photo/video compositing.
 * The preview ([widthPx] x [heightPx]) is centered vertically when [canvasHeightPx] is taller.
 * Returns `null` when [state] has no visible text or dimensions are invalid.
 */
fun renderTextToBitmap(
    state: TextOverlayState,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
    canvasHeightPx: Int = heightPx,
): Bitmap? {
    if (!state.hasText || heightPx <= 0 || !areEditorBitmapDimensionsValid(widthPx, canvasHeightPx)) return null
    val bitmap = Bitmap.createBitmap(widthPx, canvasHeightPx, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    canvas.translate(0f, (canvasHeightPx - heightPx) / 2f)
    renderTextOntoCanvas(
        canvas = canvas,
        state = state,
        widthPx = widthPx,
        heightPx = heightPx,
        referenceWidthDp = referenceWidthDp,
    )
    return bitmap
}

internal fun buildCaptionStaticLayout(
    state: TextOverlayState,
    widthPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
): StaticLayout {
    val safeRefWidth = if (referenceWidthDp.isFinite() && referenceWidthDp > 0f) {
        referenceWidthDp
    } else {
        DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    val pxPerDp = widthPx.toFloat() / safeRefWidth
    val clamped = state.clamped()

    val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = clamped.colorArgb.toInt()
        textSize = clamped.fontSizeSp * pxPerDp
        typeface = Typeface.create(Typeface.DEFAULT, 800, false)
        setShadowLayer(
            TextOverlayState.SHADOW_RADIUS_DP * pxPerDp,
            0f,
            0f,
            EditorColors.TEXT_SHADOW_BLACK.toInt(),
        )
    }

    val (minTextWidthPx, maxTextWidthPx) = captionTextWidthBoundsPx(widthPx, safeRefWidth)

    val fullLayout = StaticLayout.Builder
        .obtain(clamped.text, 0, clamped.text.length, textPaint, maxTextWidthPx)
        .setAlignment(Layout.Alignment.ALIGN_CENTER)
        .setIncludePad(EXPORT_TEXT_INCLUDE_FONT_PADDING)
        .apply {
            if (clamped.maxLines != Int.MAX_VALUE) {
                setMaxLines(clamped.maxLines)
            }
        }
        .build()

    // Android's StaticLayout.Builder.setMaxLines(N) without ellipsize still retains lines > N
    // in layout.lineCount and layout.height; truncate the rendered slice to line N's end so
    // exported captions never render hidden lines beyond maxLines.
    val visibleText = if (clamped.maxLines != Int.MAX_VALUE && fullLayout.lineCount > clamped.maxLines) {
        val endOffset = fullLayout.getLineEnd(clamped.maxLines - 1).coerceIn(0, clamped.text.length)
        clamped.text.substring(0, endOffset).removeSuffix("\n").removeSuffix("\r")
    } else {
        clamped.text
    }

    val layout = if (visibleText.length != clamped.text.length) {
        StaticLayout.Builder
            .obtain(visibleText, 0, visibleText.length, textPaint, maxTextWidthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(EXPORT_TEXT_INCLUDE_FONT_PADDING)
            .setMaxLines(clamped.maxLines)
            .build()
    } else {
        fullLayout
    }

    var maxLineWidth = 0f
    for (line in 0 until layout.lineCount) {
        maxLineWidth = maxOf(maxLineWidth, layout.getLineWidth(line))
    }
    val effectiveLayoutWidth = fitCaptionTextWidthPx(
        maxLineWidthPx = maxLineWidth,
        minTextWidthPx = minTextWidthPx,
        maxTextWidthPx = maxTextWidthPx,
    )

    return if (effectiveLayoutWidth < maxTextWidthPx) {
        val candidate = StaticLayout.Builder
            .obtain(visibleText, 0, visibleText.length, textPaint, effectiveLayoutWidth)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(EXPORT_TEXT_INCLUDE_FONT_PADDING)
            .apply {
                if (clamped.maxLines != Int.MAX_VALUE) {
                    setMaxLines(clamped.maxLines)
                }
            }
            .build()
        if (clamped.maxLines != Int.MAX_VALUE && candidate.lineCount > clamped.maxLines) {
            layout
        } else {
            candidate
        }
    } else {
        layout
    }
}

/**
 * Draws [TextOverlayState] directly onto [canvas] using Android [StaticLayout] so multi-line
 * centered captions, heavy typography, shadow, scale, and rotation match Compose 1:1.
 */
fun renderTextOntoCanvas(
    canvas: android.graphics.Canvas,
    state: TextOverlayState,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
) {
    if (!state.hasText || widthPx <= 0 || heightPx <= 0) return

    val clamped = state.clamped()
    val fittedLayout = buildCaptionStaticLayout(
        state = clamped,
        widthPx = widthPx,
        referenceWidthDp = referenceWidthDp,
    )

    val centerX = clamped.normalizedX * widthPx.toFloat()
    val centerY = clamped.normalizedY * heightPx.toFloat()

    canvas.save()
    canvas.translate(centerX, centerY)
    canvas.rotate(clamped.rotationDegrees)
    canvas.scale(clamped.scale, clamped.scale)
    canvas.translate(-fittedLayout.width * 0.5f, -fittedLayout.height * 0.5f)
    fittedLayout.draw(canvas)
    canvas.restore()
}

/**
 * Renders the isolated watermark layer (drawing ink + caption text + optional Messages song badge)
 * to a transparent ARGB_8888 [Bitmap] matching Apple's `CameraOverlayView.captureWatermarkImage()`
 * and `FlashEditor.snapshot()` (never including UI chrome, buttons, or recording progress bars).
 *
 * When [songBadgeText] is non-blank (Messages companion):
 * - [songAtBottom] = `false`: places `"♫  <song>"` `18dp` from top edge (photos).
 * - [songAtBottom] = `true`: places `"♫  <song>"` `18dp` from bottom edge (videos).
 */
fun renderWatermarkToBitmap(
    editState: CameraEditState,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float = DEFAULT_DRAWING_REFERENCE_WIDTH_DP,
    songBadgeText: String? = null,
    songAtBottom: Boolean = false,
): Bitmap? {
    val cleanSong = songBadgeText?.trim()?.takeIf { it.isNotEmpty() }
    if ((editState.isWatermarkClean && cleanSong == null) || !areEditorBitmapDimensionsValid(widthPx, heightPx)) {
        return null
    }

    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)

    renderDrawingOntoCanvas(
        canvas = canvas,
        state = editState.drawing,
        widthPx = widthPx,
        heightPx = heightPx,
        referenceWidthDp = referenceWidthDp,
    )
    renderTextOntoCanvas(
        canvas = canvas,
        state = editState.text,
        widthPx = widthPx,
        heightPx = heightPx,
        referenceWidthDp = referenceWidthDp,
    )
    if (cleanSong != null) {
        renderSongBadgeOntoCanvas(
            canvas = canvas,
            songText = if (cleanSong.startsWith("♫")) cleanSong else "♫  $cleanSong",
            widthPx = widthPx,
            heightPx = heightPx,
            referenceWidthDp = referenceWidthDp,
            atBottom = songAtBottom,
        )
    }
    return bitmap
}

/**
 * Composites a preview-aspect [watermark] onto a full-resolution [originalPhoto] using Apple's
 * exact width-matched, vertically centered placement (`PhotoCompositor.compositeWatermark`).
 */
fun compositeWatermarkOntoPhoto(
    originalPhoto: Bitmap,
    watermark: Bitmap,
): Bitmap {
    val output = Bitmap.createBitmap(
        originalPhoto.width,
        originalPhoto.height,
        Bitmap.Config.ARGB_8888,
    )
    val canvas = android.graphics.Canvas(output)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    canvas.drawBitmap(originalPhoto, 0f, 0f, paint)

    val placement = computePhotoWatermarkPlacement(
        photoWidth = originalPhoto.width,
        photoHeight = originalPhoto.height,
        watermarkWidth = watermark.width,
        watermarkHeight = watermark.height,
    )
    if (placement != null) {
        canvas.drawBitmap(
            watermark,
            null,
            RectF(placement.left, placement.top, placement.right, placement.bottom),
            paint,
        )
    }
    return output
}

private fun renderSongBadgeOntoCanvas(
    canvas: android.graphics.Canvas,
    songText: String,
    widthPx: Int,
    heightPx: Int,
    referenceWidthDp: Float,
    atBottom: Boolean,
) {
    val safeRefWidth = if (referenceWidthDp.isFinite() && referenceWidthDp > 0f) {
        referenceWidthDp
    } else {
        DEFAULT_DRAWING_REFERENCE_WIDTH_DP
    }
    val pxPerDp = widthPx.toFloat() / safeRefWidth
    val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = android.graphics.Color.WHITE
        textSize = SongBadgeMetrics.FONT_SIZE_SP * pxPerDp
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setShadowLayer(SongBadgeMetrics.SHADOW_RADIUS_DP * pxPerDp, 0f, 0f, android.graphics.Color.BLACK)
    }

    val maxWidthPx = (SongBadgeMetrics.maxTextWidthDp(safeRefWidth) * pxPerDp)
        .roundToInt()
        .coerceIn(1, widthPx)

    val layout = StaticLayout.Builder
        .obtain(songText, 0, songText.length, paint, maxWidthPx)
        .setAlignment(Layout.Alignment.ALIGN_CENTER)
        .setMaxLines(SongBadgeMetrics.MAX_LINES)
        .setEllipsize(TextUtils.TruncateAt.END)
        .setIncludePad(EXPORT_TEXT_INCLUDE_FONT_PADDING)
        .build()

    val marginY = SongBadgeMetrics.EDGE_INSET_DP * pxPerDp
    val left = (widthPx - layout.width) * 0.5f
    val top = SongBadgeMetrics.topYPx(
        canvasHeightPx = heightPx.toFloat(),
        labelHeightPx = layout.height.toFloat(),
        edgeInsetPx = marginY,
        atBottom = atBottom,
    )

    canvas.save()
    canvas.translate(left, top)
    layout.draw(canvas)
    canvas.restore()
}
