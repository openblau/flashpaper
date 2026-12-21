package com.joeblau.flashpaper.feature.saved

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.joeblau.flashpaper.core.design.EmptyDataView
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.model.Formatters
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.SavedTapRepository
import com.joeblau.flashpaper.core.model.WeatherRepository
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * Navigation route entrypoint for `:app` wiring of the Saved Taps gallery, Edit Mode,
 * and integrated full-screen vertical [SavedTapPagerScreen].
 */
@Composable
fun SavedTapsRoute(
    store: SavedTapRepository,
    haptics: HapticsEngine,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    previewLoader: SavedTapPreviewLoader? = null,
    mediaExporter: SavedTapMediaExporter? = null,
    weatherRepository: WeatherRepository? = null,
    viewerLocation: Pair<Double, Double>? = null,
    onOpenMusicUrl: ((String) -> Boolean)? = null,
    onOpenPager: ((items: List<File>, initialIndex: Int) -> Unit)? = null,
    exportScope: CoroutineScope? = null,
    onBusyChanged: (Boolean) -> Unit = {},
) {
    val factory = remember(store, haptics, exportScope) {
        SavedTapsViewModel.factory(
            store = store,
            haptics = haptics,
            deletionScope = exportScope,
        )
    }
    // Key the ViewModel to the account-scoped store so the list and the pager it opens always
    // share one store, even if the store changes while this back-stack entry stays alive.
    val viewModel: SavedTapsViewModel = viewModel(key = savedTapsViewModelKey(store), factory = factory)

    SavedTapsScreen(
        viewModel = viewModel,
        store = store,
        haptics = haptics,
        onNavigateBack = onNavigateBack,
        modifier = modifier,
        previewLoader = previewLoader,
        mediaExporter = mediaExporter,
        weatherRepository = weatherRepository,
        viewerLocation = viewerLocation,
        onOpenMusicUrl = onOpenMusicUrl,
        onOpenPager = onOpenPager,
        exportScope = exportScope,
        onBusyChanged = onBusyChanged,
    )
}

internal fun savedTapsViewModelKey(store: SavedTapRepository): String =
    "saved_taps_" + ((store as? SavedTapStore)?.directory?.absolutePath ?: System.identityHashCode(store).toString())

