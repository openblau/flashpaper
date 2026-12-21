package com.joeblau.flashpaper.feature.saved

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NorthEast
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.GlassCircleSurface
import com.joeblau.flashpaper.core.design.GlassPillSurface
import com.joeblau.flashpaper.core.design.R as DesignR
import com.joeblau.flashpaper.core.model.FlashWeather
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.WeatherRepository
import com.joeblau.flashpaper.core.music.MusicUrlSecurity
import com.joeblau.flashpaper.core.music.PlaybackSong
import com.joeblau.flashpaper.core.music.SpotifyTrackId
import com.joeblau.flashpaper.core.music.YouTubeMusicTrackId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

private val TopVignetteBrush = Brush.verticalGradient(
    colors = listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent),
)
private val BottomVignetteBrush = Brush.verticalGradient(
    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f)),
)

enum class SavedTapExportState {
    IDLE,
    EXPORTING,
    EXPORTED,
}

data class SavedTapPagerUiState(
    val currentPage: Int = 0,
    val pausedPaths: Set<String> = emptySet(),
    val exportStates: Map<String, SavedTapExportState> = emptyMap(),
    val exportErrorMessage: String? = null,
    val pendingRemoveFile: File? = null,
    val removeErrorMessage: String? = null,
) {
    fun isPaused(file: File): Boolean = file.absolutePath in pausedPaths

    fun exportState(file: File): SavedTapExportState =
        exportStates[file.absolutePath] ?: SavedTapExportState.IDLE
}

/**
 * Pure-Kotlin state machine backing [SavedTapPagerScreen] so bidirectional snapshot navigation,
 * non-destructive gallery viewing, pause/resume, MediaStore export, music deep linking, and
 * confirmed heart removal are 100% deterministic and JVM unit-testable.
 */
