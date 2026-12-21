package com.joeblau.flashpaper.feature.camera

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Flight
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.LocalCafe
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pets
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.addLastModifiedToFileCacheKey
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GroupLoadingPlaceholder
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupPages
import com.joeblau.flashpaper.core.model.groupIconCacheKey
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

private val TileBottomScrimBrush: Brush = Brush.verticalGradient(
    colors = listOf(
        Color.Transparent,
        Color.Black.copy(alpha = 0.62f),
    ),
)

private val TileTitleTextStyle: TextStyle = TextStyle(
    color = Color.White,
    fontSize = 13.sp,
    fontWeight = FontWeight.SemiBold,
    textAlign = TextAlign.Center,
    shadow = Shadow(
        color = Color.Black,
        offset = Offset.Zero,
        blurRadius = 4f,
    ),
)

private val EmptyGroupsButtonShape = RoundedCornerShape(20.dp)

private val GroupTintGradientBrushes: Map<GroupIconTint, Brush> = GroupIconTint.entries.associateWith { tint ->
    val tintColor = Color(GroupIconCodec.appleTintArgb(tint))
    Brush.verticalGradient(
        colors = listOf(
            tintColor.copy(alpha = 0.96f),
            tintColor.copy(
                red = (tintColor.red * 0.68f).coerceIn(0f, 1f),
                green = (tintColor.green * 0.68f).coerceIn(0f, 1f),
                blue = (tintColor.blue * 0.68f).coerceIn(0f, 1f),
                alpha = 1f,
            ),
        ),
    )
}

private fun tintGradientBrushFor(tint: GroupIconTint): Brush =
    GroupTintGradientBrushes[tint] ?: GroupTintGradientBrushes.values.first()

/**
 * Timing & layout constants mirroring `ContactCollectionViewCell.swift` & `ContactsCollectionView.swift`.
 */
object CameraTileGestureConfig {
    /** Exact Apple UILongPressGestureRecognizer.minimumPressDuration = 0.35s. */
    const val VIDEO_HOLD_THRESHOLD_MS: Long = 350L

    /** Exact Apple ContactsCollectionView 2:1 aspect ratio (height = width * 0.5). */
    const val GRID_ASPECT_RATIO: Float = 2f

    /** Resolves scrubbed dot page index from horizontal touch coordinate within indicator width. */
    fun resolveScrubbedPage(touchX: Float, totalWidth: Float, pageCount: Int): Int {
        if (pageCount <= 1 || totalWidth <= 0f || !touchX.isFinite()) return 0
        val fraction = (touchX / totalWidth).coerceIn(0f, 0.9999f)
        return (fraction * pageCount).toInt().coerceIn(0, pageCount - 1)
    }
}

/**
 * Horizontally paginated 4×2 group shutter tile grid mirroring `ContactsCollectionView.swift`,
 * `ContactCollectionViewCell.swift`, and `CameraViewController+UICollectionViewDelegate.swift`.
 *
 * - Exact 2:1 grid aspect ratio (`4 columns x 2 rows = 8 slots per page`).
 * - Tap tile -> snap photo to that group.
 * - Press & hold (`>= 350ms`) tile -> record up to 10s video; dragging finger up/down while holding
 *   smoothly zooms camera 1:1.
 * - Reports exact tile bounds in root coordinates via [onTileBoundsChanged] for `CaptureFlight`.
 * - Locks paging while [isRecording] is active so slide-to-zoom never accidentally turns pages.
 * - Renders interactive tap/scrub page indicator dots beneath the grid.
 */
