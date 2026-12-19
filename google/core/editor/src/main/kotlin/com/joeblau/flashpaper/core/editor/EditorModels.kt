package com.joeblau.flashpaper.core.editor

import androidx.compose.runtime.Immutable
import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.SensorSetting
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exact 1:1 color constants mirroring Apple Flashpaper camera editor & sensor tints.
 */
object EditorColors {
    // CameraEditorTool active camera tints (CameraEditorBar.swift)
    const val TOOL_TEXT_PINK: Long = 0xFFFF2EA3L // UIColor(red: 1, green: 0.18, blue: 0.64, alpha: 1)
    const val TOOL_MUSIC_RED: Long = 0xFFFF3B30L // .systemRed
    const val TOOL_DRAW_ORANGE: Long = 0xFFFF9500L // .systemOrange

    // Per-group sensor active tints (GroupSensorControls.swift)
    const val SENSOR_MOTION_YELLOW: Long = 0xFFFFD60AL
    const val SENSOR_WEATHER_GREEN: Long = 0xFF30D158L
    const val SENSOR_LOCATION_MINT: Long = 0xFF63E6E2L
    const val SENSOR_LOCK_PURPLE: Long = 0xFFBF5AF2L

    // Docked panel surfaces (CameraInputPanel / DrawingToolsView.swift)
    const val PANEL_BACKGROUND_DARK: Long = 0xFF1C1C1EL
    const val PANEL_SURFACE_ELEVATED: Long = 0xFF2C2C2EL
    const val PANEL_SEGMENT_SELECTED: Long = 0xFF3A3A3CL
    const val TEXT_SHADOW_BLACK: Long = 0xD9000000L // 0.85 alpha black
}

@Immutable
data class SwatchColor(
    val name: String,
    val argb: Long,
)

/**
 * Two rows of four ink colors in the same order as the iPhone drawing panel.
 */
object EditorSwatchColors {
    const val WHITE: Long = 0xFFFFFFFFL
    const val RED: Long = 0xFFFF3B30L
    const val ORANGE: Long = 0xFFFF9500L
    const val YELLOW: Long = 0xFFFFCC00L
    const val GREEN: Long = 0xFF34C759L
    const val BLACK: Long = 0xFF000000L
    const val BLUE: Long = 0xFF007AFFL
    const val PURPLE: Long = 0xFFAF52DEL

    val ALL: List<SwatchColor> = listOf(
        SwatchColor("White", WHITE),
        SwatchColor("Red", RED),
        SwatchColor("Orange", ORANGE),
        SwatchColor("Yellow", YELLOW),
        SwatchColor("Black", BLACK),
        SwatchColor("Green", GREEN),
        SwatchColor("Blue", BLUE),
        SwatchColor("Purple", PURPLE),
    )
}

/**
 * Resolution-independent canvas coordinate relative to the drawing viewport, with 5% edge overscan.
 * Preserves stroke alignment across keyboard resizes, compact/expanded transitions,
 * and full-resolution photo/video watermark compositing.
 */
@Immutable
data class NormalizedPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 1f,
    val timestampMs: Long = 0L,
)

enum class InkBrushTool(
    val label: String,
    val defaultAlpha: Float,
    val widthMultiplier: Float,
) {
    /** Exact Apple parity: PKInkingTool(.pen, color: color.withAlphaComponent(0.8), width: w). */
    PEN(label = "Pen", defaultAlpha = 0.80f, widthMultiplier = 1.0f),
    MARKER(label = "Marker", defaultAlpha = 0.92f, widthMultiplier = 1.35f),
    HIGHLIGHTER(label = "Highlighter", defaultAlpha = 0.38f, widthMultiplier = 2.1f),
    ERASER(label = "Eraser", defaultAlpha = 1.0f, widthMultiplier = 1.6f),
}

