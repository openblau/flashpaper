package com.joeblau.flashpaper.feature.auth

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.provider.ContactsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.min
import com.joeblau.flashpaper.core.design.R as DesignR

/**
 * Presentation mode matching `ProfileSetupViewController.Mode` on iOS.
 */
enum class ProfileSetupMode {
    SETUP,
    EDIT,
}

/**
 * 1:1 port of `ProfileName` from `apple/Flashpaper/Types/World/CloudKit/CKContainer+User.swift`.
 */
object ProfileName {
    const val PLACEHOLDER: String = "Flashpaper User"

    private val DISALLOWED_NAMES: Set<String> = setOf(
        PLACEHOLDER.lowercase(),
        "iphone",
        "ipad",
        "android",
    )

    /**
     * Trims leading/trailing whitespace & newlines and rejects blank or default placeholder names
     * case-insensitively while preserving Unicode and emoji.
     */
    fun usable(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        if (trimmed.lowercase() in DISALLOWED_NAMES) return null
        return trimmed
    }

    /**
     * Extracts up to two uppercase grapheme/code-point initials for the avatar gradient badge.
     */
    fun initials(raw: String?): String {
        val clean = usable(raw) ?: return ""
        return clean
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .take(2)
            .map { token ->
                val cp = token.codePointAt(0)
                String(Character.toChars(cp))
            }
            .joinToString(separator = "")
            .uppercase()
    }
}

/**
 * 1:1 port of `ProfileSetupViewController.shouldPresent(for:duringOnboarding:defaults:)`.
 */
object ProfileSetupPolicy {
    const val PROFILE_SETUP_KEY_PREFIX: String = "profile_setup."

    fun completionKey(uid: String): String = "$PROFILE_SETUP_KEY_PREFIX$uid"

    fun shouldPresent(
        user: FlashUser,
        duringOnboarding: Boolean,
        hasCompletedProfileSetup: Boolean,
    ): Boolean {
        if (hasCompletedProfileSetup) return false
        val missingName = ProfileName.usable(user.displayName) == null
        val missingAvatar = user.avatarUrl.isNullOrBlank() && user.localAvatarPath.isNullOrBlank()
        return missingName || (duringOnboarding && missingAvatar)
    }
}

/**
 * Center-square crop coordinates for 1:1 avatar framing across profile, map pins, and media artwork.
 */
data class SquareCropRect(
    val srcLeft: Int,
    val srcTop: Int,
    val srcSize: Int,
    val outputSize: Int,
)

/**
 * 1:1 Android implementation of Apple `UIImage.profilePhotoData()` (`UIImage+Extensions.swift:8-26`):
 * - Center-crops to a square aspect-fill frame scaled to at most `256x256` (`Constants.AVATAR_MAX_DIMENSION_PX`).
 * - Iteratively compresses JPEG quality (`82, 65, 45, 25` + low-quality/dimension fallbacks) until
 *   encoded bytes are strictly `<= 32 KiB` (`Constants.AVATAR_MAX_BYTES = 32_768`).
 */
object AvatarCompressor {
    const val MAX_DIMENSION_PX: Int = Constants.AVATAR_MAX_DIMENSION_PX // 256
    const val MAX_BYTES: Int = Constants.AVATAR_MAX_BYTES // 32 * 1024 (32,768)
    const val MIN_FALLBACK_DIMENSION_PX: Int = 64

    val QUALITY_STEPS: List<Int> = listOf(82, 65, 45, 25, 15, 10)
    val FALLBACK_DIMENSIONS: List<Int> = listOf(256, 192, 128, 96, 64)