@Composable
fun CameraGroupPagerGrid(
    pages: List<List<FlashGroup>>,
    currentPage: Int,
    isRecording: Boolean,
    recordingGroupId: String?,
    currentUserUid: String?,
    reduceMotion: Boolean,
    onPageSelected: (Int) -> Unit,
    onPagerDragStarted: () -> Unit,
    onTileBoundsChanged: (groupId: String, rectInRoot: FlightRect) -> Unit,
    onTapPhoto: (FlashGroup) -> Unit,
    onPrimeVideo: (touchDownMs: Long) -> Unit,
    onCancelPrime: () -> Unit,
    onStartVideoRecording: (FlashGroup) -> Boolean,
    onEndVideoRecording: (FlashGroup) -> Unit,
    onVerticalDragZoom: (FlashGroup, deltaYDp: Float) -> Unit,
    onCreateGroupClick: () -> Unit,
    modifier: Modifier = Modifier,
    loadingGroups: Boolean = false,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(FlashpaperColors.BackgroundDark),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (pages.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(CameraTileGestureConfig.GRID_ASPECT_RATIO),
            ) {
                if (loadingGroups) {
                    GroupLoadingPlaceholder(Modifier.fillMaxSize(), reduceMotion) { tileModifier ->
                        GroupGridSlots { index ->
                            Canvas(tileModifier(index).fillMaxSize()) {
                                drawRect(FlashpaperColors.SurfaceDark)
                                val ink = Color.White.copy(alpha = 0.12f)
                                val even = (index % GroupPages.COLUMNS + index / GroupPages.COLUMNS) % 2 == 0
                                val width = size.width * if (even) 0.44f else 0.6f
                                drawCircle(ink, size.minDimension * 0.19f, Offset(center.x, size.height * 0.4f))
                                drawRoundRect(
                                    ink, Offset(center.x - width / 2, size.height - 17.dp.toPx()),
                                    Size(width, 8.dp.toPx()), CornerRadius(4.dp.toPx()),
                                )
                            }
                        }
                    }
                } else {
                    GroupGridSlots { }
                    EmptyCameraGroupsShelf(onCreateGroupClick, Modifier.fillMaxSize())
                }
            }
            // Keep the preview at its final height before the first group page arrives.
            GroupPageIndicatorDots(
                pageCount = 1,
                currentPageProvider = { 0 },
                enabled = false,
                onSelectPage = {},
                onScrubPage = {},
            )
            return@Column
        }

        val safeInitialPage = currentPage.coerceIn(0, pages.lastIndex)
        val pagerState = rememberPagerState(
            initialPage = safeInitialPage,
            pageCount = { pages.size },
        )
        val scope = rememberCoroutineScope()
        val latestOnPageSelected by rememberUpdatedState(onPageSelected)
        val latestOnDragStarted by rememberUpdatedState(onPagerDragStarted)

        LaunchedEffect(currentPage, pages.size) {
            val clamped = currentPage.coerceIn(0, (pages.size - 1).coerceAtLeast(0))
            if (pagerState.currentPage != clamped && !pagerState.isScrollInProgress) {
                if (reduceMotion) {
                    pagerState.scrollToPage(clamped)
                } else {
                    pagerState.animateScrollToPage(clamped)
                }
            }
        }

        LaunchedEffect(pagerState) {
            snapshotFlow { pagerState.settledPage }
                .distinctUntilChanged()
                .collect { settled ->
                    latestOnPageSelected(settled)
                }
        }

        LaunchedEffect(pagerState) {
            snapshotFlow { pagerState.isScrollInProgress }
                .distinctUntilChanged()
                .collect { scrolling ->
                    if (scrolling) {
                        latestOnDragStarted()
                    }
                }
        }

        HorizontalPager(
            state = pagerState,
            key = { pageIndex -> pages.getOrNull(pageIndex)?.firstOrNull()?.id ?: pageIndex },
            userScrollEnabled = !isRecording,
            beyondViewportPageCount = 1,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(CameraTileGestureConfig.GRID_ASPECT_RATIO),
        ) { pageIndex ->
            val pageGroups = pages.getOrElse(pageIndex) { emptyList() }
            GroupGridPage(
                groups = pageGroups,
                recordingGroupId = recordingGroupId,
                currentUserUid = currentUserUid,
                onTileBoundsChanged = onTileBoundsChanged,
                onTapPhoto = onTapPhoto,
                onPrimeVideo = onPrimeVideo,
                onCancelPrime = onCancelPrime,
                onStartVideoRecording = onStartVideoRecording,
                onEndVideoRecording = onEndVideoRecording,
                onVerticalDragZoom = onVerticalDragZoom,
            )
        }

        // Native-style tappable & scrubbable page indicator dots beneath the 4x2 grid
        GroupPageIndicatorDots(
            pageCount = pages.size,
            currentPageProvider = { pagerState.currentPage },
            enabled = !isRecording,
            onSelectPage = { targetPage ->
                latestOnPageSelected(targetPage)
                scope.launch {
                    if (reduceMotion) {
                        pagerState.scrollToPage(targetPage)
                    } else {
                        pagerState.animateScrollToPage(targetPage)
                    }
                }
            },
            onScrubPage = { targetPage ->
                latestOnPageSelected(targetPage)
                scope.launch {
                    pagerState.scrollToPage(targetPage)
                }
            },
        )
    }
}