@Immutable
data class InkStroke(
    val points: List<NormalizedPoint>,
    val colorArgb: Long,
    val widthDp: Float,
    val tool: InkBrushTool = InkBrushTool.PEN,
    val alpha: Float = tool.defaultAlpha,
) {
    val isValid: Boolean
        get() = points.isNotEmpty() &&
            widthDp > 0f && widthDp.isFinite() &&
            alpha > 0f && alpha <= 1f && alpha.isFinite() &&
            points.all { point ->
                point.x.isFinite() && point.y.isFinite() &&
                    point.x in MIN_NORMALIZED_COORDINATE..MAX_NORMALIZED_COORDINATE &&
                    point.y in MIN_NORMALIZED_COORDINATE..MAX_NORMALIZED_COORDINATE &&
                    point.pressure.isFinite() && point.pressure > 0f
            }

    companion object {
        const val MIN_NORMALIZED_COORDINATE: Float = -0.05f
        const val MAX_NORMALIZED_COORDINATE: Float = 1.05f
    }
}

/**
 * Pure immutable drawing state with undo/redo stacks and persistent brush configuration
 * matching Apple's retained DrawingToolsView across mode switches and clears.
 */
@Immutable
data class DrawingState(
    val strokes: List<InkStroke> = emptyList(),
    val redoStack: List<InkStroke> = emptyList(),
    val selectedTool: InkBrushTool = InkBrushTool.PEN,
    val selectedColorArgb: Long = EditorSwatchColors.WHITE,
    val strokeWidthDp: Float = DEFAULT_STROKE_WIDTH_DP,
) {
    /**
     * True when no stroke could leave visible ink: invalid strokes and eraser strokes never count.
     *
     * Known approximation: a pen stroke that a later eraser stroke fully covers still counts as ink.
     * Strokes are stored as normalized points with widths relative to the canvas width, so whether an
     * eraser covers a pen stroke depends on the canvas aspect ratio at render time (which changes,
     * for example, between the compact and expanded Messages preview) and is not knowable here.
     * Erring towards "not empty" never hides or drops ink that is actually visible.
     */
    val isEmpty: Boolean
        get() = strokes.none { it.isValid && it.tool != InkBrushTool.ERASER }

    val canUndo: Boolean
        get() = strokes.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun addStroke(stroke: InkStroke): DrawingState {
        if (!stroke.isValid) return this
        return copy(
            strokes = strokes + stroke,
            redoStack = emptyList(),
        )
    }

    fun undo(): DrawingState {
        if (strokes.isEmpty()) return this
        return copy(
            strokes = strokes.dropLast(1),
            redoStack = redoStack + strokes.last(),
        )
    }

    fun redo(): DrawingState {
        if (redoStack.isEmpty()) return this
        return copy(
            strokes = strokes + redoStack.last(),
            redoStack = redoStack.dropLast(1),
        )
    }

    /** Clears ink & undo history while preserving the user's selected pen tool, color, and width. */
    fun clear(): DrawingState = copy(
        strokes = emptyList(),
        redoStack = emptyList(),
    )

    fun selectTool(tool: InkBrushTool): DrawingState = copy(selectedTool = tool)

    fun selectColor(colorArgb: Long): DrawingState {
        val nextTool = if (selectedTool == InkBrushTool.ERASER) InkBrushTool.PEN else selectedTool
        return copy(
            selectedTool = nextTool,
            selectedColorArgb = colorArgb,
        )
    }

    fun selectWidth(widthDp: Float): DrawingState {
        val safeWidth = if (widthDp.isFinite()) {
            widthDp.coerceIn(MIN_STROKE_WIDTH_DP, MAX_STROKE_WIDTH_DP)
        } else {
            strokeWidthDp
        }
        return copy(strokeWidthDp = safeWidth)
    }

    companion object {
        /** Exact 5 widths from Apple DrawingToolsView.swift: [1, 6, 12, 18, 25] pt. */
        val STROKE_WIDTHS_DP: List<Float> = listOf(1f, 6f, 12f, 18f, 25f)
        const val DEFAULT_STROKE_WIDTH_INDEX: Int = 2
        const val DEFAULT_STROKE_WIDTH_DP: Float = 12f
        const val MIN_STROKE_WIDTH_DP: Float = 1f
        const val MAX_STROKE_WIDTH_DP: Float = 36f

        /** Exact Apple dot diameter formula: max(4, width) -> [4, 6, 12, 18, 25]. */
        fun dotDiameterDp(widthDp: Float): Float = maxOf(4f, widthDp)
    }
}