    /**
     * Computes a center-square crop rectangle scaled to at most [targetSize] pixels per edge.
     * Returns `null` for non-positive dimensions.
     */
    fun computeCenterSquareCrop(
        sourceWidth: Int,
        sourceHeight: Int,
        targetSize: Int = MAX_DIMENSION_PX,
    ): SquareCropRect? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetSize <= 0) return null
        val cropSide = min(sourceWidth, sourceHeight)
        val srcLeft = (sourceWidth - cropSide) / 2
        val srcTop = (sourceHeight - cropSide) / 2
        val outputSide = min(cropSide, targetSize)
        return SquareCropRect(
            srcLeft = srcLeft,
            srcTop = srcTop,
            srcSize = cropSide,
            outputSize = outputSide,
        )
    }

    /**
     * Power-of-two `BitmapFactory.Options.inSampleSize` preventing OOM when decoding large gallery photos.
     */
    fun computeInSampleSize(
        sourceWidth: Int,
        sourceHeight: Int,
        targetSize: Int = MAX_DIMENSION_PX,
    ): Int {
        if (sourceWidth <= 0 || sourceHeight <= 0 || targetSize <= 0) return 1
        var inSampleSize = 1
        val minEdge = min(sourceWidth, sourceHeight)
        while ((minEdge / (inSampleSize * 2)) >= targetSize) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    /**
     * Pure iterative quality selector enforcing strict `bytes.size <= maxBytes`.
     */
    fun selectEncodedBytesWithinBudget(
        maxBytes: Int = MAX_BYTES,
        qualitySteps: List<Int> = QUALITY_STEPS,
        encoder: (quality: Int) -> ByteArray?,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        for (quality in qualitySteps) {
            val clampedQuality = quality.coerceIn(1, 100)
            val bytes = encoder(clampedQuality) ?: continue
            if (bytes.isNotEmpty() && bytes.size <= maxBytes) {
                return bytes
            }
        }
        return null
    }

    private fun buildCandidateDimensions(
        initialDimension: Int,
        minDimension: Int,
    ): List<Int> = buildList {
        add(initialDimension)
        for (dim in FALLBACK_DIMENSIONS) {
            if (dim < initialDimension && dim >= minDimension) {
                add(dim)
            }
        }
        if (minDimension in 1 until initialDimension && !contains(minDimension)) {
            add(minDimension)
        }
    }

    /**
     * Pure quality + downscale budget solver: tries [qualitySteps] at [initialDimension] first,
     * then steps down square dimensions down to [minDimension] if an ultra-high-entropy image
     * still exceeds [maxBytes]. Guarantees returned bytes are strictly `<= maxBytes`.
     */
    fun selectWithDownscaleFallback(
        initialDimension: Int = MAX_DIMENSION_PX,
        minDimension: Int = MIN_FALLBACK_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
        qualitySteps: List<Int> = QUALITY_STEPS,
        encoder: (dimensionPx: Int, quality: Int) -> ByteArray?,
    ): ByteArray? {
        if (initialDimension <= 0 || maxBytes <= 0) return null
        val candidateDimensions = buildCandidateDimensions(initialDimension, minDimension)
        for (dimension in candidateDimensions) {
            val encoded = selectEncodedBytesWithinBudget(
                maxBytes = maxBytes,
                qualitySteps = qualitySteps,
            ) { quality ->
                encoder(dimension, quality)
            }
            if (encoded != null) return encoded
        }
        return null
    }

    /**
     * Scales and center-crops [bitmap] to at most [maxDimensionPx] (256px) and iteratively
     * compresses JPEG bytes to strictly `<= maxBytes` (32 KiB).
     *
     * Allocates & draws the square target bitmap ONCE per candidate dimension (<= 5 total)
     * rather than per quality step. Does not recycle the caller's [bitmap].
     */
    fun compressToMax32Kb(
        bitmap: Bitmap,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? {
        if (maxBytes <= 0) return null
        val initialCrop = computeCenterSquareCrop(
            sourceWidth = bitmap.width,
            sourceHeight = bitmap.height,
            targetSize = maxDimensionPx,
        ) ?: return null

        val srcRect = Rect(
            initialCrop.srcLeft,
            initialCrop.srcTop,
            initialCrop.srcLeft + initialCrop.srcSize,
            initialCrop.srcTop + initialCrop.srcSize,
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val candidateDimensions = buildCandidateDimensions(
            initialDimension = initialCrop.outputSize,
            minDimension = min(MIN_FALLBACK_DIMENSION_PX, initialCrop.outputSize),
        )
        val out = ByteArrayOutputStream()

        for (dimensionPx in candidateDimensions) {
            val square = Bitmap.createBitmap(dimensionPx, dimensionPx, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(square)
                // Opaque backdrop matching iOS format.opaque = true so transparent PNGs encode cleanly to JPEG.
                canvas.drawColor(AndroidColor.BLACK)
                val dstRect = Rect(0, 0, dimensionPx, dimensionPx)
                canvas.drawBitmap(bitmap, srcRect, dstRect, paint)
                val encoded = selectEncodedBytesWithinBudget(
                    maxBytes = maxBytes,
                    qualitySteps = QUALITY_STEPS,
                ) { quality ->
                    out.reset()
                    val ok = square.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    if (ok) out.toByteArray() else null
                }
                if (encoded != null) return encoded
            } finally {
                square.recycle()
            }
        }
        return null
    }

    /**
     * Safely decodes an image [uri] using bounds-precheck subsampling and compresses it to `<= 32 KiB`.
     */
    fun decodeAndCompress(
        contentResolver: ContentResolver,
        uri: Uri,
        maxDimensionPx: Int = MAX_DIMENSION_PX,
        maxBytes: Int = MAX_BYTES,
    ): ByteArray? {
        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasUsableBounds = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOptions)
            }
            boundsOptions.outWidth > 0 && boundsOptions.outHeight > 0
        }.getOrDefault(false)
        if (!hasUsableBounds) return null

        val sampleSize = computeInSampleSize(
            sourceWidth = boundsOptions.outWidth,
            sourceHeight = boundsOptions.outHeight,
            targetSize = maxDimensionPx,
        )
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }
        }.getOrNull() ?: return null

        return try {
            compressToMax32Kb(
                bitmap = decoded,
                maxDimensionPx = maxDimensionPx,
                maxBytes = maxBytes,
            )
        } finally {
            decoded.recycle()
        }
    }
}