@Composable
private fun GroupGridPage(
    groups: List<FlashGroup>,
    recordingGroupId: String?,
    currentUserUid: String?,
    onTileBoundsChanged: (groupId: String, rectInRoot: FlightRect) -> Unit,
    onTapPhoto: (FlashGroup) -> Unit,
    onPrimeVideo: (touchDownMs: Long) -> Unit,
    onCancelPrime: () -> Unit,
    onStartVideoRecording: (FlashGroup) -> Boolean,
    onEndVideoRecording: (FlashGroup) -> Unit,
    onVerticalDragZoom: (FlashGroup, deltaYDp: Float) -> Unit,
) {
    GroupGridSlots { index ->
        val group = groups.getOrNull(index) ?: return@GroupGridSlots
        key(group.id) {
            GroupCaptureTile(
                group = group,
                isRecordingThisTile = recordingGroupId == group.id,
                currentUserUid = currentUserUid,
                onBoundsChanged = { rect -> onTileBoundsChanged(group.id, rect) },
                onTapPhoto = { onTapPhoto(group) },
                onPrimeVideo = onPrimeVideo,
                onCancelPrime = onCancelPrime,
                onStartVideoRecording = { onStartVideoRecording(group) },
                onEndVideoRecording = { onEndVideoRecording(group) },
                onVerticalDragZoom = { deltaYDp -> onVerticalDragZoom(group, deltaYDp) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

// Only the gaps between slots expose the black background. Empty slots have no gestures.
@Composable
private fun GroupGridSlots(content: @Composable (Int) -> Unit) {
    val spacing = Arrangement.spacedBy(1.dp)
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = spacing) {
        for (row in 0 until GroupPages.ROWS) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = spacing,
            ) {
                for (col in 0 until GroupPages.COLUMNS) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(Color(0xFF0E0E0E)),
                    ) {
                        content(row * GroupPages.COLUMNS + col)
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupCaptureTile(
    group: FlashGroup,
    isRecordingThisTile: Boolean,
    currentUserUid: String?,
    onBoundsChanged: (FlightRect) -> Unit,
    onTapPhoto: () -> Unit,
    onPrimeVideo: (touchDownMs: Long) -> Unit,
    onCancelPrime: () -> Unit,
    onStartVideoRecording: () -> Boolean,
    onEndVideoRecording: () -> Unit,
    onVerticalDragZoom: (deltaYDp: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val latestOnTapPhoto by rememberUpdatedState(onTapPhoto)
    val latestOnPrimeVideo by rememberUpdatedState(onPrimeVideo)
    val latestOnCancelPrime by rememberUpdatedState(onCancelPrime)
    val latestOnStartVideo by rememberUpdatedState(onStartVideoRecording)
    val latestOnEndVideo by rememberUpdatedState(onEndVideoRecording)
    val latestOnVerticalDragZoom by rememberUpdatedState(onVerticalDragZoom)
    val latestOnBoundsChanged by rememberUpdatedState(onBoundsChanged)

    Box(
        modifier = modifier
            .background(FlashpaperColors.SurfaceDark)
            .onGloballyPositioned { coordinates ->
                latestOnBoundsChanged(FlightRect.fromComposeRect(coordinates.boundsInRoot()))
            }
            .semantics {
                contentDescription = "Send to ${group.name}. Tap for photo, hold for video."
            }
            .pointerInput(group.id, density) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.isConsumed) return@awaitEachGesture
                        val pointerId = down.id
                        val touchSlop = viewConfiguration.touchSlop

                        latestOnPrimeVideo(down.uptimeMillis)

                        var holdingVideo = false
                        var endedRecording = false
                        var movedVerticallyPastSlop = false
                        var cancelledByHorizontalSwipe = false
                        var consumedByAnotherGesture = false
                        var recordingStartRejected = false
                        var accumX = 0f
                        var accumY = 0f

                        val holdJob = launch {
                            delay(CameraTileGestureConfig.VIDEO_HOLD_THRESHOLD_MS)
                            if (!consumedByAnotherGesture && !cancelledByHorizontalSwipe) {
                                holdingVideo = latestOnStartVideo()
                                recordingStartRejected = !holdingVideo
                            }
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break

                                if (!change.pressed) {
                                    if (holdingVideo) {
                                        change.consume()
                                        endedRecording = true
                                        latestOnEndVideo()
                                    } else {
                                        holdJob.cancel()
                                        if (!cancelledByHorizontalSwipe && !movedVerticallyPastSlop &&
                                            !recordingStartRejected && !change.isConsumed
                                        ) {
                                            latestOnTapPhoto()
                                        } else {
                                            latestOnCancelPrime()
                                        }
                                    }
                                    break
                                }

                                if (change.isConsumed) {
                                    consumedByAnotherGesture = true
                                    holdJob.cancel()
                                    latestOnCancelPrime()
                                    break
                                }

                                val delta = change.positionChange()
                                if (holdingVideo) {
                                    if (delta.y != 0f) {
                                        val deltaYDp = delta.y / density.density
                                        latestOnVerticalDragZoom(deltaYDp)
                                    }
                                    change.consume()
                                } else {
                                    accumX += delta.x
                                    accumY += delta.y
                                    val distance = hypot(accumX, accumY)
                                    if (distance > touchSlop) {
                                        if (abs(accumX) >= abs(accumY)) {
                                            cancelledByHorizontalSwipe = true
                                            holdJob.cancel()
                                            latestOnCancelPrime()
                                            break
                                        } else {
                                            movedVerticallyPastSlop = true
                                        }
                                    }
                                }
                            }
                        } finally {
                            if (holdJob.isActive) {
                                holdJob.cancel()
                            }
                            if (holdingVideo && !endedRecording) {
                                latestOnEndVideo()
                            }
                        }
                    }
                }
            },
    ) {
        // Full-bleed group artwork
        GroupTileArtwork(
            group = group,
            currentUserUid = currentUserUid,
            modifier = Modifier.fillMaxSize(),
        )

        // Subtle bottom scrim for crisp white title contrast
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.42f)
                .align(Alignment.BottomCenter)
                .background(TileBottomScrimBrush),
        )

        // Active crimson recording border when holding this tile
        if (isRecordingThisTile) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .border(width = 2.5.dp, color = FlashpaperColors.RecordCrimson),
            )
        }

        // Exact Apple ContactCollectionViewCell title: 13sp SemiBold white with 2dp black shadow
        Text(
            text = group.name,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TileTitleTextStyle,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 4.dp, end = 4.dp, bottom = 4.dp),
        )
    }
}