/**
 * Pure immutable caption overlay state matching Apple TextOverlayView.swift & FlashEditor.swift.
 * Main camera uses 44sp heavy white text; Messages companion overrides fontSizeSp = 36f.
 */
@Immutable
data class TextOverlayState(
    val text: String = "",
    val normalizedX: Float = DEFAULT_NORMALIZED_X,
    val normalizedY: Float = DEFAULT_NORMALIZED_Y,
    val scale: Float = 1f,
    val rotationDegrees: Float = 0f,
    val colorArgb: Long = EditorSwatchColors.WHITE,
    val fontSizeSp: Float = CAMERA_FONT_SIZE_SP,
) {
    val hasText: Boolean
        get() = text.trim().isNotEmpty()

    fun withText(newText: String): TextOverlayState = copy(text = newText)

    fun withTransform(
        deltaNormalizedX: Float = 0f,
        deltaNormalizedY: Float = 0f,
        scaleFactor: Float = 1f,
        rotationDeltaDegrees: Float = 0f,
    ): TextOverlayState {
        val safeDx = if (deltaNormalizedX.isFinite()) deltaNormalizedX else 0f
        val safeDy = if (deltaNormalizedY.isFinite()) deltaNormalizedY else 0f
        val safeScaleFactor = if (scaleFactor.isFinite() && scaleFactor > 0f) scaleFactor else 1f
        val safeRotationDelta = if (rotationDeltaDegrees.isFinite()) rotationDeltaDegrees else 0f

        return copy(
            normalizedX = (normalizedX + safeDx).coerceIn(MIN_NORMALIZED_X, MAX_NORMALIZED_X),
            normalizedY = (normalizedY + safeDy).coerceIn(MIN_NORMALIZED_Y, MAX_NORMALIZED_Y),
            scale = (scale * safeScaleFactor).coerceIn(MIN_SCALE, MAX_SCALE),
            rotationDegrees = normalizeRotationDegrees(rotationDegrees + safeRotationDelta),
        )
    }

    fun clamped(): TextOverlayState = copy(
        normalizedX = if (normalizedX.isFinite()) {
            normalizedX.coerceIn(MIN_NORMALIZED_X, MAX_NORMALIZED_X)
        } else {
            DEFAULT_NORMALIZED_X
        },
        normalizedY = if (normalizedY.isFinite()) {
            normalizedY.coerceIn(MIN_NORMALIZED_Y, MAX_NORMALIZED_Y)
        } else {
            DEFAULT_NORMALIZED_Y
        },
        scale = if (scale.isFinite()) scale.coerceIn(MIN_SCALE, MAX_SCALE) else 1f,
        rotationDegrees = if (rotationDegrees.isFinite()) normalizeRotationDegrees(rotationDegrees) else 0f,
        fontSizeSp = if (fontSizeSp.isFinite()) fontSizeSp.coerceIn(MIN_FONT_SIZE_SP, MAX_FONT_SIZE_SP) else CAMERA_FONT_SIZE_SP,
    )

    /** Resets text and transform back to centered identity while preserving fontSizeSp & colorArgb. */
    fun cleared(): TextOverlayState = copy(
        text = "",
        normalizedX = DEFAULT_NORMALIZED_X,
        normalizedY = DEFAULT_NORMALIZED_Y,
        scale = 1f,
        rotationDegrees = 0f,
    )

    companion object {
        const val CAMERA_FONT_SIZE_SP: Float = 44f
        const val MESSAGES_FONT_SIZE_SP: Float = 36f
        const val MIN_FONT_SIZE_SP: Float = 14f
        const val MAX_FONT_SIZE_SP: Float = 96f

        const val DEFAULT_NORMALIZED_X: Float = 0.5f
        const val DEFAULT_NORMALIZED_Y: Float = 0.5f
        const val MIN_NORMALIZED_X: Float = 0.05f
        const val MAX_NORMALIZED_X: Float = 0.95f
        const val MIN_NORMALIZED_Y: Float = 0.08f
        const val MAX_NORMALIZED_Y: Float = 0.92f

        const val MIN_SCALE: Float = 0.4f
        const val MAX_SCALE: Float = 4.0f

        const val DEFAULT_EMPTY_BOX_WIDTH_DP: Float = 320f
        const val MIN_BOX_WIDTH_DP: Float = 120f
        const val MIN_BOX_HEIGHT_DP: Float = 60f
        const val SHADOW_RADIUS_DP: Float = 3f
        const val SHADOW_OPACITY: Float = 0.85f

        /** Normalizes any angle in degrees to (-180f, 180f]. */
        fun normalizeRotationDegrees(degrees: Float): Float {
            if (!degrees.isFinite()) return 0f
            var normalized = degrees % 360f
            if (normalized <= -180f) normalized += 360f
            if (normalized > 180f) normalized -= 360f
            return if (normalized == 0f) 0f else normalized
        }

        /** Mirrors CameraOverlayView.layoutSubviews initial width before text entry. */
        fun emptyBoxWidthDp(overlayWidthDp: Float): Float =
            if (overlayWidthDp > 0f) maxOf(MIN_BOX_WIDTH_DP, overlayWidthDp - 32f) else DEFAULT_EMPTY_BOX_WIDTH_DP

        /** Mirrors CameraOverlayView.textViewDidChange maxWidth formula. */
        fun maxBoxWidthDp(overlayWidthDp: Float): Float =
            maxOf(160f, overlayWidthDp - 32f)

        /** Mirrors CameraOverlayView.textViewDidChange dynamic sizing formula. */
        fun fitBoxSizeDp(
            overlayWidthDp: Float,
            measuredTextWidthDp: Float,
            measuredTextHeightDp: Float,
        ): Pair<Float, Float> {
            val maxW = maxBoxWidthDp(overlayWidthDp)
            val fittedW = maxOf(MIN_BOX_WIDTH_DP, minOf(maxW, measuredTextWidthDp.coerceAtLeast(0f) + 16f))
            val fittedH = maxOf(MIN_BOX_HEIGHT_DP, measuredTextHeightDp.coerceAtLeast(0f) + 8f)
            return fittedW to fittedH
        }
    }
}