private data class PickedContactResult(
    val displayName: String?,
    val avatarBytes: ByteArray?,
)

private fun readPickedContact(
    contentResolver: ContentResolver,
    contactUri: Uri,
): PickedContactResult {
    var displayName: String? = null
    runCatching {
        contentResolver.query(
            contactUri,
            arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
                if (index >= 0) {
                    displayName = ProfileName.usable(cursor.getString(index))
                }
            }
        }
    }

    val photoBytes = runCatching {
        fun openPhotoStream() =
            ContactsContract.Contacts.openContactPhotoInputStream(contentResolver, contactUri, true)
                ?: ContactsContract.Contacts.openContactPhotoInputStream(contentResolver, contactUri, false)

        val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val hasBounds = openPhotoStream()?.use { input ->
            BitmapFactory.decodeStream(input, null, boundsOptions)
            boundsOptions.outWidth > 0 && boundsOptions.outHeight > 0
        } ?: false
        if (!hasBounds) return@runCatching null

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = AvatarCompressor.computeInSampleSize(
                sourceWidth = boundsOptions.outWidth,
                sourceHeight = boundsOptions.outHeight,
                targetSize = AvatarCompressor.MAX_DIMENSION_PX,
            )
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        openPhotoStream()?.use { input ->
            val bitmap = BitmapFactory.decodeStream(input, null, decodeOptions) ?: return@use null
            try {
                AvatarCompressor.compressToMax32Kb(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }.getOrNull()

    return PickedContactResult(
        displayName = displayName,
        avatarBytes = photoBytes,
    )
}

/**
 * Non-dismissible Material 3 bottom sheet for first-time profile setup (`SETUP`) and
 * Menu profile editing (`EDIT`), matching `ProfileSetupViewController.swift` 1:1.
 *
 * CRITICAL: Wrapped in `FlashpaperTheme(followSystemTheme = true)` so it dynamically follows
 * system Light/Dark mode (matching Apple's `AppDelegate.swift:58` appearance split).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileSetupSheet(
    user: FlashUser,
    userRepository: UserRepository,
    haptics: HapticsEngine,
    mode: ProfileSetupMode = ProfileSetupMode.SETUP,
    suggestedName: String? = null,
    onComplete: (FlashUser) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FlashpaperTheme(followSystemTheme = true) {
        val sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = false,
            confirmValueChange = { targetValue -> targetValue != SheetValue.Hidden },
        )

        ModalBottomSheet(
            onDismissRequest = {
                // Non-dismissible via drag/scrim (1:1 Apple isModalInPresentation = true).
                // Users explicitly tap "Continue"/"Save" or "Not Now"/"Cancel".
            },
            sheetState = sheetState,
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
            containerColor = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            modifier = modifier,
        ) {
            ProfileSetupForm(
                user = user,
                userRepository = userRepository,
                haptics = haptics,
                mode = mode,
                suggestedName = suggestedName,
                onComplete = onComplete,
                onDismiss = onDismiss,
            )
        }
    }
}

/**
 * Standalone Profile Setup & Edit form composable (also usable inline inside routes or previews).
 * Wrapped in `FlashpaperTheme(followSystemTheme = true)` to mirror Apple's Light/Dark split.
 */
@Composable
fun ProfileSetupContent(
    user: FlashUser,
    userRepository: UserRepository,
    haptics: HapticsEngine,
    mode: ProfileSetupMode = ProfileSetupMode.SETUP,
    suggestedName: String? = null,
    onComplete: (FlashUser) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FlashpaperTheme(followSystemTheme = true) {
        ProfileSetupForm(
            user = user,
            userRepository = userRepository,
            haptics = haptics,
            mode = mode,
            suggestedName = suggestedName,
            onComplete = onComplete,
            onDismiss = onDismiss,
            modifier = modifier,
        )
    }
}

@Composable
private fun ProfileSetupForm(
    user: FlashUser,
    userRepository: UserRepository,
    haptics: HapticsEngine,
    mode: ProfileSetupMode,
    suggestedName: String?,
    onComplete: (FlashUser) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()

    val savedName = remember(user.uid, user.displayName) { ProfileName.usable(user.displayName) }
    var nameInput by remember(user.uid) { mutableStateOf(savedName.orEmpty()) }
    var editedName by remember(user.uid) { mutableStateOf(false) }
    var selectedPhotoBytes by remember(user.uid) { mutableStateOf<ByteArray?>(null) }
    var saving by remember { mutableStateOf(false) }
    var loadingPhoto by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showPhotoActionsDialog by remember { mutableStateOf(false) }

    val busy = saving || loadingPhoto
    val usableName = ProfileName.usable(nameInput)
    val initialsText = remember(nameInput) { ProfileName.initials(nameInput) }

    val selectedBitmap by produceState<ImageBitmap?>(initialValue = null, selectedPhotoBytes) {
        val bytes = selectedPhotoBytes
        value = if (bytes == null) {
            null
        } else {
            withContext(Dispatchers.Default) {
                runCatching {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val existingAvatarModel: Any? by produceState<Any?>(
        initialValue = user.avatarUrl?.takeIf { it.isNotBlank() },
        user.localAvatarPath,
        user.avatarUrl,
        user.updatedAtEpochMs,
    ) {
        value = withContext(Dispatchers.IO) {
            val localFile = user.localAvatarPath?.takeIf { it.isNotBlank() }?.let { File(it) }
            when {
                localFile != null && localFile.exists() -> localFile
                !user.avatarUrl.isNullOrBlank() -> user.avatarUrl
                else -> null
            }
        }
    }
    // A replaced avatar keeps the same file path; key the cache by profile revision so the sheet
    // never shows the previous photo from Coil's path-keyed cache.
    val existingAvatarCacheKey = profileAvatarCacheKey(user)
    val existingAvatarRequest = remember(context, existingAvatarModel, existingAvatarCacheKey) {
        existingAvatarModel?.let { model ->
            ImageRequest.Builder(context)
                .data(model)
                .memoryCacheKey(existingAvatarCacheKey)
                .diskCacheKey(existingAvatarCacheKey)
                .build()
        }
    }
    val hasDisplayedPhoto = selectedBitmap != null || selectedPhotoBytes != null || existingAvatarModel != null

        // Apply private Google name suggestion only if the user hasn't typed yet and has no saved name.
        LaunchedEffect(suggestedName, savedName) {
            if (!saving && !editedName && nameInput.isEmpty() && savedName == null) {
                val clean = ProfileName.usable(suggestedName)
                if (clean != null) {
                    nameInput = clean
                }
            }
        }

        val photoPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.PickVisualMedia(),
        ) { uri: Uri? ->
            if (uri == null || saving) return@rememberLauncherForActivityResult
            loadingPhoto = true
            errorMessage = null
            scope.launch {
                val compressed = withContext(Dispatchers.IO) {
                    AvatarCompressor.decodeAndCompress(context.contentResolver, uri)
                }
                if (saving) return@launch
                loadingPhoto = false
                if (compressed == null) {
                    haptics.play(HapticCue.ERROR)
                    errorMessage = "Couldn’t open that photo. Choose another one."
                } else {
                    selectedPhotoBytes = compressed
                    errorMessage = null
                    haptics.play(HapticCue.SELECTION)
                }
            }
        }

        val contactPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.PickContact(),
        ) { contactUri: Uri? ->
            if (contactUri == null || busy) return@rememberLauncherForActivityResult
            loadingPhoto = true
            errorMessage = null
            scope.launch {
                val picked = withContext(Dispatchers.IO) {
                    readPickedContact(context.contentResolver, contactUri)
                }
                if (saving) return@launch
                loadingPhoto = false
                if (picked.displayName == null && picked.avatarBytes == null) {
                    haptics.play(HapticCue.ERROR)
                    errorMessage = "This card has no name or photo. Choose another card or enter your name."
                    return@launch
                }
                if (picked.displayName != null) {
                    nameInput = picked.displayName
                    editedName = true
                }
                if (picked.avatarBytes != null) {
                    selectedPhotoBytes = picked.avatarBytes
                }
                errorMessage = null
                haptics.play(HapticCue.SELECTION)
            }
        }

        fun launchPhotoPicker() {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
            )
        }

        fun handlePhotoTap() {
            if (busy) return
            haptics.play(HapticCue.TAP)
            focusManager.clearFocus()
            if (selectedPhotoBytes != null) {
                showPhotoActionsDialog = true
            } else {
                launchPhotoPicker()
            }
        }

        fun handleSave() {
            val validName = ProfileName.usable(nameInput) ?: return
            if (busy) return
            focusManager.clearFocus()

            // No-op fast path matching Apple ProfileSetupViewController.swift:296.
            if (validName == savedName && selectedPhotoBytes == null) {
                onComplete(user)
                return
            }

            haptics.play(HapticCue.TAP)
            saving = true
            errorMessage = null

            scope.launch {
                val result = runCatching {
                    userRepository.updateProfile(
                        displayName = validName,
                        avatarBytes = selectedPhotoBytes,
                    )
                }.getOrElse { Result.failure(it) }

                result.fold(
                    onSuccess = { updatedUser ->
                        haptics.play(HapticCue.SUCCESS)
                        onComplete(updatedUser)
                    },
                    onFailure = {
                        saving = false
                        haptics.play(HapticCue.ERROR)
                        errorMessage = "Couldn’t save your profile. Please try again."
                    },
                )
            }
        }

        if (showPhotoActionsDialog) {
            AlertDialog(
                onDismissRequest = { showPhotoActionsDialog = false },
                title = { Text(text = "Profile Photo") },
                text = { Text(text = "Choose a different photo or undo your current selection.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showPhotoActionsDialog = false
                            launchPhotoPicker()
                        },
                    ) {
                        Text(text = "Choose Photo")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            showPhotoActionsDialog = false
                            selectedPhotoBytes = null
                            haptics.play(HapticCue.SELECTION)
                        },
                    ) {
                        Text(text = "Undo Selection")
                    }
                },
            )
        }

        Column(
            modifier = modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Your profile",
                fontSize = 30.sp,
                lineHeight = 36.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { heading() },
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Choose a name and an optional photo for friends to see on your taps.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )

            Spacer(modifier = Modifier.height(22.dp))

            // 112dp circular avatar control with bottom-right 36dp camera badge (1:1 Apple)
            val photoActionLabel = if (hasDisplayedPhoto) "Change Photo" else "Add Photo"
            Box(
                modifier = Modifier
                    .size(112.dp)
                    .semantics { contentDescription = photoActionLabel },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(112.dp)
                        .clip(CircleShape)
                        .background(
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    Color(0xFF32ADE6), // iOS .systemCyan
                                    Color(0xFF5856D6), // iOS .systemIndigo
                                ),
                            ),
                        )
                        .clickable(enabled = !busy, onClick = ::handlePhotoTap),
                    contentAlignment = Alignment.Center,
                ) {
                    val selectedPhoto = selectedBitmap
                    when {
                        selectedPhoto != null -> {
                            Image(
                                bitmap = selectedPhoto,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        existingAvatarRequest != null -> {
                            AsyncImage(
                                model = existingAvatarRequest,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }

                        initialsText.isNotEmpty() -> {
                            Text(
                                text = initialsText,
                                fontSize = 40.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                        }

                        else -> {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(50.dp),
                            )
                        }
                    }

                    if (loadingPhoto) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(FlashpaperColors.SelectionBlue)
                        .border(2.dp, Color.White.copy(alpha = 0.75f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoCamera,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            TextButton(
                onClick = ::handlePhotoTap,
                enabled = !busy,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Text(
                    text = photoActionLabel,
                    color = FlashpaperColors.SelectionBlue,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = nameInput,
                onValueChange = { updated ->
                    nameInput = updated
                    editedName = true
                    if (errorMessage != null) errorMessage = null
                },
                enabled = !busy,
                singleLine = true,
                placeholder = {
                    Text(
                        text = "Display name",
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                },
                textStyle = MaterialTheme.typography.titleMedium.copy(
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onBackground,
                ),
                trailingIcon = if (nameInput.isNotEmpty() && !busy) {
                    {
                        IconButton(
                            onClick = {
                                nameInput = ""
                                editedName = true
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Clear display name",
                            )
                        }
                    }
                } else {
                    null
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    autoCorrectEnabled = false,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { focusManager.clearFocus() },
                ),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    focusedBorderColor = FlashpaperColors.SelectionBlue,
                    unfocusedBorderColor = Color.Transparent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp),
            )

            Spacer(modifier = Modifier.height(4.dp))

            TextButton(
                onClick = {
                    if (busy) return@TextButton
                    haptics.play(HapticCue.TAP)
                    focusManager.clearFocus()
                    contactPickerLauncher.launch(null)
                },
                enabled = !busy,
                modifier = Modifier.heightIn(min = 44.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Contacts,
                    contentDescription = null,
                    tint = FlashpaperColors.SelectionBlue,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Choose My Contact Card",
                    color = FlashpaperColors.SelectionBlue,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (!errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = errorMessage.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = FlashpaperColors.RecordCrimson,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Button(
                onClick = ::handleSave,
                enabled = !busy && usableName != null,
                shape = RoundedCornerShape(percent = 50),
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlashpaperColors.SelectionBlue,
                    contentColor = Color.White,
                ),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp),
            ) {
                if (saving) {
                    CircularProgressIndicator(
                        color = Color.White,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(22.dp),
                    )
                } else {
                    Text(
                        text = if (mode == ProfileSetupMode.SETUP) "Continue" else "Save",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            TextButton(
                onClick = {
                    if (saving) return@TextButton
                    haptics.play(HapticCue.CANCEL)
                    onDismiss()
                },
                enabled = !saving,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
            ) {
                Text(
                    text = if (mode == ProfileSetupMode.SETUP) {
                        stringResource(DesignR.string.onboarding_not_now)
                    } else {
                        stringResource(DesignR.string.title_cancel)
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
}
