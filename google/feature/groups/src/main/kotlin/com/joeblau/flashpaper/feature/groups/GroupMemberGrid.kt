package com.joeblau.flashpaper.feature.groups

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.addLastModifiedToFileCacheKey
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupMember
import com.joeblau.flashpaper.core.model.groupIconCacheKey
import kotlin.math.ceil

/**
 * Pure-JVM layout dimensions for [GroupMemberGrid], mirroring Apple's
 * `GroupMemberGrid.swift` bucket rules (`1 -> 1x1`, `2..4 -> 2x2`, `5..9 -> 3x3`, `10+ -> 4x4`)
 * with square cells in both thumbnails and full tiles.
 */
data class GroupMemberGridSpec(
    val columns: Int,
    val rows: Int,
    val occupiedRows: Int,
    val totalSlots: Int,
    val capacity: Int,
) {
    companion object {
        fun forMemberCount(memberCount: Int): GroupMemberGridSpec {
            val safeCount = memberCount.coerceAtLeast(0).coerceAtMost(GroupMemberGridLayout.CAPACITY)
            val columns = GroupMemberGridLayout.columnsForCount(safeCount)
            val rows = columns
            val occupiedRows = if (safeCount == 0) 1 else ceil(safeCount.toDouble() / columns.toDouble()).toInt()
            return GroupMemberGridSpec(
                columns = columns,
                rows = rows,
                occupiedRows = occupiedRows,
                totalSlots = columns * rows,
                capacity = GroupMemberGridLayout.CAPACITY,
            )
        }
    }
}

private val MemberGridBackground = Color(0xFF171717)
private val MemberGridEmptySlot = Color(0xFF292929)
private val MemberGridInitialsTile = Color(0xFF47546B)
private val GlossTop = Color(0x29FFFFFF)
private val GlossBottom = Color(0x40000000)

private val MemberTileScrimBrush = Brush.verticalGradient(
    0.58f to Color.Transparent,
    1.0f to Color.Black.copy(alpha = 0.72f),
)
private val CustomPhotoScrimBrush = Brush.verticalGradient(
    0.58f to Color.Transparent,
    1.0f to Color.Black.copy(alpha = 0.65f),
)
private val IconGlossBrush = Brush.verticalGradient(
    0.0f to GlossTop,
    0.5f to Color.Transparent,
    1.0f to GlossBottom,
)

/**
 * Maps a canonical SF-Symbol-compatible Flashpaper symbol identifier to its Material vector icon.
 */
fun curatedSymbolVector(symbolId: String): ImageVector = when (symbolId) {
    "person.2.fill" -> Icons.Filled.People
    "heart.fill" -> Icons.Filled.Favorite
    "star.fill" -> Icons.Filled.Star
    "flame.fill" -> Icons.Filled.LocalFireDepartment
    "bolt.fill" -> Icons.Filled.Bolt
    "house.fill" -> Icons.Filled.Home
    "airplane" -> Icons.Filled.Flight
    "music.note" -> Icons.Filled.MusicNote
    "gamecontroller.fill" -> Icons.Filled.SportsEsports
    "cup.and.saucer.fill" -> Icons.Filled.LocalCafe
    "pawprint.fill" -> Icons.Filled.Pets
    else -> Icons.Filled.People
}

/**
 * Resolves the fixed appearance-invariant sRGB [Color] for [tint], matching Apple's `GroupIcon.Tint.color`.
 */
fun groupIconTintColor(tint: GroupIconTint): Color =
    Color(GroupIconCodec.appleTintArgb(tint))

/**
 * Live photo & initials mosaic rendering up to 16 other accepted members of a group in a
 * deterministic `1x1`, `2x2` (with `2x1` populated first row for 2 members), `3x3`, or `4x4` grid.
 *
 * Shared across Camera tiles, My Groups rows, Group Editor live preview, and Group Share sheet.
 */