/**
 * Saved Taps segmented gallery & Edit Mode screen mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Saved/SavedTapsViewController.swift`
 * (Issues #58 & #77) 1:1.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SavedTapsScreen(
    viewModel: SavedTapsViewModel,
    store: SavedTapRepository,
    haptics: HapticsEngine,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
    previewLoader: SavedTapPreviewLoader? = null,
    mediaExporter: SavedTapMediaExporter? = null,
    weatherRepository: WeatherRepository? = null,
    viewerLocation: Pair<Double, Double>? = null,
    onOpenMusicUrl: ((String) -> Boolean)? = null,
    onOpenPager: ((items: List<File>, initialIndex: Int) -> Unit)? = null,
    exportScope: CoroutineScope? = null,
    onBusyChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val resolvedPreviewLoader = remember(previewLoader) {
        previewLoader ?: AndroidSavedTapPreviewLoader()
    }
    val resolvedExporter = remember(mediaExporter, context) {
        mediaExporter ?: AndroidMediaStoreExporter(context)
    }

    val uiStateState = viewModel.uiState.collectAsStateWithLifecycle()
    val uiState = uiStateState.value
    val selectedPathsState = remember(uiStateState) {
        derivedStateOf { uiStateState.value.selectedPaths }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val gridState = rememberLazyGridState()

    // Initial load & lifecycle parity with Apple's viewWillAppear / viewWillDisappear.
    LaunchedEffect(viewModel) {
        viewModel.reload()
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> viewModel.reload()
                Lifecycle.Event.ON_STOP -> viewModel.onScreenDisappear()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onScreenDisappear()
        }
    }

    // Jump scroll offset to top when switching between Videos and Photos.
    LaunchedEffect(uiState.selectedTab) {
        gridState.scrollToItem(0)
    }

    // If caller manages navigation to pager externally, hand off the session cleanly.
    val activePager = uiState.activePager
    LaunchedEffect(activePager, onOpenPager) {
        if (activePager != null && onOpenPager != null) {
            onOpenPager(activePager.items, activePager.initialIndex)
            viewModel.dismissPager(shouldReload = false)
        }
    }

    val latestOnBusyChanged by rememberUpdatedState(onBusyChanged)
    LaunchedEffect(uiState.isDeleting) {
        latestOnBusyChanged(uiState.isDeleting)
    }
    DisposableEffect(Unit) {
        onDispose { latestOnBusyChanged(false) }
    }

    // System back exits edit mode cleanly and blocks popping the screen while batch deletion runs (F225).
    BackHandler(enabled = (uiState.isEditing || uiState.isDeleting) && activePager == null) {
        if (!uiState.isDeleting) {
            viewModel.exitEditMode()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                CenterAlignedTopAppBar(
                    colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background,
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                        navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (uiState.isEditing) {
                                    viewModel.exitEditMode()
                                } else {
                                    viewModel.onScreenDisappear()
                                    onNavigateBack()
                                }
                            },
                            enabled = !uiState.isDeleting,
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    },
                    title = {
                        if (uiState.showSegmentedToggle) {
                            SavedTapsSegmentedControl(
                                selectedTab = uiState.selectedTab,
                                enabled = uiState.isSegmentedToggleEnabled,
                                onSelectTab = viewModel::selectTab,
                            )
                        } else {
                            Text(
                                text = uiState.headerTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    actions = {
                        if (uiState.showEditButton) {
                            TextButton(
                                onClick = viewModel::toggleEditMode,
                                enabled = uiState.isEditButtonEnabled,
                            ) {
                                Text(
                                    text = uiState.editButtonLabel,
                                    color = if (uiState.isEditButtonEnabled) {
                                        FlashpaperColors.SelectionBlue
                                    } else {
                                        FlashpaperColors.SelectionBlue.copy(alpha = 0.4f)
                                    },
                                    fontWeight = if (uiState.isEditing) FontWeight.SemiBold else FontWeight.Medium,
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                AnimatedVisibility(
                    visible = uiState.showBottomToolbar,
                    enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
                    exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
                ) {
                    SavedTapsEditToolbar(
                        selectAllLabel = uiState.selectAllButtonLabel,
                        isSelectAllEnabled = !uiState.isDeleting && uiState.visibleItems.isNotEmpty(),
                        isDeleteEnabled = uiState.isDeleteButtonEnabled,
                        onToggleSelectAll = viewModel::toggleSelectAll,
                        onDeleteSelected = viewModel::requestDeleteSelected,
                    )
                }
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when {
                    uiState.loadErrorMessage != null -> {
                        EmptyDataView(
                            icon = Icons.Rounded.ErrorOutline,
                            title = SavedTapsViewModel.LOAD_ERROR_TITLE,
                            subtitle = uiState.loadErrorMessage,
                        )
                    }

                    uiState.isEmpty -> {
                        EmptyDataView(
                            icon = Icons.Rounded.FavoriteBorder,
                            title = SavedTapsViewModel.EMPTY_TITLE,
                            subtitle = SavedTapsViewModel.EMPTY_BODY,
                        )
                    }

                    else -> {
                        SavedTapsGrid(
                            items = uiState.visibleItems,
                            isEditing = uiState.isEditing,
                            interactionEnabled = uiState.isGridInteractionEnabled,
                            selectedPathsState = selectedPathsState,
                            gridState = gridState,
                            previewLoader = resolvedPreviewLoader,
                            onCardClick = viewModel::onCardClick,
                            onContextDelete = viewModel::requestContextDelete,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        // Destructive delete confirmation dialog (single long-press or multi-select batch).
        val pendingDelete = uiState.pendingDelete
        if (pendingDelete != null) {
            AlertDialog(
                onDismissRequest = viewModel::cancelPendingDelete,
                title = { Text(text = pendingDelete.title) },
                text = { Text(text = pendingDelete.message) },
                dismissButton = {
                    TextButton(onClick = viewModel::cancelPendingDelete) {
                        Text(text = "Cancel")
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.confirmDelete() }) {
                        Text(
                            text = "Delete",
                            color = FlashpaperColors.RecordCrimson,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                },
            )
        }

        // Partial/total deletion failure dialog.
        val deleteError = uiState.deleteErrorMessage
        if (deleteError != null) {
            AlertDialog(
                onDismissRequest = viewModel::dismissDeleteError,
                title = { Text(text = SavedTapsViewModel.DELETE_ERROR_TITLE) },
                text = { Text(text = deleteError) },
                confirmButton = {
                    TextButton(onClick = viewModel::dismissDeleteError) {
                        Text(text = "OK")
                    }
                },
            )
        }

        // Integrated full-screen vertical SavedTapPager when not delegated externally.
        // Retain last non-null session while AnimatedVisibility exits so closing smoothly fades out.
        var retainedPager by remember { mutableStateOf<SavedTapsPagerSession?>(null) }
        val showPager = activePager != null && onOpenPager == null
        if (showPager) {
            retainedPager = activePager
        }
        val latestActivePager by rememberUpdatedState(activePager)

        AnimatedVisibility(
            visible = showPager,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            val pagerSession = retainedPager
            if (pagerSession != null) {
                DisposableEffect(Unit) {
                    onDispose {
                        if (latestActivePager == null) {
                            retainedPager = null
                        }
                    }
                }
                SavedTapPagerScreen(
                    items = pagerSession.items,
                    initialIndex = pagerSession.initialIndex,
                    store = store,
                    haptics = haptics,
                    previewLoader = resolvedPreviewLoader,
                    mediaExporter = resolvedExporter,
                    weatherRepository = weatherRepository,
                    viewerLocation = viewerLocation,
                    onOpenMusicUrl = onOpenMusicUrl,
                    exportScope = exportScope,
                    onDismiss = { viewModel.dismissPager(shouldReload = true) },
                )
            }
        }
    }
}

private object SavedTapsGridCells : GridCells {
    override fun Density.calculateCrossAxisCellSizes(availableSize: Int, spacing: Int): List<Int> {
        val fullWidthDp = availableSize.toDp().value + 24f
        val (columns, _) = Formatters.calculateGridMetrics(
            availableWidthDp = fullWidthDp,
            outerPaddingDp = 12f,
            spacingDp = 6f,
            minColumns = 3,
            idealCellWidthDp = 150f,
        )
        val totalSpacing = spacing * (columns - 1)
        val spaceWithoutSpacing = (availableSize - totalSpacing).coerceAtLeast(0)
        val baseSize = spaceWithoutSpacing / columns
        val remainder = spaceWithoutSpacing % columns
        return List(columns) { index -> baseSize + if (index < remainder) 1 else 0 }
    }
}

@Composable
private fun SavedTapsGrid(
    items: List<File>,
    isEditing: Boolean,
    interactionEnabled: Boolean,
    selectedPathsState: State<Set<String>>,
    gridState: LazyGridState,
    previewLoader: SavedTapPreviewLoader,
    onCardClick: (File) -> Unit,
    onContextDelete: (File) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyVerticalGrid(
        columns = SavedTapsGridCells,
        state = gridState,
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        userScrollEnabled = interactionEnabled,
        modifier = modifier,
    ) {
        items(
            items = items,
            key = { file -> file.absolutePath },
            contentType = { file -> if (SavedTapMedia.isVideo(file)) "video" else "photo" },
        ) { file ->
            val isSelected by remember(file.absolutePath, isEditing) {
                derivedStateOf { isEditing && file.absolutePath in selectedPathsState.value }
            }
            val onClick = remember(file.absolutePath, onCardClick) { { onCardClick(file) } }
            val onDelete = remember(file.absolutePath, onContextDelete) { { onContextDelete(file) } }
            SavedTapCard(
                file = file,
                isEditing = isEditing,
                isSelected = isSelected,
                interactionEnabled = interactionEnabled,
                previewLoader = previewLoader,
                onClick = onClick,
                onContextDelete = onDelete,
            )
        }
    }
}

@Composable
private fun SavedTapsSegmentedControl(
    selectedTab: SavedTapsTab,
    enabled: Boolean,
    onSelectTab: (SavedTapsTab) -> Unit,
    modifier: Modifier = Modifier,
) {
    val containerShape = RoundedCornerShape(10.dp)
    val segmentShape = RoundedCornerShape(8.dp)

    Surface(
        modifier = modifier
            .widthIn(min = 176.dp, max = 216.dp)
            .height(34.dp),
        shape = containerShape,
        color = FlashpaperColors.SurfaceElevatedDark,
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SavedTapsSegmentItem(
                label = "Videos",
                isSelected = selectedTab == SavedTapsTab.VIDEOS,
                enabled = enabled,
                shape = segmentShape,
                onClick = { onSelectTab(SavedTapsTab.VIDEOS) },
                modifier = Modifier.weight(1f),
            )
            SavedTapsSegmentItem(
                label = "Photos",
                isSelected = selectedTab == SavedTapsTab.PHOTOS,
                enabled = enabled,
                shape = segmentShape,
                onClick = { onSelectTab(SavedTapsTab.PHOTOS) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SavedTapsSegmentItem(
    label: String,
    isSelected: Boolean,
    enabled: Boolean,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val backgroundColor = if (isSelected) {
        Color.White.copy(alpha = 0.22f)
    } else {
        Color.Transparent
    }
    val textColor = when {
        !enabled -> Color.White.copy(alpha = 0.35f)
        isSelected -> Color.White
        else -> Color.White.copy(alpha = 0.72f)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clip(shape)
            .background(backgroundColor)
            .semantics {
                role = Role.Tab
                selected = isSelected
            }
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = 13.sp,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun SavedTapsEditToolbar(
    selectAllLabel: String,
    isSelectAllEnabled: Boolean,
    isDeleteEnabled: Boolean,
    onToggleSelectAll: () -> Unit,
    onDeleteSelected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = FlashpaperColors.SurfaceDark,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                thickness = 0.5.dp,
                color = Color.White.copy(alpha = 0.14f),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onToggleSelectAll,
                    enabled = isSelectAllEnabled,
                ) {
                    Text(
                        text = selectAllLabel,
                        color = if (isSelectAllEnabled) {
                            FlashpaperColors.SelectionBlue
                        } else {
                            FlashpaperColors.SelectionBlue.copy(alpha = 0.4f)
                        },
                        fontWeight = FontWeight.Medium,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = onDeleteSelected,
                    enabled = isDeleteEnabled,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Delete,
                        contentDescription = "Delete",
                        tint = if (isDeleteEnabled) {
                            FlashpaperColors.RecordCrimson
                        } else {
                            FlashpaperColors.RecordCrimson.copy(alpha = 0.35f)
                        },
                    )
                }
            }
        }
    }
}