/**
 * Snapshot of drawing + caption retained privately in memory for a group whose Lock setting is enabled.
 */
@Immutable
data class RetainedEditsSnapshot(
    val drawing: DrawingState,
    val text: TextOverlayState,
)

@Immutable
data class CapturePreparationResult(
    val updatedState: CameraEditState,
    val hasWatermark: Boolean,
)

/**
 * Unified editor state shared by both :feature:camera and :feature:messages.
 * Models active tool mode, drawing ink, caption text, Music Sync badge state, and
 * group-private locked edit retention (1:1 Apple CameraOverlayView.swift parity).
 */
@Immutable
data class CameraEditState(
    val activeTool: CameraEditorTool = CameraEditorTool.NONE,
    val drawing: DrawingState = DrawingState(),
    val text: TextOverlayState = TextOverlayState(),
    val musicSyncEnabled: Boolean = false,
    val lockedByGroupId: Map<String, RetainedEditsSnapshot> = emptyMap(),
    val displayedLockedGroupId: String? = null,
    val captionResetRevision: Int = 0,
) {
    val isEditing: Boolean
        get() = activeTool != CameraEditorTool.NONE

    val isWatermarkClean: Boolean
        get() = drawing.isEmpty && !text.hasText

    val hasWatermark: Boolean
        get() = !isWatermarkClean

    /** Matches Apple CameraOverlayView.updateOverlay(): Clear appears while editing non-empty ink/text. */
    val showClearButton: Boolean
        get() = isEditing && !isWatermarkClean

    /** Matches Apple CameraOverlayView.updateEditorButtons(). */
    fun isToolActiveBadge(tool: CameraEditorTool): Boolean = when (tool) {
        CameraEditorTool.DRAW -> !drawing.isEmpty
        CameraEditorTool.MUSIC -> musicSyncEnabled
        CameraEditorTool.TEXT -> text.hasText
        CameraEditorTool.NONE -> false
    }

    fun openTool(tool: CameraEditorTool): CameraEditState = copy(activeTool = tool)

    fun finishEditing(): CameraEditState = copy(activeTool = CameraEditorTool.NONE)

    fun withMusicSync(enabled: Boolean): CameraEditState = copy(musicSyncEnabled = enabled)

    fun updateDrawing(transform: (DrawingState) -> DrawingState): CameraEditState =
        copy(drawing = transform(drawing))

    fun updateText(transform: (TextOverlayState) -> TextOverlayState): CameraEditState =
        copy(text = transform(text))

    /**
     * Clears drawing and text (plus any currently displayed locked entry) while PRESERVING
     * Music Sync state and the active editor tool (verified by Apple drawingEditor & attachmentColors tests).
     */
    fun clearEdits(): CameraEditState {
        val nextLocked = if (displayedLockedGroupId != null) {
            lockedByGroupId - displayedLockedGroupId
        } else {
            lockedByGroupId
        }
        return copy(
            drawing = drawing.clear(),
            text = text.cleared(),
            lockedByGroupId = nextLocked,
            displayedLockedGroupId = null,
            captionResetRevision = captionResetRevision + 1,
        )
    }

    /** Full reset for Messages companion draft clear / conversation switch (FlashEditor.reset()). */
    fun resetAllForMessages(): CameraEditState = copy(
        activeTool = CameraEditorTool.NONE,
        drawing = drawing.clear(),
        text = text.cleared(),
        musicSyncEnabled = false,
        lockedByGroupId = emptyMap(),
        displayedLockedGroupId = null,
        captionResetRevision = captionResetRevision + 1,
    )

    /**
     * Exact 1:1 port of Apple CameraOverlayView.prepareCapture(for:).
     * Keeps retained text and ink strictly private to the group that locked them:
     * - Switching from locked group A to group B clears A's untouched edits so B never receives them.
     * - Capturing for locked group A while clean restores A's retained edits.
     * - Capturing for locked group A with active edits updates A's retained snapshot.
     */
    fun prepareCapture(
        groupId: String?,
        keepsEditsForGroup: Boolean,
    ): CapturePreparationResult {
        var currentDrawing = drawing
        var currentText = text
        val updatedLocked = lockedByGroupId.toMutableMap()
        var nextDisplayed: String? = null

        val owner = displayedLockedGroupId
        if (owner != null && owner != groupId) {
            val previous = updatedLocked[owner]
            if (previous != null &&
                previous.drawing.strokes == currentDrawing.strokes &&
                previous.text == currentText
            ) {
                currentDrawing = currentDrawing.clear()
                currentText = currentText.cleared()
            }
        }

        if (groupId != null && keepsEditsForGroup) {
            val cleanNow = currentDrawing.isEmpty && !currentText.hasText
            if (cleanNow) {
                val saved = updatedLocked[groupId]
                if (saved != null) {
                    // Restore strokes while keeping the user's current pen tool/color/width intact.
                    currentDrawing = currentDrawing.copy(
                        strokes = saved.drawing.strokes,
                        redoStack = emptyList(),
                    )
                    currentText = saved.text
                }
            }
            val stillHasEdits = !currentDrawing.isEmpty || currentText.hasText
            if (stillHasEdits) {
                updatedLocked[groupId] = RetainedEditsSnapshot(
                    drawing = currentDrawing.copy(redoStack = emptyList()),
                    text = currentText,
                )
                nextDisplayed = groupId
            }
        }

        val updatedState = copy(
            drawing = currentDrawing,
            text = currentText,
            lockedByGroupId = updatedLocked,
            displayedLockedGroupId = nextDisplayed,
            captionResetRevision = if (currentText != text) captionResetRevision + 1 else captionResetRevision,
        )
        return CapturePreparationResult(
            updatedState = updatedState,
            hasWatermark = updatedState.hasWatermark,
        )
    }

    /**
     * Called immediately after capture dispatch when the target group does not keep edits.
     * Preserves other groups' locked snapshots and preserves Music Sync state.
     */
    fun consumePostCapture(keepsEditsForGroup: Boolean): CameraEditState {
        if (keepsEditsForGroup) return this
        return copy(
            drawing = drawing.clear(),
            text = text.cleared(),
            displayedLockedGroupId = null,
            captionResetRevision = captionResetRevision + 1,
        )
    }

    /** Mirrors CameraOverlayView sensors.onUnlock callback. */
    fun unlockGroup(groupId: String): CameraEditState {
        val nextLocked = lockedByGroupId - groupId
        return if (displayedLockedGroupId == groupId) {
            copy(
                drawing = drawing.clear(),
                text = text.cleared(),
                lockedByGroupId = nextLocked,
                displayedLockedGroupId = null,
                captionResetRevision = captionResetRevision + 1,
            )
        } else {
            copy(lockedByGroupId = nextLocked)
        }
    }

    /** Mirrors CameraOverlayView sensors.onTargetsChanged callback when groups are added/removed. */
    fun retainOnlyGroups(activeGroupIds: Set<String>): CameraEditState {
        val filtered = lockedByGroupId.filterKeys { it in activeGroupIds }
        val displayedStillValid = displayedLockedGroupId != null && displayedLockedGroupId in activeGroupIds
        return if (displayedLockedGroupId != null && !displayedStillValid) {
            copy(
                drawing = drawing.clear(),
                text = text.cleared(),
                lockedByGroupId = filtered,
                displayedLockedGroupId = null,
                captionResetRevision = captionResetRevision + 1,
            )
        } else {
            copy(lockedByGroupId = filtered)
        }
    }
}