class SavedTapPagerController(
    items: List<File>,
    initialIndex: Int,
    private val store: SavedTapRepository,
    private val exporter: SavedTapMediaExporter,
    private val haptics: HapticsEngine,
    private val exportScope: CoroutineScope? = null,
) {
    /** Immutable read-only snapshot independent of live inbox destructive swipes. */
    val snapshot: List<File> = items.toList()

    val safeInitialIndex: Int = if (snapshot.isEmpty()) {
        0
    } else {
        initialIndex.coerceIn(0, snapshot.lastIndex)
    }

    private var lastSettledPage: Int = safeInitialIndex
    private val pendingExportSnapshotGates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private val _uiState = MutableStateFlow(SavedTapPagerUiState(currentPage = safeInitialIndex))
    val uiState: StateFlow<SavedTapPagerUiState> = _uiState.asStateFlow()

    val currentItem: File?
        get() = snapshot.getOrNull(_uiState.value.currentPage)

    fun indexBefore(index: Int): Int? =
        (index - 1).takeIf { it in snapshot.indices }

    fun indexAfter(index: Int): Int? =
        (index + 1).takeIf { it in snapshot.indices }

    fun itemBefore(file: File): File? {
        val index = snapshot.indexOfFirst { it.absolutePath == file.absolutePath }
        return indexBefore(index)?.let(snapshot::get)
    }

    fun itemAfter(file: File): File? {
        val index = snapshot.indexOfFirst { it.absolutePath == file.absolutePath }
        return indexAfter(index)?.let(snapshot::get)
    }

    /**
     * Emits `.selection` haptic when a vertical swipe settles on a different page.
     * Never fires on initial page load and never consumes saved taps.
     */
    fun onPageSettled(page: Int) {
        if (page !in snapshot.indices) return
        if (page != lastSettledPage) {
            lastSettledPage = page
            haptics.play(HapticCue.SELECTION)
        }
        _uiState.update { state ->
            if (state.currentPage == page) state else state.copy(currentPage = page)
        }
    }

    fun onDismissRequested() {
        haptics.play(HapticCue.CANCEL)
    }

    fun toggleVideoPause(file: File) {
        if (!SavedTapMedia.isVideo(file)) return
        haptics.play(HapticCue.TAP)
        val path = file.absolutePath
        _uiState.update { state ->
            val next = LinkedHashSet(state.pausedPaths)
            if (!next.add(path)) {
                next.remove(path)
            }
            state.copy(pausedPaths = next)
        }
    }

    /**
     * Launches [exportToPhotos] on the container-provided [exportScope] when present (so dismissing
     * [SavedTapPagerScreen] or dragging away `CameraMenuSheet` cannot cancel a queued export),
     * falling back to [fallbackScope] only when no application-scoped [exportScope] was supplied.
     */
    fun launchExportToPhotos(file: File, fallbackScope: CoroutineScope): Job {
        val targetScope = exportScope ?: fallbackScope
        return targetScope.launch(start = CoroutineStart.UNDISPATCHED) {
            exportToPhotos(file)
        }
    }

    suspend fun exportToPhotos(file: File): Boolean {
        val path = file.absolutePath
        var accepted = false
        _uiState.update { state ->
            if (state.exportState(file) != SavedTapExportState.IDLE) {
                state
            } else {
                accepted = true
                state.copy(
                    exportStates = state.exportStates + (path to SavedTapExportState.EXPORTING),
                    exportErrorMessage = null,
                )
            }
        }
        if (!accepted) return false

        haptics.play(HapticCue.TAP)

        val snapshotGate = CompletableDeferred<Unit>()
        pendingExportSnapshotGates[path] = snapshotGate
        val storeGateRelease = (store as? SavedTapStore)?.acquireExportSnapshotGate(file)
        val released = AtomicBoolean(false)
        fun releaseSnapshotGate() {
            if (!released.compareAndSet(false, true)) return
            storeGateRelease?.invoke()
            snapshotGate.complete(Unit)
            pendingExportSnapshotGates.remove(path, snapshotGate)
        }

        val runExport: suspend () -> Result<Unit> = {
            try {
                exporter.exportToPhotos(file, onSourceCaptured = ::releaseSnapshotGate)
            } finally {
                releaseSnapshotGate()
            }
        }

        val result = if (exportScope != null) {
            exportScope.async(start = CoroutineStart.UNDISPATCHED) {
                runExport()
            }.await()
        } else {
            runExport()
        }
        return result.fold(
            onSuccess = {
                _uiState.update { state ->
                    state.copy(exportStates = state.exportStates + (path to SavedTapExportState.EXPORTED))
                }
                haptics.play(HapticCue.SUCCESS)
                true
            },
            onFailure = { error ->
                _uiState.update { state ->
                    state.copy(
                        exportStates = state.exportStates + (path to SavedTapExportState.IDLE),
                        exportErrorMessage = error.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: error.message?.takeIf { it.isNotBlank() }
                            ?: "Allow Flashpaper to save photos and videos, then try again.",
                    )
                }
                haptics.play(HapticCue.ERROR)
                false
            },
        )
    }

    fun dismissExportError() {
        if (_uiState.value.exportErrorMessage == null) return
        haptics.play(HapticCue.TAP)
        _uiState.update { state -> state.copy(exportErrorMessage = null) }
    }

    fun requestRemove(file: File) {
        if (_uiState.value.pendingRemoveFile != null) return
        haptics.play(HapticCue.WARNING)
        _uiState.update { state -> state.copy(pendingRemoveFile = file) }
    }

    fun cancelRemove() {
        if (_uiState.value.pendingRemoveFile == null) return
        haptics.play(HapticCue.CANCEL)
        _uiState.update { state -> state.copy(pendingRemoveFile = null) }
    }

    /**
     * Removes the pending tap from [store] only. Returns the removed [File] on success so the
     * host screen can refresh the grid and dismiss the pager (1:1 Apple gallery parity).
     */
    suspend fun confirmRemove(): File? {
        val target = _uiState.value.pendingRemoveFile ?: return null
        _uiState.update { state -> state.copy(pendingRemoveFile = null) }

        // Wait until any in-flight export for this tap has secured its bytes/hard-link snapshot
        // before unlinking the saved copy (F201).
        pendingExportSnapshotGates[target.absolutePath]?.await()

        val result = store.remove(target)
        return result.fold(
            onSuccess = {
                haptics.play(HapticCue.SELECTION)
                target
            },
            onFailure = { error ->
                haptics.play(HapticCue.ERROR)
                _uiState.update { state ->
                    state.copy(
                        removeErrorMessage = error.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: error.message?.takeIf { it.isNotBlank() }
                            ?: "Unable to remove saved tap.",
                    )
                }
                null
            },
        )
    }

    fun dismissRemoveError() {
        if (_uiState.value.removeErrorMessage == null) return
        _uiState.update { state -> state.copy(removeErrorMessage = null) }
    }

    fun onSongPillTap(metadata: PlaybackMetadata, openUrl: (String) -> Boolean): Boolean {
        val url = SavedTapPagerFormatting.resolveMusicDeepLinkUrl(metadata) ?: return false
        haptics.play(HapticCue.TAP)
        val opened = runCatching { openUrl(url) }.getOrDefault(false)
        if (!opened) {
            haptics.play(HapticCue.ERROR)
        }
        return opened
    }

    companion object {
        const val REMOVE_CONFIRM_TITLE: String = "Remove from Saved Taps?"
        const val REMOVE_CONFIRM_MESSAGE: String =
            "This removes the copy in Flashpaper. Anything saved to Photos stays there."
        const val REMOVE_ERROR_TITLE: String = "Couldn’t Remove Tap"
        const val EXPORT_ERROR_TITLE: String = "Couldn’t Save to Photos"
    }
}