@Composable
private fun GroupTileArtwork(
    group: FlashGroup,
    currentUserUid: String?,
    modifier: Modifier = Modifier,
) {
    val iconUrl = AvatarUrlSecurity.sanitizeDisplayAvatarModel(group.iconUrl)
    if (iconUrl != null) {
        val context = LocalContext.current
        val iconCacheKey = groupIconCacheKey(group)
        val imageRequest = remember(context, iconUrl, iconCacheKey) {
            ImageRequest.Builder(context)
                .data(iconUrl)
                .memoryCacheKey(iconCacheKey)
                .diskCacheKey(iconCacheKey)
                .addLastModifiedToFileCacheKey(true)
                .build()
        }
        // Lightweight hoisted tint placeholder behind opaque group icon; avoids secretly
        // composing & network-fetching all member avatars underneath.
        Box(modifier = modifier.background(tintGradientBrushFor(group.iconSpec.tint))) {
            AsyncImage(
                model = imageRequest,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        GroupSpecFallbackArtwork(
            group = group,
            currentUserUid = currentUserUid,
            modifier = modifier,
        )
    }
}

@Composable
private fun GroupSpecFallbackArtwork(
    group: FlashGroup,
    currentUserUid: String?,
    modifier: Modifier = Modifier,
) {
    val gradientBrush = tintGradientBrushFor(group.iconSpec.tint)

    when (val mark = group.iconSpec.mark) {
        is GroupIconMark.Symbol -> {
            Box(
                modifier = modifier.background(gradientBrush),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = symbolIdToImageVector(mark.symbolId),
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier
                        .padding(bottom = 12.dp)
                        .size(28.dp),
                )
            }
        }

        is GroupIconMark.Emoji -> {
            Box(
                modifier = modifier.background(gradientBrush),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = mark.emoji,
                    fontSize = 28.sp,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
        }

        GroupIconMark.Members -> {
            val roster = remember(group.members, group.phoneRoster, currentUserUid) {
                GroupMemberGridLayout.roster(group.phoneRoster?.people ?: group.members, excludingUid = currentUserUid)
            }
            if (roster.isEmpty()) {
                Box(
                    modifier = modifier.background(gradientBrush),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Group,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier
                            .padding(bottom = 12.dp)
                            .size(28.dp),
                    )
                }
            } else {
                val cols = GroupMemberGridLayout.columnsForCount(roster.size)
                val rows = cols
                Column(
                    modifier = modifier.background(Color(0xFF171717)),
                ) {
                    for (r in 0 until rows) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            for (c in 0 until cols) {
                                val member = roster.getOrNull(r * cols + c)
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .padding(0.5.dp)
                                        .background(if (member != null) Color(0xFF47546B) else Color(0xFF171717)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (member != null) {
                                        val avatar = AvatarUrlSecurity.sanitizeRemoteOrInlineAvatarUrl(member.avatarUrl)
                                        if (avatar != null) {
                                            AsyncImage(
                                                model = avatar,
                                                contentDescription = null,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            Text(
                                                text = GroupMemberGridLayout.initials(member.displayName),
                                                color = Color.White,
                                                fontSize = if (cols <= 2) 13.sp else 9.sp,
                                                fontWeight = FontWeight.Bold,
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        GroupIconMark.CustomPhoto -> {
            Box(
                modifier = modifier.background(gradientBrush),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Group,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.85f),
                    modifier = Modifier
                        .padding(bottom = 12.dp)
                        .size(28.dp),
                )
            }
        }
    }
}

@Composable
private fun GroupPageIndicatorDots(
    pageCount: Int,
    currentPageProvider: () -> Int,
    enabled: Boolean,
    onSelectPage: (Int) -> Unit,
    onScrubPage: (Int) -> Unit,
) {
    if (pageCount <= 0) return

    val currentPage = currentPageProvider()
    var barWidthPx by remember { mutableIntStateOf(0) }
    val latestOnScrub by rememberUpdatedState(onScrubPage)
    val latestEnabled by rememberUpdatedState(enabled)

    Box(
        modifier = Modifier
            .padding(top = 8.dp, bottom = 6.dp)
            .height(22.dp)
            .clip(CircleShape)
            .onSizeChanged { barWidthPx = it.width }
            .then(
                if (pageCount > 1) {
                    Modifier.pointerInput(pageCount) {
                        detectHorizontalDragGestures { change, _ ->
                            if (!latestEnabled) return@detectHorizontalDragGestures
                            change.consume()
                            val target = CameraTileGestureConfig.resolveScrubbedPage(
                                touchX = change.position.x,
                                totalWidth = barWidthPx.toFloat(),
                                pageCount = pageCount,
                            )
                            latestOnScrub(target)
                        }
                    }
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in 0 until pageCount) {
                val selected = index == currentPage
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) Color.White else Color.White.copy(alpha = 0.35f),
                        )
                        .semantics {
                            contentDescription = "Page ${index + 1} of $pageCount"
                        }
                        .clickable(
                            enabled = enabled && pageCount > 1,
                            role = Role.Tab,
                        ) {
                            onSelectPage(index)
                        },
                )
            }
        }
    }
}

@Composable
private fun EmptyCameraGroupsShelf(
    onCreateGroupClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "No groups yet",
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = "Create or join a group to tap and send.",
            color = Color.White.copy(alpha = 0.65f),
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(14.dp))
        Surface(
            modifier = Modifier
                .clip(EmptyGroupsButtonShape)
                .clickable(role = Role.Button, onClick = onCreateGroupClick),
            shape = EmptyGroupsButtonShape,
            color = FlashpaperColors.SurfaceElevatedDark,
            border = BorderStroke(0.75.dp, Color.White.copy(alpha = 0.18f)),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "Open Groups",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

private fun symbolIdToImageVector(symbolId: String): ImageVector = when (symbolId) {
    "person.2.fill" -> Icons.Rounded.Group
    "heart.fill" -> Icons.Rounded.Favorite
    "star.fill" -> Icons.Rounded.Star
    "flame.fill" -> Icons.Rounded.LocalFireDepartment
    "bolt.fill" -> Icons.Rounded.Bolt
    "house.fill" -> Icons.Rounded.Home
    "airplane" -> Icons.Rounded.Flight
    "music.note" -> Icons.Rounded.MusicNote
    "gamecontroller.fill" -> Icons.Rounded.SportsEsports
    "cup.and.saucer.fill" -> Icons.Rounded.LocalCafe
    "pawprint.fill" -> Icons.Rounded.Pets
    else -> Icons.Rounded.Group
}