/**
 * Exact 1:1 layout and panel-height metrics mirroring CameraEditorBar.swift,
 * DrawingToolsView.swift, CameraOverlayView.swift, and UIButton+Extension.swift.
 */
object CameraEditorPanelMetrics {
    const val LARGE_WIDTH_THRESHOLD_DP: Float = 414f
    const val LARGE_PORTRAIT_HEIGHT_DP: Float = 347f
    const val COMPACT_PORTRAIT_HEIGHT_DP: Float = 328f

    const val PANEL_CORNER_RADIUS_DP: Float = 34f
    const val PANEL_CONTENT_MAX_WIDTH_DP: Float = 420f
    const val PANEL_HORIZONTAL_INSET_DP: Float = 20f

    const val EDITOR_BAR_HEIGHT_DP: Float = 44f
    const val EDITOR_BAR_MAX_WIDTH_DP: Float = 460f
    const val EDITOR_BAR_HORIZONTAL_MARGIN_DP: Float = 16f
    const val EDITOR_BAR_BOTTOM_GAP_DP: Float = 10f
    const val EDITOR_BAR_ITEM_SPACING_DP: Float = 16f

    const val FLOATING_BUTTON_TAP_TARGET_DP: Float = 48f
    const val FLOATING_BUTTON_GLASS_DISC_DP: Float = 40f
    const val FLOATING_BUTTON_EDGE_PADDING_DP: Float = 12f
    const val FLOATING_BUTTON_SPACING_DP: Float = 16f