@Composable
fun GroupMemberGrid(
    members: List<GroupMember>,
    currentUserUid: String? = null,
    isThumbnail: Boolean = false,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier,
    ) {
        GroupMemberGridContent(
            members = members,
            currentUserUid = currentUserUid,
            isThumbnail = isThumbnail,
            tileSideDp = minOf(maxWidth, maxHeight),
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun GroupMemberGridContent(
    members: List<GroupMember>,
    currentUserUid: String?,
    isThumbnail: Boolean,
    tileSideDp: Dp,
    modifier: Modifier = Modifier,
) {
    val roster = remember(members, currentUserUid) {
        GroupMemberGridLayout.roster(members = members, excludingUid = currentUserUid)
    }
    val spec = remember(roster.size) {
        GroupMemberGridSpec.forMemberCount(memberCount = roster.size)
    }
    val density = LocalDensity.current
    val tileWidthPx = with(density) { tileSideDp.toPx().coerceAtLeast(1f) }
    val cellHeightPx = tileWidthPx / spec.columns
    val cellHeightDp = with(density) { cellHeightPx.toDp() }
    val cellWidthPx = (tileWidthPx / spec.columns).toInt().coerceAtLeast(1)
    val cellHeightIntPx = cellHeightPx.toInt().coerceAtLeast(1)
    val cellGap: Dp = if (spec.columns == 1) 0.dp else 1.5.dp

    Box(
        modifier = modifier.background(MemberGridBackground),
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
        ) {
            for (row in 0 until spec.rows) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                ) {
                    for (col in 0 until spec.columns) {
                        val index = row * spec.columns + col
                        val cellModifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(
                                start = if (col > 0) cellGap / 2 else 0.dp,
                                end = if (col < spec.columns - 1) cellGap / 2 else 0.dp,
                                top = if (row > 0) cellGap / 2 else 0.dp,
                                bottom = if (row < spec.rows - 1) cellGap / 2 else 0.dp,
                            )

                        when {
                            roster.isEmpty() -> {
                                MemberEmptyPlaceholderCell(
                                    cellHeightDp = cellHeightDp,
                                    isThumbnail = isThumbnail,
                                    modifier = cellModifier,
                                )
                            }
                            index < roster.size -> {
                                MemberPortraitCell(
                                    member = roster[index],
                                    cellHeightDp = cellHeightDp,
                                    avatarWidthPx = cellWidthPx,
                                    avatarHeightPx = cellHeightIntPx,
                                    isSingleTile = spec.columns == 1 && !isThumbnail,
                                    modifier = cellModifier,
                                )
                            }
                            else -> {
                                Box(
                                    modifier = cellModifier.background(MemberGridEmptySlot),
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!isThumbnail) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MemberTileScrimBrush),
            )
        }
    }
}

@Composable
private fun MemberEmptyPlaceholderCell(
    cellHeightDp: Dp,
    isThumbnail: Boolean,
    modifier: Modifier = Modifier,
) {
    val iconSize = (cellHeightDp * 0.34f).coerceIn(14.dp, 56.dp)
    val verticalOffset = if (isThumbnail) 0.dp else -(cellHeightDp * 0.085f)
    Box(
        modifier = modifier.background(MemberGridInitialsTile),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Filled.Groups,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier
                .size(iconSize)
                .offset(y = verticalOffset),
        )
    }
}

@Composable
private fun MemberPortraitCell(
    member: GroupMember,
    cellHeightDp: Dp,
    avatarWidthPx: Int,
    avatarHeightPx: Int,
    isSingleTile: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val initials = remember(member.displayName) {
        GroupMemberGridLayout.initials(member.displayName)
    }
    val verticalOffset = if (isSingleTile) -(cellHeightDp * 0.085f) else 0.dp
    val fontSizeSp = (cellHeightDp.value * 0.36f).coerceIn(9f, 44f).sp
    val iconSize = (cellHeightDp * 0.44f).coerceIn(12.dp, 52.dp)

    Box(
        modifier = modifier.background(MemberGridInitialsTile),
        contentAlignment = Alignment.Center,
    ) {
        if (initials.isNotEmpty()) {
            Text(
                text = initials,
                color = Color.White,
                fontSize = fontSizeSp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.offset(y = verticalOffset),
            )
        } else {
            Icon(
                imageVector = Icons.Filled.Person,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(iconSize)
                    .offset(y = verticalOffset),
            )
        }

        val avatarUrl = AvatarUrlSecurity.sanitizeRemoteOrInlineAvatarUrl(member.avatarUrl)
        if (!avatarUrl.isNullOrBlank()) {
            val imageRequest = remember(context, avatarUrl, avatarWidthPx, avatarHeightPx) {
                ImageRequest.Builder(context)
                    .data(avatarUrl)
                    .size(avatarWidthPx, avatarHeightPx)
                    .addLastModifiedToFileCacheKey(true)
                    .build()
            }
            AsyncImage(
                model = imageRequest,
                contentDescription = member.displayName,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Unified group avatar tile mirroring Apple's `GroupAvatarView` across Camera tiles,
 * My Groups rows (`isThumbnail = true`), Group Editor preview (`isThumbnail = false`),
 * and Group Share sheet.
 */
@Composable
fun GroupAvatarTile(
    group: FlashGroup,
    currentUserUid: String? = null,
    isThumbnail: Boolean = false,
    shape: Shape = RoundedCornerShape(if (isThumbnail) 12.dp else 24.dp),
    modifier: Modifier = Modifier,
) {
    GroupIconTile(
        iconSpec = group.iconSpec,
        members = group.members,
        currentUserUid = currentUserUid,
        customPhotoUrl = group.iconUrl,
        customPhotoCacheKey = groupIconCacheKey(group),
        customPhotoBitmap = null,
        isThumbnail = isThumbnail,
        shape = shape,
        modifier = modifier,
    )
}

/**
 * Renders any [GroupIconSpec] (Symbol, Emoji, Live Members Grid, or Custom Photo) with exact
 * 1:1 Apple sRGB tinting, 3-stop vertical gloss gradient, and vertical center offset.
 */
@Composable
fun GroupIconTile(
    iconSpec: GroupIconSpec,
    members: List<GroupMember> = emptyList(),
    currentUserUid: String? = null,
    customPhotoUrl: String? = null,
    customPhotoBitmap: Bitmap? = null,
    isThumbnail: Boolean = false,
    shape: Shape = RoundedCornerShape(if (isThumbnail) 12.dp else 32.dp),
    modifier: Modifier = Modifier,
    customPhotoCacheKey: String? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = modifier.clip(shape),
    ) {
        val sideDp = minOf(maxWidth, maxHeight)
        when (val mark = iconSpec.mark) {
            is GroupIconMark.Members -> {
                GroupMemberGridContent(
                    members = members,
                    currentUserUid = currentUserUid,
                    isThumbnail = isThumbnail,
                    tileSideDp = sideDp,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            is GroupIconMark.CustomPhoto -> {
                val sidePx = with(density) { sideDp.roundToPx() }.coerceAtLeast(1)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MemberGridInitialsTile),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.People,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size((sideDp * 0.42f).coerceIn(18.dp, 64.dp)),
                    )
                    val sanitizedCustomPhotoUrl = AvatarUrlSecurity.sanitizeDisplayAvatarModel(customPhotoUrl)
                    when {
                        customPhotoBitmap != null -> {
                            val imageBitmap = remember(customPhotoBitmap) {
                                customPhotoBitmap.asImageBitmap()
                            }
                            Image(
                                bitmap = imageBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        !sanitizedCustomPhotoUrl.isNullOrBlank() -> {
                            val imageRequest = remember(context, sanitizedCustomPhotoUrl, customPhotoCacheKey, sidePx) {
                                ImageRequest.Builder(context)
                                    .data(sanitizedCustomPhotoUrl)
                                    .size(sidePx, sidePx)
                                    .addLastModifiedToFileCacheKey(true)
                                    .apply {
                                        if (!customPhotoCacheKey.isNullOrBlank()) {
                                            memoryCacheKey(customPhotoCacheKey)
                                            diskCacheKey(customPhotoCacheKey)
                                        }
                                    }
                                    .build()
                            }
                            AsyncImage(
                                model = imageRequest,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    if (!isThumbnail) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(CustomPhotoScrimBrush),
                        )
                    }
                }
            }

            is GroupIconMark.Symbol -> {
                val tintColor = groupIconTintColor(iconSpec.tint)
                // Apple center y = 256/512 (0.50) for thumbnail, 202/512 (~0.3945 -> -10.5% offset) for full tile.
                val verticalOffset = if (isThumbnail) 0.dp else -(sideDp * 0.105f)
                val iconSize = (sideDp * (if (isThumbnail) 0.50f else 0.44f)).coerceIn(16.dp, 72.dp)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(tintColor)
                        .background(IconGlossBrush),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = curatedSymbolVector(mark.symbolId),
                        contentDescription = GroupIconCodec.CURATED_SYMBOL_LABELS[mark.symbolId],
                        tint = Color.White,
                        modifier = Modifier
                            .size(iconSize)
                            .offset(y = verticalOffset),
                    )
                }
            }

            is GroupIconMark.Emoji -> {
                val tintColor = groupIconTintColor(iconSpec.tint)
                val verticalOffset = if (isThumbnail) 0.dp else -(sideDp * 0.105f)
                val emojiSizeSp = (sideDp.value * (if (isThumbnail) 0.48f else 0.43f)).coerceIn(16f, 64f).sp
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(tintColor)
                        .background(IconGlossBrush),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = mark.emoji,
                        fontSize = emojiSizeSp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.offset(y = verticalOffset),
                    )
                }
            }
        }
    }
}
