package com.joeblau.flashpaper.core.editor

import com.joeblau.flashpaper.core.model.CameraEditorTool
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.SensorSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorStateAndMetricsTest {

    private fun sampleStroke(
        colorArgb: Long = EditorSwatchColors.RED,
        widthDp: Float = 12f,
        tool: InkBrushTool = InkBrushTool.PEN,
    ): InkStroke = InkStroke(
        points = listOf(
            NormalizedPoint(0.1f, 0.2f, pressure = 1f, timestampMs = 0L),
            NormalizedPoint(0.5f, 0.5f, pressure = 1f, timestampMs = 100L),
        ),
        colorArgb = colorArgb,
        widthDp = widthDp,
        tool = tool,
    )

    private fun sampleGroup(id: String, name: String): FlashGroup = FlashGroup(
        id = id,
        name = name,
        ownerUid = "owner-1",
        isOwned = true,
    )

    // --- DrawingState undo / redo / clear invariants ---

    @Test
    fun drawingStateDefaultsMatchAppleDrawingToolsView() {
        val state = DrawingState()
        assertTrue(state.isEmpty)
        assertFalse(state.canUndo)
        assertFalse(state.canRedo)
        assertEquals(InkBrushTool.PEN, state.selectedTool)
        assertEquals(EditorSwatchColors.WHITE, state.selectedColorArgb)
        assertEquals(12f, state.strokeWidthDp, 0.001f)
        assertEquals(listOf(1f, 6f, 12f, 18f, 25f), DrawingState.STROKE_WIDTHS_DP)
        assertEquals(12f, DrawingState.STROKE_WIDTHS_DP[DrawingState.DEFAULT_STROKE_WIDTH_INDEX], 0.001f)
        assertEquals(0.80f, InkBrushTool.PEN.defaultAlpha, 0.001f)
        assertEquals(
            listOf(4f, 6f, 12f, 18f, 25f),
            DrawingState.STROKE_WIDTHS_DP.map { DrawingState.dotDiameterDp(it) },
        )
    }

    @Test
    fun drawingStateUndoRedoAndNewStrokeClearsRedoStack() {
        val s1 = sampleStroke(colorArgb = EditorSwatchColors.RED)
        val s2 = sampleStroke(colorArgb = EditorSwatchColors.BLUE)
        val s3 = sampleStroke(colorArgb = EditorSwatchColors.GREEN)

        var state = DrawingState()
        assertEquals(state, state.undo())
        assertEquals(state, state.redo())

        state = state.addStroke(s1).addStroke(s2)
        assertEquals(listOf(s1, s2), state.strokes)
        assertTrue(state.canUndo)
        assertFalse(state.canRedo)

        state = state.undo()
        assertEquals(listOf(s1), state.strokes)
        assertEquals(listOf(s2), state.redoStack)
        assertTrue(state.canRedo)

        state = state.redo()
        assertEquals(listOf(s1, s2), state.strokes)
        assertFalse(state.canRedo)

        // Undo then draw a new stroke -> redo stack must be cleared
        state = state.undo().addStroke(s3)
        assertEquals(listOf(s1, s3), state.strokes)
        assertTrue(state.redoStack.isEmpty())
        assertFalse(state.canRedo)
    }

    @Test
    fun drawingStateIgnoresInvalidStrokesAndPreservesToolSettingsOnClear() {
        val emptyPointsStroke = InkStroke(emptyList(), EditorSwatchColors.WHITE, 12f)
        val zeroWidthStroke = InkStroke(listOf(NormalizedPoint(0.5f, 0.5f)), EditorSwatchColors.WHITE, 0f)
        val nanWidthStroke = InkStroke(listOf(NormalizedPoint(0.5f, 0.5f)), EditorSwatchColors.WHITE, Float.NaN)

        var state = DrawingState()
            .selectTool(InkBrushTool.HIGHLIGHTER)
            .selectColor(EditorSwatchColors.PURPLE)
            .selectWidth(25f)
            .addStroke(emptyPointsStroke)
            .addStroke(zeroWidthStroke)
            .addStroke(nanWidthStroke)

        assertTrue(state.isEmpty)

        state = state.addStroke(sampleStroke()).undo()
        assertTrue(state.canRedo)

        val cleared = state.clear()
        assertTrue(cleared.isEmpty)
        assertTrue(cleared.redoStack.isEmpty())
        assertEquals(InkBrushTool.HIGHLIGHTER, cleared.selectedTool)
        assertEquals(EditorSwatchColors.PURPLE, cleared.selectedColorArgb)
        assertEquals(25f, cleared.strokeWidthDp, 0.001f)
    }

    @Test
    fun selectingColorWhileErasingSwitchesBackToPenAndWidthClamps() {
        val state = DrawingState()
            .selectTool(InkBrushTool.ERASER)
            .selectColor(EditorSwatchColors.ORANGE)
            .selectWidth(500f)
        assertEquals(InkBrushTool.PEN, state.selectedTool)
        assertEquals(EditorSwatchColors.ORANGE, state.selectedColorArgb)
        assertEquals(DrawingState.MAX_STROKE_WIDTH_DP, state.strokeWidthDp, 0.001f)

        val minClamped = state.selectWidth(-10f)
        assertEquals(DrawingState.MIN_STROKE_WIDTH_DP, minClamped.strokeWidthDp, 0.001f)

        val nanIgnored = minClamped.selectWidth(Float.NaN)
        assertEquals(DrawingState.MIN_STROKE_WIDTH_DP, nanIgnored.strokeWidthDp, 0.001f)
    }

    // --- TextOverlayState transform clamping & auto-sizing ---

    @Test
    fun textOverlayStateFontSizesAndWhitespaceHandling() {
        val cameraText = TextOverlayState()
        assertEquals(44f, cameraText.fontSizeSp, 0.001f)
        assertFalse(cameraText.hasText)
        assertFalse(cameraText.withText("   \n\t  ").hasText)
        assertTrue(cameraText.withText("Hello").hasText)

        val messagesText = TextOverlayState(fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP)
        assertEquals(36f, messagesText.fontSizeSp, 0.001f)
    }

    @Test
    fun textOverlayStateClampsPositionScaleRotationAndHandlesNonFiniteInputs() {
        val state = TextOverlayState(text = "Flash")
            .withTransform(
                deltaNormalizedX = 5f,
                deltaNormalizedY = -5f,
                scaleFactor = 100f,
                rotationDeltaDegrees = 270f,
            )

        assertEquals(TextOverlayState.MAX_NORMALIZED_X, state.normalizedX, 0.0001f)
        assertEquals(TextOverlayState.MIN_NORMALIZED_Y, state.normalizedY, 0.0001f)
        assertEquals(TextOverlayState.MAX_SCALE, state.scale, 0.0001f)
        assertEquals(-90f, state.rotationDegrees, 0.0001f)

        val shrunk = state.withTransform(
            deltaNormalizedX = -10f,
            deltaNormalizedY = 10f,
            scaleFactor = 0.001f,
            rotationDeltaDegrees = -180f,
        )
        assertEquals(TextOverlayState.MIN_NORMALIZED_X, shrunk.normalizedX, 0.0001f)
        assertEquals(TextOverlayState.MAX_NORMALIZED_Y, shrunk.normalizedY, 0.0001f)
        assertEquals(TextOverlayState.MIN_SCALE, shrunk.scale, 0.0001f)
        assertEquals(90f, shrunk.rotationDegrees, 0.0001f)

        // NaN / Infinity / zero scale must not corrupt state
        val safe = shrunk.withTransform(
            deltaNormalizedX = Float.NaN,
            deltaNormalizedY = Float.POSITIVE_INFINITY,
            scaleFactor = 0f,
            rotationDeltaDegrees = Float.NEGATIVE_INFINITY,
        )
        assertEquals(shrunk, safe)

        // Boundary angle normalization (-180 wraps to +180)
        assertEquals(180f, TextOverlayState.normalizeRotationDegrees(-180f), 0.0001f)
        assertEquals(180f, TextOverlayState.normalizeRotationDegrees(180f), 0.0001f)
        assertEquals(0f, TextOverlayState.normalizeRotationDegrees(360f), 0.0001f)
    }

    @Test
    fun textOverlayClearedResetsTransformButPreservesMessagesFontSize() {
        val edited = TextOverlayState(
            text = "Draft",
            normalizedX = 0.8f,
            normalizedY = 0.2f,
            scale = 2.4f,
            rotationDegrees = 45f,
            colorArgb = EditorSwatchColors.YELLOW,
            fontSizeSp = TextOverlayState.MESSAGES_FONT_SIZE_SP,
        )
        val cleared = edited.cleared()
        assertEquals("", cleared.text)
        assertFalse(cleared.hasText)
        assertEquals(0.5f, cleared.normalizedX, 0.0001f)
        assertEquals(0.5f, cleared.normalizedY, 0.0001f)
        assertEquals(1f, cleared.scale, 0.0001f)
        assertEquals(0f, cleared.rotationDegrees, 0.0001f)
        assertEquals(36f, cleared.fontSizeSp, 0.0001f)
        assertEquals(EditorSwatchColors.YELLOW, cleared.colorArgb)
    }

    @Test
    fun textOverlayDynamicAutoSizingMatchesAppleFormulas() {
        assertEquals(320f, TextOverlayState.emptyBoxWidthDp(0f), 0.001f)
        assertEquals(358f, TextOverlayState.emptyBoxWidthDp(390f), 0.001f)
        assertEquals(120f, TextOverlayState.emptyBoxWidthDp(100f), 0.001f)

        val (shortW, shortH) = TextOverlayState.fitBoxSizeDp(
            overlayWidthDp = 390f,
            measuredTextWidthDp = 40f,
            measuredTextHeightDp = 30f,
        )
        assertEquals(120f, shortW, 0.001f)
        assertEquals(60f, shortH, 0.001f)

        val (wideW, tallH) = TextOverlayState.fitBoxSizeDp(
            overlayWidthDp = 390f,
            measuredTextWidthDp = 500f,
            measuredTextHeightDp = 120f,
        )
        assertEquals(358f, wideW, 0.001f)
        assertEquals(128f, tallH, 0.001f)
    }

    // --- CameraEditorPanelMetrics exact Apple panel heights ---

    @Test
    fun panelHeightMatchesExactAppleFormulaAndHalfViewportCap() {
        // Large portrait width >= 414dp -> 347dp
        assertEquals(347f, CameraEditorPanelMetrics.panelHeightDp(420f, 912f, null), 0.001f)
        assertEquals(347f, CameraEditorPanelMetrics.panelHeightDp(414f, 896f, null), 0.001f)

        // Compact portrait width < 414dp -> 328dp
        assertEquals(328f, CameraEditorPanelMetrics.panelHeightDp(402f, 874f, null), 0.001f)
        assertEquals(328f, CameraEditorPanelMetrics.panelHeightDp(375f, 812f, null), 0.001f)
        assertEquals(328f, CameraEditorPanelMetrics.panelHeightDp(413.9f, 874f, null), 0.001f)

        // 50% viewport height cap (landscape / compact split screen)
        assertEquals(250f, CameraEditorPanelMetrics.panelHeightDp(420f, 500f, null), 0.001f)
        assertEquals(200f, CameraEditorPanelMetrics.panelHeightDp(375f, 400f, null), 0.001f)
        assertEquals(301f, CameraEditorPanelMetrics.panelHeightDp(420f, 601f, null), 0.001f)
    }

    @Test
    fun panelHeightPrioritizesMatchingMeasuredImeAndRejectsStaleWidth() {
        // Matching viewport width -> returns exact measured IME height
        assertEquals(
            368f,
            CameraEditorPanelMetrics.panelHeightDp(
                viewportWidthDp = 420f,
                viewportHeightDp = 912f,
                measuredImeHeightDp = 368f,
                measuredImeWidthDp = 420f,
            ),
            0.001f,
        )

        // Width omitted -> accepts measured IME height directly
        assertEquals(
            312f,
            CameraEditorPanelMetrics.panelHeightDp(
                viewportWidthDp = 402f,
                viewportHeightDp = 874f,
                measuredImeHeightDp = 312f,
            ),
            0.001f,
        )

        // Stale measured width from another viewport width -> falls back to 328dp (Apple editorModeHeight test!)
        assertEquals(
            328f,
            CameraEditorPanelMetrics.panelHeightDp(
                viewportWidthDp = 402f,
                viewportHeightDp = 874f,
                measuredImeHeightDp = 368f,
                measuredImeWidthDp = 420f,
            ),
            0.001f,
        )

        // Invalid measured IME heights safely fall back
        assertEquals(347f, CameraEditorPanelMetrics.panelHeightDp(420f, 912f, 0f), 0.001f)
        assertEquals(347f, CameraEditorPanelMetrics.panelHeightDp(420f, 912f, -20f), 0.001f)
        assertEquals(347f, CameraEditorPanelMetrics.panelHeightDp(420f, 912f, Float.NaN), 0.001f)
    }

    @Test
    fun keyboardMeasurementFilterRequiresFullWidthAndTallerThanBottomInset() {
        assertTrue(
            CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                viewportWidthDp = 412f,
                imeWidthDp = 412f,
                imeHeightDp = 310f,
                bottomInsetDp = 24f,
            ),
        )
        // Floating keyboard narrower than viewport is rejected
        assertFalse(
            CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                viewportWidthDp = 412f,
                imeWidthDp = 300f,
                imeHeightDp = 310f,
                bottomInsetDp = 24f,
            ),
        )
        // Closed keyboard (<= nav bar inset) is rejected
        assertFalse(
            CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                viewportWidthDp = 412f,
                imeWidthDp = 412f,
                imeHeightDp = 24f,
                bottomInsetDp = 24f,
            ),
        )
    }

    // --- CameraEditState: Clear preserves Music Sync & Group-Private Lock Retention ---

    @Test
    fun clearEditsClearsDrawingAndTextWhilePreservingMusicSyncAndActiveTool() {
        val state = CameraEditState(
            activeTool = CameraEditorTool.DRAW,
            drawing = DrawingState().addStroke(sampleStroke()),
            text = TextOverlayState(text = "Party tonight", scale = 1.8f, rotationDegrees = 15f),
            musicSyncEnabled = true,
        )

        assertTrue(state.isEditing)
        assertTrue(state.hasWatermark)
        assertTrue(state.showClearButton)
        assertTrue(state.isToolActiveBadge(CameraEditorTool.DRAW))
        assertTrue(state.isToolActiveBadge(CameraEditorTool.TEXT))
        assertTrue(state.isToolActiveBadge(CameraEditorTool.MUSIC))

        val cleared = state.clearEdits()
        assertTrue(cleared.isWatermarkClean)
        assertFalse(cleared.hasWatermark)
        assertFalse(cleared.showClearButton)
        assertFalse(cleared.isToolActiveBadge(CameraEditorTool.DRAW))
        assertFalse(cleared.isToolActiveBadge(CameraEditorTool.TEXT))

        // Critical invariant: Music Sync stays ON and Draw mode stays open!
        assertTrue(cleared.musicSyncEnabled)
        assertTrue(cleared.isToolActiveBadge(CameraEditorTool.MUSIC))
        assertEquals(CameraEditorTool.DRAW, cleared.activeTool)

        // Messages full reset clears Music Sync and closes editor
        val messagesReset = state.resetAllForMessages()
        assertFalse(messagesReset.musicSyncEnabled)
        assertEquals(CameraEditorTool.NONE, messagesReset.activeTool)
        assertTrue(messagesReset.isWatermarkClean)
    }

    @Test
    fun lockedEditsRemainStrictlyPrivatePerGroupMatchingAppleMenusAndRetainedEditsTest() {
        val stroke = sampleStroke(colorArgb = EditorSwatchColors.YELLOW)
        var state = CameraEditState(
            drawing = DrawingState().selectColor(EditorSwatchColors.YELLOW).addStroke(stroke),
            text = TextOverlayState(text = "Only for runners"),
            musicSyncEnabled = true,
        )

        // 1. Capture for locked group A -> snapshots edits privately for A
        val firstCapture = state.prepareCapture(groupId = "runners", keepsEditsForGroup = true)
        assertTrue(firstCapture.hasWatermark)
        state = firstCapture.updatedState
        assertEquals("runners", state.displayedLockedGroupId)
        assertTrue("runners" in state.lockedByGroupId)

        // 2. Capture for unlocked group B -> clears untouched locked edits so B never receives A's draft!
        val secondCapture = state.prepareCapture(groupId = "bookclub", keepsEditsForGroup = false)
        assertFalse(secondCapture.hasWatermark)
        state = secondCapture.updatedState
        assertTrue(state.isWatermarkClean)
        assertEquals("", state.text.text)
        assertNull(state.displayedLockedGroupId)
        assertTrue("runners" in state.lockedByGroupId) // Still preserved privately for A!

        // 3. Clear while clean does NOT delete A's private snapshot; user switches pen color to Blue
        state = state.clearEdits().updateDrawing { it.selectColor(EditorSwatchColors.BLUE) }

        // 4. Next capture for locked group A restores A's retained text & ink while keeping Blue pen setting
        val restoredCapture = state.prepareCapture(groupId = "runners", keepsEditsForGroup = true)
        assertTrue(restoredCapture.hasWatermark)
        state = restoredCapture.updatedState
        assertEquals("Only for runners", state.text.text)
        assertEquals(listOf(stroke), state.drawing.strokes)
        assertEquals(EditorSwatchColors.BLUE, state.drawing.selectedColorArgb)
        assertTrue(state.musicSyncEnabled)

        // 5. Removing group A from targets wipes its retained snapshot and displayed edits
        state = state.retainOnlyGroups(activeGroupIds = setOf("bookclub"))
        assertTrue(state.isWatermarkClean)
        assertTrue(state.lockedByGroupId.isEmpty())
        assertNull(state.displayedLockedGroupId)
    }

    @Test
    fun unlockGroupClearsSnapshotAndDisplayedEditsOnlyForThatGroup() {
        val state = CameraEditState(
            text = TextOverlayState(text = "Locked note"),
        ).prepareCapture(groupId = "g1", keepsEditsForGroup = true).updatedState

        val afterUnlockOther = state.unlockGroup("g2")
        assertEquals("Locked note", afterUnlockOther.text.text)
        assertTrue("g1" in afterUnlockOther.lockedByGroupId)

        val afterUnlockOwner = afterUnlockOther.unlockGroup("g1")
        assertTrue(afterUnlockOwner.isWatermarkClean)
        assertTrue(afterUnlockOwner.lockedByGroupId.isEmpty())
    }

    @Test
    fun consumePostCaptureClearsUnlockedEditsWhilePreservingMusicSync() {
        val state = CameraEditState(
            drawing = DrawingState().addStroke(sampleStroke()),
            text = TextOverlayState(text = "Snap"),
            musicSyncEnabled = true,
        )
        val kept = state.consumePostCapture(keepsEditsForGroup = true)
        assertEquals(state, kept)

        val consumed = state.consumePostCapture(keepsEditsForGroup = false)
        assertTrue(consumed.isWatermarkClean)
        assertTrue(consumed.musicSyncEnabled)
    }

    // --- Ordering, Swatches, Sensor Control State, Stroke Scaling & Watermark Placement ---

    @Test
    fun toolOrderingAndLabelsMatchAppleCameraAndMessagesSpecs() {
        val cameraBar = CameraEditorToolOrdering.barTools()
        assertEquals(
            listOf(CameraEditorTool.DRAW, CameraEditorTool.MUSIC, CameraEditorTool.TEXT),
            cameraBar.map { it.tool },
        )
        assertEquals(listOf("Draw", "Music Sync", "Text"), cameraBar.map { it.label })

        val messagesBar = CameraEditorToolOrdering.barTools(CameraEditorToolOrdering.MESSAGES_MUSIC_LABEL)
        assertEquals(listOf("Draw", "Music", "Text"), messagesBar.map { it.label })

        val overlayStack = CameraEditorToolOrdering.overlayStackTools()
        assertEquals(
            listOf(CameraEditorTool.TEXT, CameraEditorTool.MUSIC, CameraEditorTool.DRAW),
            overlayStack.map { it.tool },
        )

        assertEquals(0xFFFF2EA3L, EditorColors.TOOL_TEXT_PINK)
        assertEquals(0xFFFF3B30L, EditorColors.TOOL_MUSIC_RED)
        assertEquals(0xFFFF9500L, EditorColors.TOOL_DRAW_ORANGE)
    }

    @Test
    fun curatedSwatchPaletteContainsAllRequiredColorsWithWhiteDefault() {
        val names = EditorSwatchColors.ALL.map { it.name }
        assertEquals(
            listOf("White", "Red", "Orange", "Yellow", "Black", "Green", "Blue", "Purple"),
            names,
        )
    }

    @Test
    fun sensorControlStateAccessibilityAndWeatherOutlineIconParity() {
        val runners = sampleGroup("g1", "Runners")
        val bookClub = sampleGroup("g2", "Book Club")

        val single = CameraSensorControlState(
            setting = SensorSetting.WEATHER,
            isEnabled = true,
            isAllowed = true,
            groups = listOf(runners),
            enabledGroupIds = emptySet(),
        )
        assertFalse(single.isActive)
        assertEquals("Off", single.accessibilityValue)

        val multi = CameraSensorControlState(
            setting = SensorSetting.LOCATION,
            isEnabled = true,
            isAllowed = true,
            groups = listOf(runners, bookClub),
            enabledGroupIds = setOf("g1", "g2"),
        )
        assertTrue(multi.isActive)
        assertEquals("Runners, Book Club", multi.accessibilityValue)

        val disabled = CameraSensorControlState(
            setting = SensorSetting.MOTION,
            isEnabled = false,
            isAllowed = false,
            groups = listOf(runners),
            enabledGroupIds = setOf("g1"),
        )
        assertFalse(disabled.isActive)

        // Exact Apple parity: Weather uses the identical outline icon for off and on states
        assertEquals(
            SensorSetting.WEATHER.sensorIcon(active = false),
            SensorSetting.WEATHER.sensorIcon(active = true),
        )
        assertNotEquals(
            SensorSetting.LOCK.sensorIcon(active = false),
            SensorSetting.LOCK.sensorIcon(active = true),
        )
    }

    @Test
    fun effectiveStrokeWidthScalesProportionallyAndRespondsToPressureAndSpeed() {
        val basePen = InkStroke(
            points = listOf(NormalizedPoint(0.5f, 0.5f, pressure = 1f, timestampMs = 0L)),
            colorArgb = EditorSwatchColors.WHITE,
            widthDp = 12f,
            tool = InkBrushTool.PEN,
        )
        // 780px / 390dp = 2px/dp -> 12dp * 2 = 24px exact
        assertEquals(24f, computeEffectiveStrokeWidthPx(basePen, canvasWidthPx = 780f, referenceWidthDp = 390f), 0.01f)

        // Lighter stylus pressure tapers cleanly narrower than full pressure
        val lightTouchPen = basePen.copy(
            points = listOf(NormalizedPoint(0.5f, 0.5f, pressure = 0.25f, timestampMs = 0L)),
        )
        val lightWidth = computeEffectiveStrokeWidthPx(lightTouchPen, canvasWidthPx = 780f, referenceWidthDp = 390f)
        assertTrue("Expected lighter pressure ($lightWidth) < full pressure (24f)", lightWidth < 24f)
        assertTrue("Expected lighter pressure ($lightWidth) >= 15.6f", lightWidth >= 15.5f)

        // Highlighter applies its wider brush multiplier
        val highlighter = basePen.copy(tool = InkBrushTool.HIGHLIGHTER)
        assertEquals(
            24f * InkBrushTool.HIGHLIGHTER.widthMultiplier,
            computeEffectiveStrokeWidthPx(highlighter, canvasWidthPx = 780f, referenceWidthDp = 390f),
            0.01f,
        )
    }

    @Test
    fun photoWatermarkPlacementCentersVerticallyMatchingApplePhotoCompositor() {
        val placement = computePhotoWatermarkPlacement(
            photoWidth = 1080,
            photoHeight = 1920,
            watermarkWidth = 360,
            watermarkHeight = 500,
        )
        assertNotNull(placement)
        // widthRatio = 1080 / 360 = 3.0 -> scaledHeight = 1500, yOffset = (1920 - 1500) / 2 = 210
        assertEquals(0f, placement!!.left, 0.001f)
        assertEquals(1080f, placement.right, 0.001f)
        assertEquals(210f, placement.top, 0.001f)
        assertEquals(1710f, placement.bottom, 0.001f)
        assertEquals(1500f, placement.height, 0.001f)

        assertNull(computePhotoWatermarkPlacement(0, 1920, 360, 500))
        assertNull(computePhotoWatermarkPlacement(1080, 1920, 0, 500))
    }

    @Test
    fun offscreenRenderersReturnNullWhenCleanOrInvalidDimensions() {
        assertNull(renderDrawingToBitmap(DrawingState(), 1080, 1920))
        assertNull(renderDrawingToBitmap(DrawingState().addStroke(sampleStroke()), 0, 1920))
        assertNull(renderTextToBitmap(TextOverlayState(text = "   "), 1080, 1920))
        assertNull(renderTextToBitmap(TextOverlayState(text = "Hello"), 1080, 0))
        assertNull(renderWatermarkToBitmap(CameraEditState(), 1080, 1920))
    }

    @Test
    fun captionTextSyncBufferIgnoresDelayedEchoesAndAppliesExternalUpdates() {
        val buffer = CaptionTextSyncBuffer(initialText = "I have")

        // Fast typing ahead of asynchronous StateFlow delivery
        buffer.recordLocalEdit("I have been")
        buffer.recordLocalEdit("I have been slacking")
        buffer.recordLocalEdit("I have been slacking on running")

        // Stale intermediate echo from StateFlow must NOT revert local IME text
        assertNull(buffer.reconcileExternal("I have been", currentLocalText = "I have been slacking on running"))
        assertNull(buffer.reconcileExternal("I have been slacking on running", currentLocalText = "I have been slacking on running"))

        // Duplicate identical external emission is a no-op
        assertNull(buffer.reconcileExternal("I have been slacking on running", currentLocalText = "I have been slacking on running"))

        // Genuine external mutation (Clear button -> "") must synchronize immediately
        assertEquals("", buffer.reconcileExternal("", currentLocalText = "I have been slacking on running"))

        // Backspace-and-retype cycle followed by external Clear must still synchronize
        buffer.recordLocalEdit("a")
        buffer.recordLocalEdit("")
        buffer.recordLocalEdit("a")
        assertNull(buffer.reconcileExternal("a", currentLocalText = "a"))
        assertEquals("", buffer.reconcileExternal("", currentLocalText = "a"))
    }

    @Test
    fun bitmapDimensionValidationRejectsOversizedLayersBeforeAllocation() {
        assertTrue(areEditorBitmapDimensionsValid(1080, 1920))
        assertTrue(areEditorBitmapDimensionsValid(4096, 4096))
        assertFalse(areEditorBitmapDimensionsValid(0, 1920))
        assertFalse(areEditorBitmapDimensionsValid(4097, 1920))
        assertFalse(areEditorBitmapDimensionsValid(1920, 4097))
        assertFalse(areEditorBitmapDimensionsValid(Int.MAX_VALUE, Int.MAX_VALUE))

        assertNull(renderDrawingToBitmap(DrawingState().addStroke(sampleStroke()), 4097, 1920))
        assertNull(renderTextToBitmap(TextOverlayState(text = "Hello"), 1920, 4097))
        assertNull(
            renderWatermarkToBitmap(
                CameraEditState(text = TextOverlayState(text = "Hello")),
                Int.MAX_VALUE,
                Int.MAX_VALUE,
            ),
        )
    }

    @Test
    fun completedStrokeTraceUsesTheSameMidpointSegmentsAndFinalLineAsLivePreview() {
        val commands = mutableListOf<String>()
        traceSmoothStroke(
            points = listOf(
                NormalizedPoint(0f, 0f),
                NormalizedPoint(0.25f, 0.25f),
                NormalizedPoint(0.5f, 0.5f),
            ),
            widthPx = 100f,
            heightPx = 200f,
            moveTo = { x, y -> commands += "M $x $y" },
            quadraticTo = { cx, cy, x, y -> commands += "Q $cx $cy $x $y" },
            lineTo = { x, y -> commands += "L $x $y" },
        )

        assertEquals(
            listOf(
                "M 0.0 0.0",
                "Q 0.0 0.0 12.5 25.0",
                "Q 25.0 50.0 37.5 75.0",
                "L 50.0 100.0",
            ),
            commands,
        )
    }

    @Test
    fun strokeValidationRejectsInvalidOpacityAndGeometryWithoutVisibleWatermarkFlags() {
        val valid = sampleStroke()
        val invalidStrokes = listOf(
            valid.copy(alpha = 0f),
            valid.copy(alpha = Float.NaN),
            valid.copy(alpha = 1.01f),
            valid.copy(points = listOf(NormalizedPoint(Float.NaN, 0.5f))),
            valid.copy(points = listOf(NormalizedPoint(0.5f, Float.POSITIVE_INFINITY))),
            valid.copy(points = listOf(NormalizedPoint(1.06f, 0.5f))),
            valid.copy(points = listOf(NormalizedPoint(0.5f, -0.06f))),
            valid.copy(points = listOf(NormalizedPoint(0.5f, 0.5f, pressure = 0f))),
            valid.copy(points = listOf(NormalizedPoint(0.5f, 0.5f, pressure = Float.NaN))),
        )

        for (invalid in invalidStrokes) {
            assertFalse(invalid.isValid)
            val state = DrawingState()
            assertEquals(state, state.addStroke(invalid))
            assertTrue(DrawingState(strokes = listOf(invalid)).isEmpty)
            assertFalse(CameraEditState(drawing = DrawingState(strokes = listOf(invalid))).hasWatermark)
        }

        val edgeStroke = valid.copy(
            points = listOf(
                NormalizedPoint(InkStroke.MIN_NORMALIZED_COORDINATE, InkStroke.MAX_NORMALIZED_COORDINATE),
            ),
        )
        assertTrue(edgeStroke.isValid)
        assertFalse(DrawingState().addStroke(edgeStroke).isEmpty)

        val eraserOnly = DrawingState().addStroke(sampleStroke(tool = InkBrushTool.ERASER))
        assertTrue(eraserOnly.isEmpty)
        assertTrue(eraserOnly.canUndo)
        assertFalse(CameraEditState(drawing = eraserOnly).hasWatermark)
    }

    @Test
    fun liveStrokeBufferCommitsOnlyCompletedGestures() {
        val buffer = LiveStrokeBuffer()
        buffer.begin(
            snapshotState = DrawingState(),
            xPx = 10f,
            yPx = 20f,
            widthPx = 100f,
            heightPx = 200f,
            pressure = 1f,
            timeMs = 0L,
        )
        buffer.append(30f, 40f, 100f, 200f, 1f, 16L)

        assertNull(buffer.finishAndReset(completed = false))
        assertFalse(buffer.isActive)
        assertTrue(buffer.points.isEmpty())

        buffer.begin(DrawingState(), 10f, 20f, 100f, 200f, 1f, 0L)
        buffer.append(30f, 40f, 100f, 200f, 1f, 16L)
        val completed = buffer.finishAndReset(completed = true)
        assertNotNull(completed)
        assertTrue(completed!!.isValid)
        assertFalse(buffer.isActive)
    }

    @Test
    fun captionResetRevisionDistinguishesRealClearFromDelayedEchoes() {
        val buffer = CaptionTextSyncBuffer(initialText = "", initialResetRevision = 0)
        buffer.recordLocalEdit("draft")

        assertNull(buffer.reconcileExternal("", currentLocalText = "draft", externalResetRevision = 0))
        assertEquals("", buffer.reconcileExternal("", currentLocalText = "draft", externalResetRevision = 1))

        buffer.recordLocalEdit("fresh")
        assertNull(buffer.reconcileExternal("", currentLocalText = "fresh", externalResetRevision = 1))
        assertNull(buffer.reconcileExternal("fresh", currentLocalText = "fresh", externalResetRevision = 1))

        val reset = CameraEditState(
            text = TextOverlayState(text = "", scale = 2f),
            captionResetRevision = 7,
        ).clearEdits()
        assertEquals(8, reset.captionResetRevision)
        assertEquals(1f, reset.text.scale, 0.0001f)
        assertEquals(8, reset.updateText { it.withText("local edit") }.captionResetRevision)
    }

    @Test
    fun captionLineLimitUsesRenderedLinesAndPreservesTrailingNewlineMeasurement() {
        assertTrue(isCaptionWithinLineLimit("Four rendered lines", maxLines = 4, renderedLineCount = 4))
        assertFalse(isCaptionWithinLineLimit("Five rendered lines", maxLines = 4, renderedLineCount = 5))
        assertFalse(isCaptionWithinLineLimit("Invalid measurement", maxLines = 4, renderedLineCount = 0))
        assertFalse(
            isCaptionWithinLineLimit(
                text = "1\n2\n3\n4\n5",
                maxLines = 4,
                renderedLineCount = 4,
            ),
        )
        assertTrue(isCaptionWithinLineLimit("Unlimited", Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals("line\n ", captionLineProbe("line\n"))
        assertEquals("line", captionLineProbe("line"))
    }

    @Test
    fun panelHeightInvalidatesKeyboardMeasurementWhenViewportHeightChanges() {
        assertEquals(
            368f,
            CameraEditorPanelMetrics.panelHeightDp(
                viewportWidthDp = 420f,
                viewportHeightDp = 912f,
                measuredImeHeightDp = 368f,
                measuredImeWidthDp = 420f,
                measuredImeViewportHeightDp = 912f,
            ),
            0.001f,
        )
        assertEquals(
            300f,
            CameraEditorPanelMetrics.panelHeightDp(
                viewportWidthDp = 420f,
                viewportHeightDp = 600f,
                measuredImeHeightDp = 368f,
                measuredImeWidthDp = 420f,
                measuredImeViewportHeightDp = 912f,
            ),
            0.001f,
        )
    }

    @Test
    fun keyboardDockingUsesUsableWidthAfterApplyingImeInsets() {
        val fullWidth = CameraEditorPanelMetrics.usableKeyboardWidthDp(412f, 0f, 0f)
        assertEquals(412f, fullWidth!!, 0.001f)
        assertTrue(
            CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                viewportWidthDp = 412f,
                imeWidthDp = fullWidth,
                imeHeightDp = 310f,
                bottomInsetDp = 24f,
            ),
        )

        val floatingWidth = CameraEditorPanelMetrics.usableKeyboardWidthDp(412f, 60f, 52f)
        assertEquals(300f, floatingWidth!!, 0.001f)
        assertFalse(
            CameraEditorPanelMetrics.shouldAcceptKeyboardMeasurement(
                viewportWidthDp = 412f,
                imeWidthDp = floatingWidth,
                imeHeightDp = 310f,
                bottomInsetDp = 24f,
            ),
        )
        assertNull(CameraEditorPanelMetrics.usableKeyboardWidthDp(412f, Float.NaN, 0f))
    }

    @Test
    fun captionExportWidthCountsContentPaddingOnlyOnce() {
        val (minWidth, maxWidth) = captionTextWidthBoundsPx(widthPx = 780, referenceWidthDp = 390f)
        assertEquals(208, minWidth)
        assertEquals(684, maxWidth)
        assertEquals(208, fitCaptionTextWidthPx(20f, minWidth, maxWidth))
        assertEquals(400, fitCaptionTextWidthPx(400f, minWidth, maxWidth))
        assertEquals(684, fitCaptionTextWidthPx(1_000f, minWidth, maxWidth))
    }

    @Test
    fun songBadgeGeometryMatchesPreviewMarginsAndOppositeEdgePlacement() {
        assertEquals(266f, SongBadgeMetrics.maxTextWidthDp(402f), 0.001f)
        assertEquals(1f, SongBadgeMetrics.maxTextWidthDp(100f), 0.001f)
        assertEquals(
            18f,
            SongBadgeMetrics.topYPx(1_000f, 40f, 18f, atBottom = false),
            0.001f,
        )
        assertEquals(
            942f,
            SongBadgeMetrics.topYPx(1_000f, 40f, 18f, atBottom = true),
            0.001f,
        )
    }

    @Test
    fun editorTransitionsRetainDockAndDrawingConfigurationUntilExplicitReset() {
        val initial = CameraEditState(
            drawing = DrawingState()
                .selectTool(InkBrushTool.MARKER)
                .selectColor(EditorSwatchColors.BLUE)
                .selectWidth(18f),
            captionResetRevision = 4,
        )
        val transitioned = initial
            .openTool(CameraEditorTool.TEXT)
            .finishEditing()
            .openTool(CameraEditorTool.DRAW)

        assertEquals(4, transitioned.captionResetRevision)
        assertEquals(InkBrushTool.MARKER, transitioned.drawing.selectedTool)
        assertEquals(EditorSwatchColors.BLUE, transitioned.drawing.selectedColorArgb)
        assertEquals(18f, transitioned.drawing.strokeWidthDp, 0.001f)
        assertEquals(5, transitioned.clearEdits().captionResetRevision)
    }
}