    /**
     * Exact port of CameraEditorBar.panelHeight(in:measuredKeyboard:).
     *
     * 1. If a valid [measuredImeHeightDp] (> 0) is provided and its viewport measurements match
     *    the current viewport within 1dp, returns [measuredImeHeightDp].
     * 2. Otherwise seeds portrait height: 347dp for width >= 414dp, else 328dp.
     * 3. Caps fallback height at 50% of [viewportHeightDp] (rounded to nearest integer dp).
     */
    fun panelHeightDp(
        viewportWidthDp: Float,
        viewportHeightDp: Float,
        measuredImeHeightDp: Float? = null,
        measuredImeWidthDp: Float? = null,
        measuredImeViewportHeightDp: Float? = null,
    ): Float {
        if (measuredImeHeightDp != null && measuredImeHeightDp.isFinite() && measuredImeHeightDp > 0f) {
            val widthMatches = measuredImeWidthDp == null ||
                (measuredImeWidthDp.isFinite() && abs(measuredImeWidthDp - viewportWidthDp) < 1f)
            val heightMatches = measuredImeViewportHeightDp == null ||
                (measuredImeViewportHeightDp.isFinite() && abs(measuredImeViewportHeightDp - viewportHeightDp) < 1f)
            if (widthMatches && heightMatches) {
                return measuredImeHeightDp
            }
        }
        val portraitHeight = if (viewportWidthDp >= LARGE_WIDTH_THRESHOLD_DP) {
            LARGE_PORTRAIT_HEIGHT_DP
        } else {
            COMPACT_PORTRAIT_HEIGHT_DP
        }
        val safeHeight = if (viewportHeightDp.isFinite()) viewportHeightDp.coerceAtLeast(0f) else 0f
        val maxHalfViewport = (safeHeight * 0.5f).roundToInt().toFloat()
        return minOf(portraitHeight, maxHalfViewport)
    }