object SavedTapPagerFormatting {
    private val FAHRENHEIT_COUNTRIES = setOf("US", "BS", "BZ", "KY", "PW")
    private val IMPERIAL_DISTANCE_COUNTRIES = setOf("US", "LR", "MM")

    fun buildSenderHeader(metadata: PlaybackMetadata?): String? {
        if (metadata == null) return null
        val parts = listOfNotNull(
            AndroidSavedTapPreviewLoader.sanitizeSenderName(metadata.senderName),
            AndroidSavedTapPreviewLoader.sanitizeSenderName(metadata.groupName),
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString(separator = " · ")
    }

    fun resolveMusicDeepLinkUrl(metadata: PlaybackMetadata): String? {
        val rawUrl = metadata.musicUrl?.trim()?.takeIf { it.isNotEmpty() }
        if (rawUrl != null) {
            // musicUrl arrives from the sender's tap metadata: only canonical track destinations
            // rebuilt from a validated ID (or a validated legacy YouTube Music search URL rebuilt
            // from title + artist) are opened, never the raw string.
            SpotifyTrackId.fromLink(rawUrl)?.let { return it.url }
            YouTubeMusicTrackId.fromLink(rawUrl)?.let { return it.url }
            val appleCatalogId = rawUrl.takeIf { id -> id.all { it in '0'..'9' } }?.toLongOrNull()
            if (appleCatalogId != null && appleCatalogId > 0L) {
                return "https://music.apple.com/song/$appleCatalogId"
            }
            if (MusicUrlSecurity.isAllowedYouTubeMusicDestinationUrl(rawUrl)) {
                val title = metadata.musicTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val artist = metadata.musicArtist?.trim()?.takeIf { it.isNotEmpty() }
                return PlaybackSong.buildYouTubeMusicSearchUrl(title = title, artist = artist)
            }
            return null
        }

        val title = metadata.musicTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val artist = metadata.musicArtist?.trim()?.takeIf { it.isNotEmpty() }
        return when (metadata.musicProvider) {
            MusicProviderType.SPOTIFY -> {
                val query = listOfNotNull(title, artist).joinToString(" ")
                "https://open.spotify.com/search/${MusicUrlSecurity.percentEncodeQueryValue(query)}"
            }
            else -> PlaybackSong.buildYouTubeMusicSearchUrl(title = title, artist = artist)
        }
    }

    fun formatFooterLines(
        metadata: PlaybackMetadata,
        weather: FlashWeather?,
        viewerLocation: Pair<Double, Double>?,
        locale: Locale = Locale.getDefault(),
        nowEpochMs: Long = System.currentTimeMillis(),
    ): Pair<String?, String> {
        val distanceMeters = if (metadata.hasExactLocation && viewerLocation != null) {
            Formatters.haversineMeters(
                lat1 = viewerLocation.first,
                lon1 = viewerLocation.second,
                lat2 = metadata.latitude!!,
                lon2 = metadata.longitude!!,
            )
        } else {
            null
        }
        val country = locale.country.uppercase(Locale.US)
        val useFahrenheit = country in FAHRENHEIT_COUNTRIES
        val useImperial = country in IMPERIAL_DISTANCE_COUNTRIES
        val sanitizedPlace = if (metadata.hasExactLocation) {
            AndroidSavedTapPreviewLoader.sanitizeSenderName(metadata.placeName)
        } else {
            null
        }

        return Formatters.formatPlaybackFooterLines(
            activity = metadata.activity,
            placeName = sanitizedPlace,
            weather = weather,
            distanceMeters = distanceMeters,
            capturedAtEpochMs = metadata.capturedAtEpochMs,
            useFahrenheit = useFahrenheit,
            useImperialDistance = useImperial,
            nowEpochMs = nowEpochMs,
        )
    }
}

/**
 * Full-screen vertical saved-taps pager mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Saved/SavedTapPager.swift` and
 * `PlaybackViewController.swift` (`.gallery` source) 1:1.
 *
 * - Read-only snapshot independent of the live inbox and its destructive swipes.
 * - Full-screen black background with vertical paging.
 * - Emits `.selection` haptic when a vertical page swipe settles without consuming taps.
 * - Video pages loop seamlessly via ExoPlayer with first-frame preload and tap-anywhere
 *   pause/resume showing a centered `58.dp` white play-circle overlay.
 * - Top-left Close (`xmark`, `.cancel` haptic), bottom-left Export to MediaStore
 *   (green checkmark + `.success` haptic), optional center Music pill for videos,
 *   bottom-right filled pink Heart prompting destructive confirmation before removing
 *   and refreshing the grid, and bottom Location/Weather/Time glass footer.
 */
@Composable
fun SavedTapPagerScreen(
    items: List<File>,
    initialIndex: Int,
    store: SavedTapRepository,
    haptics: HapticsEngine,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    previewLoader: SavedTapPreviewLoader? = null,
    mediaExporter: SavedTapMediaExporter? = null,
    weatherRepository: WeatherRepository? = null,
    viewerLocation: Pair<Double, Double>? = null,
    onOpenMusicUrl: ((String) -> Boolean)? = null,
    onRemoved: (File) -> Unit = {},
    exportScope: CoroutineScope? = null,
) {
    val context = LocalContext.current
    val resolvedPreviewLoader = remember(previewLoader) {
        previewLoader ?: AndroidSavedTapPreviewLoader()
    }
    val resolvedExporter = remember(mediaExporter, context) {
        mediaExporter ?: AndroidMediaStoreExporter(context.applicationContext)
    }

    val controller = remember(items, initialIndex, store, resolvedExporter, haptics, exportScope) {
        SavedTapPagerController(
            items = items,
            initialIndex = initialIndex,
            store = store,
            exporter = resolvedExporter,
            haptics = haptics,
            exportScope = exportScope,
        )
    }
    val uiState by controller.uiState.collectAsStateWithLifecycle()
    val coroutineScope = rememberCoroutineScope()

    if (controller.snapshot.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    // rememberPagerState is saveable and ignores later initialPage values, so key it to the
    // session: a new (items, initialIndex) request must open at its own page, never inherit the
    // previous session's page while this screen stays composed (e.g. during an exit animation).
    val pagerState = key(items, initialIndex) {
        rememberPagerState(
            initialPage = controller.safeInitialIndex,
            pageCount = { controller.snapshot.size },
        )
    }
    val lifecycleOwner = LocalLifecycleOwner.current

    // Single shared ExoPlayer hoisted at pager level (eliminates 3 concurrent hardware MediaCodec
    // decoders for adjacent offscreen pages). Created lazily only when the snapshot has a video.
    val hasAnyVideo = remember(controller.snapshot) {
        controller.snapshot.any { SavedTapMedia.isVideo(it) }
    }
    val sharedPlayer = remember(context, hasAnyVideo) {
        if (hasAnyVideo) {
            ExoPlayer.Builder(context.applicationContext).build().apply {
                repeatMode = Player.REPEAT_MODE_ONE
            }
        } else {
            null
        }
    }
    DisposableEffect(sharedPlayer) {
        onDispose {
            sharedPlayer?.release()
        }
    }

    var isResumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner, sharedPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    isResumed = false
                    sharedPlayer?.pause()
                }
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val currentPageFile = controller.snapshot.getOrNull(pagerState.currentPage)
    val isCurrentFileVideo = currentPageFile != null && SavedTapMedia.isVideo(currentPageFile)
    val isCurrentFilePaused = currentPageFile != null && uiState.isPaused(currentPageFile)
    var loadedVideoPath by remember(sharedPlayer) { mutableStateOf<String?>(null) }

    LaunchedEffect(sharedPlayer, currentPageFile?.absolutePath, isCurrentFileVideo, isCurrentFilePaused, isResumed) {
        val player = sharedPlayer ?: return@LaunchedEffect
        if (currentPageFile != null && isCurrentFileVideo) {
            val path = currentPageFile.absolutePath
            if (loadedVideoPath != path) {
                loadedVideoPath = path
                player.setMediaItem(MediaItem.fromUri(Uri.fromFile(currentPageFile)))
                player.prepare()
                player.seekTo(0L)
            }
            if (isResumed && !isCurrentFilePaused) {
                player.playWhenReady = true
                player.play()
            } else {
                player.playWhenReady = false
                player.pause()
            }
        } else {
            player.playWhenReady = false
            player.pause()
        }
    }

    // Emit .selection haptic ONLY on settled vertical page turns without intercepting touches.
    LaunchedEffect(pagerState, controller) {
        snapshotFlow { pagerState.settledPage }
            .distinctUntilChanged()
            .collect { settled ->
                controller.onPageSettled(settled)
            }
    }

    BackHandler {
        controller.onDismissRequested()
        onDismiss()
    }

    val defaultOpenMusicUrl: (String) -> Boolean = remember(context) {
        { url ->
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark),
    ) {
        VerticalPager(
            state = pagerState,
            beyondViewportPageCount = 1,
            key = { page -> controller.snapshot[page].absolutePath },
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val file = controller.snapshot[page]
            val isCurrentPage = pagerState.currentPage == page

            SavedTapGalleryPage(
                file = file,
                sharedPlayer = sharedPlayer,
                isCurrentPage = isCurrentPage,
                isPaused = uiState.isPaused(file),
                exportState = uiState.exportState(file),
                previewLoader = resolvedPreviewLoader,
                weatherRepository = weatherRepository,
                viewerLocation = viewerLocation,
                onDismiss = {
                    controller.onDismissRequested()
                    onDismiss()
                },
                onToggleVideoPause = { controller.toggleVideoPause(file) },
                onExport = {
                    controller.launchExportToPhotos(file, fallbackScope = coroutineScope)
                },
                onRequestRemove = { controller.requestRemove(file) },
                onOpenMusic = { metadata ->
                    controller.onSongPillTap(metadata, onOpenMusicUrl ?: defaultOpenMusicUrl)
                },
            )
        }

        // Confirm remove from Saved Taps dialog.
        if (uiState.pendingRemoveFile != null) {
            AlertDialog(
                onDismissRequest = controller::cancelRemove,
                title = { Text(text = SavedTapPagerController.REMOVE_CONFIRM_TITLE) },
                text = { Text(text = SavedTapPagerController.REMOVE_CONFIRM_MESSAGE) },
                dismissButton = {
                    TextButton(onClick = controller::cancelRemove) {
                        Text(text = "Cancel")
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            coroutineScope.launch {
                                val removed = controller.confirmRemove()
                                if (removed != null) {
                                    onRemoved(removed)
                                    onDismiss()
                                }
                            }
                        },
                    ) {
                        Text(
                            text = "Remove",
                            color = FlashpaperColors.RecordCrimson,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
            )
        }

        // Remove error dialog.
        val removeError = uiState.removeErrorMessage
        if (removeError != null) {
            AlertDialog(
                onDismissRequest = controller::dismissRemoveError,
                title = { Text(text = SavedTapPagerController.REMOVE_ERROR_TITLE) },
                text = { Text(text = removeError) },
                confirmButton = {
                    TextButton(onClick = controller::dismissRemoveError) {
                        Text(text = "OK")
                    }
                },
            )
        }

        // Export error dialog.
        val exportError = uiState.exportErrorMessage
        if (exportError != null) {
            AlertDialog(
                onDismissRequest = controller::dismissExportError,
                title = { Text(text = SavedTapPagerController.EXPORT_ERROR_TITLE) },
                text = { Text(text = exportError) },
                confirmButton = {
                    TextButton(onClick = controller::dismissExportError) {
                        Text(text = "OK")
                    }
                },
            )
        }
    }
}

@Composable
private fun SavedTapGalleryPage(
    file: File,
    sharedPlayer: ExoPlayer?,
    isCurrentPage: Boolean,
    isPaused: Boolean,
    exportState: SavedTapExportState,
    previewLoader: SavedTapPreviewLoader,
    weatherRepository: WeatherRepository?,
    viewerLocation: Pair<Double, Double>?,
    onDismiss: () -> Unit,
    onToggleVideoPause: () -> Unit,
    onExport: () -> Unit,
    onRequestRemove: () -> Unit,
    onOpenMusic: (PlaybackMetadata) -> Unit,
) {
    val isVideo = remember(file.absolutePath) { SavedTapMedia.isVideo(file) }
    var metadata by remember(file.absolutePath) { mutableStateOf<PlaybackMetadata?>(null) }
    var weather by remember(file.absolutePath) { mutableStateOf<FlashWeather?>(null) }
    var photoBitmap by remember(file.absolutePath, previewLoader) {
        mutableStateOf(if (isVideo) null else previewLoader.getCachedFullPhoto(file))
    }
    var firstFrameBitmap by remember(file.absolutePath, previewLoader) {
        mutableStateOf(if (isVideo) previewLoader.getCachedCardPreview(file)?.thumbnail else null)
    }

    LaunchedEffect(file.absolutePath, previewLoader) {
        coroutineScope {
            val metadataDeferred = async { previewLoader.loadPlaybackMetadata(file) }
            val mediaDeferred = async {
                if (isVideo) {
                    previewLoader.loadCardPreview(file).thumbnail
                } else {
                    previewLoader.loadFullPhoto(file)
                }
            }
            metadata = metadataDeferred.await()
            val loadedBitmap = mediaDeferred.await()
            if (isVideo) {
                firstFrameBitmap = loadedBitmap
            } else {
                photoBitmap = loadedBitmap
            }
        }
    }

    LaunchedEffect(metadata?.weatherArea, metadata?.capturedAtEpochMs, weatherRepository) {
        val currentMeta = metadata ?: return@LaunchedEffect
        val area = currentMeta.weatherArea ?: return@LaunchedEffect
        val repo = weatherRepository ?: return@LaunchedEffect
        weather = repo.lookupHourlyWeather(area, currentMeta.capturedAtEpochMs).getOrNull()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(FlashpaperColors.BackgroundDark),
    ) {
        // 1. Media layer (video or photo).
        if (isVideo) {
            SavedTapVideoSurface(
                sharedPlayer = sharedPlayer,
                firstFrame = firstFrameBitmap,
                isCurrentPage = isCurrentPage,
                isPaused = isPaused,
                onTogglePause = onToggleVideoPause,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            val photoImageBitmap = remember(photoBitmap) { photoBitmap?.asImageBitmap() }
            if (photoImageBitmap != null) {
                Image(
                    bitmap = photoImageBitmap,
                    contentDescription = "Saved photo",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Subtle top & bottom vignettes for control legibility over bright scenes.
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .height(120.dp)
                .background(TopVignetteBrush),
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(180.dp)
                .background(BottomVignetteBrush),
        )

        // 2. Top chrome: Close (xmark) + centered floating sender/group header.
        val senderHeader = remember(metadata) {
            SavedTapPagerFormatting.buildSenderHeader(metadata)
        }
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(top = 4.dp, start = 20.dp, end = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlassCircleSurface(
                size = 48.dp,
                modifier = Modifier
                    .semantics {
                        contentDescription = "Back to Saved Taps"
                        role = Role.Button
                    }
                    .clickable(onClick = onDismiss),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                if (senderHeader != null) {
                    Text(
                        text = senderHeader,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.SemiBold,
                            shadow = Shadow(
                                color = Color.Black.copy(alpha = 0.65f),
                                offset = Offset(0f, 1.5f),
                                blurRadius = 6f,
                            ),
                        ),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Symmetric right placeholder to keep sender header centered.
            Spacer(modifier = Modifier.size(48.dp))
        }

        // 3. Bottom controls: Export | Optional Song Pill | Heart + Location/Weather Footer.
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Export to MediaStore button.
                val exportLabel = if (exportState == SavedTapExportState.EXPORTED) {
                    "Saved to Photos"
                } else {
                    "Save to Photos"
                }
                GlassCircleSurface(
                    size = 48.dp,
                    modifier = Modifier
                        .semantics {
                            contentDescription = exportLabel
                            role = Role.Button
                        }
                        .clickable(
                            enabled = exportState == SavedTapExportState.IDLE,
                            onClick = onExport,
                        ),
                ) {
                    when (exportState) {
                        SavedTapExportState.IDLE -> {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(22.dp),
                            )
                        }

                        SavedTapExportState.EXPORTING -> {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = Color.White,
                                modifier = Modifier.size(20.dp),
                            )
                        }

                        SavedTapExportState.EXPORTED -> {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                tint = FlashpaperColors.ExportSuccessGreen,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                }

                // Optional Current Song pill (videos only).
                val currentMeta = metadata
                val resolvedMusicUrl = remember(currentMeta) {
                    currentMeta?.let(SavedTapPagerFormatting::resolveMusicDeepLinkUrl)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 12.dp),
                ) {
                    if (isVideo && currentMeta != null && currentMeta.hasMusic && resolvedMusicUrl != null) {
                        SavedTapSongPill(
                            metadata = currentMeta,
                            onClick = { onOpenMusic(currentMeta) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // Filled pink Heart button prompting destructive confirmation.
                GlassCircleSurface(
                    size = 48.dp,
                    modifier = Modifier
                        .semantics {
                            contentDescription = "Remove from Saved Taps"
                            role = Role.Button
                        }
                        .clickable(onClick = onRequestRemove),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Favorite,
                        contentDescription = null,
                        tint = FlashpaperColors.SavedHeartPink,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            // Location / Activity / Weather / Time glass footer.
            val currentMeta = metadata
            if (currentMeta != null) {
                val (topLine, bottomLine) = remember(currentMeta, weather, viewerLocation) {
                    SavedTapPagerFormatting.formatFooterLines(
                        metadata = currentMeta,
                        weather = weather,
                        viewerLocation = viewerLocation,
                    )
                }
                if (topLine != null || bottomLine.isNotBlank()) {
                    Spacer(modifier = Modifier.height(16.dp))
                    SavedTapFooterPill(
                        topLine = topLine,
                        bottomLine = bottomLine,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun SavedTapVideoSurface(
    sharedPlayer: ExoPlayer?,
    firstFrame: Bitmap?,
    isCurrentPage: Boolean,
    isPaused: Boolean,
    onTogglePause: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val firstFrameImageBitmap = remember(firstFrame) { firstFrame?.asImageBitmap() }

    Box(modifier = modifier) {
        // First-frame placeholder renders on offscreen adjacent pages and prevents black flashes.
        if (firstFrameImageBitmap != null) {
            Image(
                bitmap = firstFrameImageBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Bind PlayerView ONLY on the active page using the single hoisted ExoPlayer.
        if (isCurrentPage && sharedPlayer != null) {
            AndroidView(
                factory = { viewContext ->
                    PlayerView(viewContext).apply {
                        useController = false
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                        keepScreenOn = !isPaused
                        player = sharedPlayer
                    }
                },
                update = { playerView ->
                    if (playerView.player !== sharedPlayer) {
                        playerView.player = sharedPlayer
                    }
                    playerView.keepScreenOn = isCurrentPage && !isPaused
                },
                onRelease = { playerView ->
                    playerView.keepScreenOn = false
                    if (playerView.player === sharedPlayer) {
                        playerView.player = null
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Tap-anywhere video pause/resume surface without consuming vertical pager drags.
        val pauseLabel = if (isPaused) "Play video" else "Pause video"
        Box(
            modifier = Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription = pauseLabel
                    role = Role.Button
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onTogglePause,
                ),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedVisibility(
                visible = isPaused,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayCircle,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.90f),
                    modifier = Modifier.size(58.dp),
                )
            }
        }
    }
}

@Composable
private fun SavedTapSongPill(
    metadata: PlaybackMetadata,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = metadata.musicTitle.orEmpty()
    val artist = metadata.musicArtist?.takeIf { it.isNotBlank() }
    val accessibilityText = listOfNotNull(title.takeIf { it.isNotBlank() }, artist).joinToString(", ")

    GlassPillSurface(
        cornerRadius = 16.dp,
        fillColor = Color.Black.copy(alpha = 0.32f),
        modifier = modifier
            .height(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = accessibilityText
                role = Role.Button
            }
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.Black.copy(alpha = 0.22f)),
                contentAlignment = Alignment.Center,
            ) {
                when (metadata.musicProvider) {
                    MusicProviderType.SPOTIFY -> {
                        Image(
                            painter = painterResource(id = DesignR.drawable.provider_spotify),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    MusicProviderType.YOUTUBE_MUSIC -> {
                        Image(
                            painter = painterResource(id = DesignR.drawable.ic_youtube_music),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(28.dp),
                        )
                    }

                    else -> {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (artist != null) {
                    Text(
                        text = artist,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            Icon(
                imageVector = Icons.Rounded.NorthEast,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

@Composable
private fun SavedTapFooterPill(
    topLine: String?,
    bottomLine: String,
    modifier: Modifier = Modifier,
) {
    val primaryText = topLine ?: bottomLine
    val secondaryText = if (topLine != null) bottomLine.takeIf { it.isNotBlank() } else null
    val accessibilityText = listOfNotNull(primaryText.takeIf { it.isNotBlank() }, secondaryText).joinToString(", ")

    GlassPillSurface(
        cornerRadius = 18.dp,
        modifier = modifier
            .height(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = accessibilityText
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = primaryText,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (secondaryText != null) {
                Text(
                    text = secondaryText,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
