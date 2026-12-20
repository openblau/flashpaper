package com.joeblau.flashpaper.feature.saved

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.visualizePopupTouches
import java.io.File

private const val CARD_PORTRAIT_ASPECT_RATIO = 1f / 1.45f
private const val SELECTED_THUMBNAIL_ALPHA = 0.75f
private const val SCRIM_HEIGHT_FRACTION = 0.48f
private val CardShape = RoundedCornerShape(12.dp)
private val ScrimBrush = Brush.verticalGradient(
    colors = listOf(
        Color.Transparent,
        Color.Black.copy(alpha = 0.80f),
    ),
)

/**
 * Saved tap grid tile mirroring
 * `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Saved/SavedTapCell.swift` 1:1:
 * - Portrait `1:1.45` card with `12.dp` rounded corners.
 * - Async off-main-thread thumbnail + sender name + monospaced `m:ss` duration overlay.
 * - Bottom `48%` dark legibility gradient scrim (`transparent` -> `black@80%`).
 * - Edit-mode top-right `24.dp` circular checkmark badge (`1.5.dp` white ring, `#007AFF` fill
 *   when selected / `black@30%` when unselected, white checkmark) and `0.75f` thumbnail dim.
 * - Outside edit mode: tap opens [SavedTapPagerScreen], long-press opens destructive `Delete`
 *   context menu. Inside edit mode: tap toggles selection, long-press is disabled.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SavedTapCard(
    file: File,
    isEditing: Boolean,
    isSelected: Boolean,
    interactionEnabled: Boolean,
    previewLoader: SavedTapPreviewLoader,
    onClick: () -> Unit,
    onContextDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isVideo = remember(file.absolutePath) { SavedTapMedia.isVideo(file) }
    var preview by remember(file.absolutePath, previewLoader) {
        mutableStateOf(previewLoader.getCachedCardPreview(file))
    }
    var menuExpanded by remember(file.absolutePath) { mutableStateOf(false) }

    LaunchedEffect(file.absolutePath, previewLoader) {
        preview = previewLoader.loadCardPreview(file)
    }

    LaunchedEffect(isEditing, interactionEnabled) {
        if (isEditing || !interactionEnabled) {
            menuExpanded = false
        }
    }

    val thumbnailAlphaState = animateFloatAsState(
        targetValue = if (isEditing && isSelected) SELECTED_THUMBNAIL_ALPHA else 1f,
        animationSpec = tween(durationMillis = 160),
        label = "savedTapThumbnailAlpha",
    )

    val cardAccessibilityLabel = remember(isVideo, preview?.senderName, preview?.durationLabel) {
        AndroidSavedTapPreviewLoader.buildCardAccessibilityLabel(
            isVideo = isVideo,
            senderName = preview?.senderName,
            durationLabel = preview?.durationLabel,
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(CARD_PORTRAIT_ASPECT_RATIO),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(CardShape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .semantics(mergeDescendants = true) {
                    contentDescription = cardAccessibilityLabel
                    role = Role.Button
                    if (isEditing) {
                        selected = isSelected
                    }
                }
                .combinedClickable(
                    enabled = interactionEnabled,
                    onClick = onClick,
                    onLongClick = if (!isEditing) {
                        { menuExpanded = true }
                    } else {
                        null
                    },
                ),
        ) {
            val bitmap = preview?.thumbnail
            val imageBitmap = remember(bitmap) { bitmap?.asImageBitmap() }
            if (imageBitmap != null) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = thumbnailAlphaState.value },
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = thumbnailAlphaState.value },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isVideo) Icons.Rounded.Videocam else Icons.Rounded.Photo,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }

            // Bottom 48% dark gradient scrim for sender & duration legibility.
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(SCRIM_HEIGHT_FRACTION)
                    .background(ScrimBrush),
            )

            // Sender name + rounded-up monospaced duration overlay.
            val senderName = preview?.senderName
            val durationLabel = preview?.durationLabel
            if (senderName != null || durationLabel != null) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (senderName != null) {
                        Text(
                            text = senderName,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (durationLabel != null) {
                        Text(
                            text = durationLabel,
                            color = Color.White.copy(alpha = 0.92f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }

            // Top-right 24dp edit-mode circular checkmark badge.
            if (isEditing) {
                val badgeFill = if (isSelected) {
                    FlashpaperColors.SelectionBlue
                } else {
                    Color.Black.copy(alpha = 0.30f)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 8.dp, end = 8.dp)
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(badgeFill)
                        .border(width = 1.5.dp, color = Color.White, shape = CircleShape)
                        .clearAndSetSemantics {},
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }

        DropdownMenu(
            expanded = menuExpanded && !isEditing && interactionEnabled,
            onDismissRequest = { menuExpanded = false },
            modifier = Modifier.visualizePopupTouches(),
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        text = "Delete",
                        color = FlashpaperColors.RecordCrimson,
                        fontWeight = FontWeight.Medium,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = FlashpaperColors.RecordCrimson,
                    )
                },
                onClick = {
                    menuExpanded = false
                    onContextDelete()
                },
            )
        }
    }
}