    fun usableKeyboardWidthDp(
        viewportWidthDp: Float,
        imeLeftDp: Float,
        imeRightDp: Float,
    ): Float? {
        if (!viewportWidthDp.isFinite() || !imeLeftDp.isFinite() || !imeRightDp.isFinite()) return null
        return (viewportWidthDp - imeLeftDp.coerceAtLeast(0f) - imeRightDp.coerceAtLeast(0f))
            .coerceAtLeast(0f)
    }

    /**
     * Exact port of CameraOverlayView keyboardWillChangeFrame filter:
     * accepts a keyboard height measurement only when docked full-width and taller than bottom inset.
     */
    fun shouldAcceptKeyboardMeasurement(
        viewportWidthDp: Float,
        imeWidthDp: Float,
        imeHeightDp: Float,
        bottomInsetDp: Float,
    ): Boolean {
        if (!viewportWidthDp.isFinite() || !imeWidthDp.isFinite() ||
            !imeHeightDp.isFinite() || !bottomInsetDp.isFinite()
        ) {
            return false
        }
        return imeHeightDp > bottomInsetDp && imeWidthDp >= viewportWidthDp - 1f
    }
}

@Immutable
data class CameraEditorToolSpec(
    val tool: CameraEditorTool,
    val label: String,
    val activeColorArgb: Long,
)

/**
 * Canonical tool ordering and visual metadata matching Apple CameraEditorTool.
 * - Camera and bar order (left-to-right): [DRAW, MUSIC, TEXT]
 * - Messages overlay (top-to-bottom): [TEXT, MUSIC, DRAW]
 */
object CameraEditorToolOrdering {
    const val DEFAULT_MUSIC_LABEL: String = "Music Sync"
    const val MESSAGES_MUSIC_LABEL: String = "Music"

    fun barTools(musicLabel: String = DEFAULT_MUSIC_LABEL): List<CameraEditorToolSpec> = listOf(
        CameraEditorToolSpec(
            tool = CameraEditorTool.DRAW,
            label = "Draw",
            activeColorArgb = EditorColors.TOOL_DRAW_ORANGE,
        ),
        CameraEditorToolSpec(
            tool = CameraEditorTool.MUSIC,
            label = musicLabel,
            activeColorArgb = EditorColors.TOOL_MUSIC_RED,
        ),
        CameraEditorToolSpec(
            tool = CameraEditorTool.TEXT,
            label = "Text",
            activeColorArgb = EditorColors.TOOL_TEXT_PINK,
        ),
    )

    fun overlayStackTools(musicLabel: String = DEFAULT_MUSIC_LABEL): List<CameraEditorToolSpec> =
        barTools(musicLabel).asReversed()

    fun sensorActiveColorArgb(setting: SensorSetting): Long = when (setting) {
        SensorSetting.MOTION -> EditorColors.SENSOR_MOTION_YELLOW
        SensorSetting.WEATHER -> EditorColors.SENSOR_WEATHER_GREEN
        SensorSetting.LOCATION -> EditorColors.SENSOR_LOCATION_MINT
        SensorSetting.LOCK -> EditorColors.SENSOR_LOCK_PURPLE
    }
}

const val MAX_EDITOR_BITMAP_DIMENSION_PX: Int = 4096
const val MAX_EDITOR_BITMAP_PIXEL_COUNT: Long = 16_777_216L

fun areEditorBitmapDimensionsValid(widthPx: Int, heightPx: Int): Boolean =
    widthPx > 0 && heightPx > 0 &&
        widthPx <= MAX_EDITOR_BITMAP_DIMENSION_PX && heightPx <= MAX_EDITOR_BITMAP_DIMENSION_PX &&
        widthPx.toLong() * heightPx.toLong() <= MAX_EDITOR_BITMAP_PIXEL_COUNT

object SongBadgeMetrics {
    const val EDGE_INSET_DP: Float = 18f
    const val HORIZONTAL_MARGIN_TOTAL_DP: Float = 136f
    const val FONT_SIZE_SP: Float = 16f
    const val MAX_LINES: Int = 2
    const val SHADOW_RADIUS_DP: Float = 3f

    fun maxTextWidthDp(viewportWidthDp: Float): Float =
        if (viewportWidthDp.isFinite()) {
            (viewportWidthDp - HORIZONTAL_MARGIN_TOTAL_DP).coerceAtLeast(1f)
        } else {
            1f
        }

    fun topYPx(
        canvasHeightPx: Float,
        labelHeightPx: Float,
        edgeInsetPx: Float,
        atBottom: Boolean,
    ): Float = if (atBottom) {
        (canvasHeightPx - edgeInsetPx - labelHeightPx).coerceAtLeast(0f)
    } else {
        edgeInsetPx.coerceIn(0f, (canvasHeightPx - labelHeightPx).coerceAtLeast(0f))
    }
}

/**
 * Exact target rectangle for compositing a preview-aspect watermark onto a full-resolution photo.
 */
@Immutable
data class WatermarkPlacement(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/**
 * Exact 1:1 port of Apple PhotoCompositor.compositeWatermark placement math:
 * scales the watermark to match [photoWidth] and centers it vertically on [photoHeight].
 */
fun computePhotoWatermarkPlacement(
    photoWidth: Int,
    photoHeight: Int,
    watermarkWidth: Int,
    watermarkHeight: Int,
): WatermarkPlacement? {
    if (photoWidth <= 0 || photoHeight <= 0 || watermarkWidth <= 0 || watermarkHeight <= 0) {
        return null
    }
    val widthRatio = photoWidth.toFloat() / watermarkWidth.toFloat()
    val scaledHeight = watermarkHeight.toFloat() * widthRatio
    val yOffset = (photoHeight.toFloat() - scaledHeight) / 2f
    return WatermarkPlacement(
        left = 0f,
        top = yOffset,
        right = photoWidth.toFloat(),
        bottom = yOffset + scaledHeight,
    )
}
