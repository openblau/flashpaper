package com.joeblau.flashpaper.feature.groups

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Mood
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.haptics.confirm
import com.joeblau.flashpaper.core.metadata.GroupIconCodec
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.PeerNotifications
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.min

/**
 * Pure-JVM validator mirroring `DeleteGroupAlertFactory` (`DeleteGroupViewController.swift`).
 * Requires exact all-caps `"CONFIRM"` with no leading/trailing whitespace or lowercase drift.
 */
object DeleteGroupValidator {
    const val CONFIRMATION_KEYWORD: String = Constants.CONFIRM_DELETE_GROUP_KEYWORD

    fun isConfirmationValid(input: String): Boolean = input == CONFIRMATION_KEYWORD
}

/**
 * Confirmation dialog requiring the user to type `"CONFIRM"` in all caps before deleting a group.
 * Exact 1:1 mirror of `apple/Flashpaper/Types/Root/LoggedIn/Subscribed/Menu/Groups/Controller/DeleteGroupViewController.swift`.
 */
@Composable
fun DeleteGroupDialog(
    groupName: String,
    haptics: HapticsEngine? = null,
    onDismiss: () -> Unit,
    onConfirmDelete: (confirmationInput: String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val isValid = DeleteGroupValidator.isConfirmationValid(input)

    AlertDialog(
        onDismissRequest = {
            haptics?.play(HapticCue.CANCEL)
            onDismiss()
        },
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        textContentColor = Color.White.copy(alpha = 0.85f),
        title = {
            Text(
                text = "Delete Group",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Deleting this group will permanently remove everybody from it. Type the word \"CONFIRM\" in caps to confirm group deletion.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (groupName.isNotBlank()) {
                    Text(
                        text = groupName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text(DeleteGroupValidator.CONFIRMATION_KEYWORD) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Characters,
                        imeAction = ImeAction.Done,
                    ),
                    trailingIcon = {
                        if (input.isNotEmpty()) {
                            IconButton(onClick = { input = "" }) {
                                Icon(
                                    imageVector = Icons.Filled.Clear,
                                    contentDescription = "Clear",
                                )
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FlashpaperColors.RecordCrimson,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.24f),
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = FlashpaperColors.RecordCrimson,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmDelete(input) },
                enabled = isValid,
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlashpaperColors.RecordCrimson,
                    contentColor = Color.White,
                    disabledContainerColor = FlashpaperColors.RecordCrimson.copy(alpha = 0.30f),
                    disabledContentColor = Color.White.copy(alpha = 0.45f),
                ),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    haptics?.play(HapticCue.CANCEL)
                    onDismiss()
                },
            ) {
                Text("Cancel", color = Color.White.copy(alpha = 0.8f))
            }
        },
    )
}

data class GroupEditorUiState(
    val isNewGroup: Boolean = true,
    val groupId: String? = null,
    val isOwned: Boolean = true,
    val originalName: String = "",
    val nameInput: String = "",
    val originalIconSpec: GroupIconSpec? = null,
    val iconSpec: GroupIconSpec = GroupIconSpec(),
    val selectedTint: GroupIconTint = GroupIconTint.BLUE,
    val customPhotoChanged: Boolean = false,
    val existingIconUrl: String? = null,
    val isSaving: Boolean = false,
    val isDeleting: Boolean = false,
    val errorMessage: String? = null,
    val emojiError: String? = null,
) {
    val trimmedName: String
        get() = nameInput.trim()

    val previewLabel: String
        get() = trimmedName.ifEmpty { "Group Name" }

    val showsMembersHint: Boolean
        get() = iconSpec.mark is GroupIconMark.Members

    val showsBackgroundTints: Boolean
        get() = iconSpec.mark is GroupIconMark.Symbol || iconSpec.mark is GroupIconMark.Emoji

    val canSave: Boolean
        get() = !isSaving && !isDeleting && trimmedName.isNotEmpty() && (
            isNewGroup ||
                trimmedName != originalName ||
                iconSpec != originalIconSpec ||
                customPhotoChanged
            )

    val canDelete: Boolean
        get() = !isNewGroup && isOwned && groupId != null && !isSaving && !isDeleting
}

private data class GroupEditorSaveSnapshot(
    val state: GroupEditorUiState,
    val customPhotoPngBytes: ByteArray?,
)

class GroupEditorViewModel(
    existingGroup: FlashGroup?,
    private val groupRepository: GroupRepository,
    private val haptics: HapticsEngine? = null,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private val initialIconSpec: GroupIconSpec = existingGroup?.iconSpec ?: GroupIconSpec()
    private val _uiState = MutableStateFlow(
        GroupEditorUiState(
            isNewGroup = existingGroup == null,
            groupId = existingGroup?.id,
            isOwned = existingGroup?.isOwned ?: true,
            originalName = existingGroup?.name.orEmpty(),
            nameInput = existingGroup?.name.orEmpty(),
            originalIconSpec = existingGroup?.iconSpec,
            iconSpec = initialIconSpec,
            selectedTint = initialIconSpec.tint,
            existingIconUrl = existingGroup?.iconUrl,
        ),
    )
    val uiState: StateFlow<GroupEditorUiState> = _uiState.asStateFlow()

    private val _customPhotoBitmap = MutableStateFlow<Bitmap?>(null)
    val customPhotoBitmap: StateFlow<Bitmap?> = _customPhotoBitmap.asStateFlow()

    private var customPhotoPngBytes: ByteArray? = null

    fun updateName(value: String) {
        _uiState.update { it.copy(nameInput = value) }
    }

    fun selectSymbol(symbolId: String) {
        if (symbolId !in GroupIconCodec.ALLOWED_SYMBOLS) return
        haptics?.play(HapticCue.SELECTION)
        customPhotoPngBytes = null
        _customPhotoBitmap.value = null
        _uiState.update { state ->
            state.copy(
                iconSpec = GroupIconSpec(
                    mark = GroupIconMark.Symbol(symbolId),
                    tint = state.selectedTint,
                ),
                customPhotoChanged = false,
                emojiError = null,
            )
        }
    }

    fun selectEmoji(rawInput: String): Boolean {
        val trimmed = rawInput.trim()
        if (!GroupIconCodec.isValidEmoji(trimmed)) {
            haptics?.play(HapticCue.WARNING)
            _uiState.update { it.copy(emojiError = "Enter a single emoji character.") }
            return false
        }
        haptics?.play(HapticCue.SELECTION)
        customPhotoPngBytes = null
        _customPhotoBitmap.value = null
        _uiState.update { state ->
            state.copy(
                iconSpec = GroupIconSpec(
                    mark = GroupIconMark.Emoji(trimmed),
                    tint = state.selectedTint,
                ),
                customPhotoChanged = false,
                emojiError = null,
            )
        }
        return true
    }

    fun selectMembers() {
        haptics?.play(HapticCue.SELECTION)
        customPhotoPngBytes = null
        _customPhotoBitmap.value = null
        _uiState.update { state ->
            state.copy(
                iconSpec = GroupIconSpec(
                    mark = GroupIconMark.Members,
                    tint = GroupIconTint.BLUE,
                ),
                customPhotoChanged = false,
                emojiError = null,
            )
        }
    }

    fun selectTint(tint: GroupIconTint) {
        val current = _uiState.value
        val mark = current.iconSpec.mark
        if (mark !is GroupIconMark.Symbol && mark !is GroupIconMark.Emoji) return
        haptics?.play(HapticCue.SELECTION)
        _uiState.update { state ->
            state.copy(
                selectedTint = tint,
                iconSpec = GroupIconSpec(mark = mark, tint = tint),
            )
        }
    }

    fun applyCustomPhoto(
        pngBytes: ByteArray,
        previewBitmap: Bitmap?,
        alreadyStripped: Boolean = false,
    ) {
        val stripped = if (alreadyStripped) {
            pngBytes
        } else {
            GroupIconCodec.removePngTextChunk(pngBytes, GroupIconCodec.PNG_DESCRIPTION_KEYWORD)
        }
        customPhotoPngBytes = stripped
        _customPhotoBitmap.value = previewBitmap
        haptics?.play(HapticCue.SELECTION)
        _uiState.update { state ->
            state.copy(
                iconSpec = GroupIconSpec(mark = GroupIconMark.CustomPhoto, tint = state.selectedTint),
                customPhotoChanged = true,
                emojiError = null,
            )
        }
    }

    fun reportPhotoError(message: String) {
        haptics?.play(HapticCue.ERROR)
        _uiState.update { it.copy(errorMessage = message) }
    }

    fun clearEmojiError() {
        _uiState.update { it.copy(emojiError = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    /**
     * Produces the 512x512 PNG payload with embedded `"FlashpaperIcon/1 "` metadata chunk when
     * the icon changed (or for a brand-new group), or `null` when only the name changed.
     */
    fun buildPngBytesForSave(): ByteArray? = buildPngBytesForSave(
        GroupEditorSaveSnapshot(_uiState.value, customPhotoPngBytes?.copyOf()),
    )

    private fun buildPngBytesForSave(snapshot: GroupEditorSaveSnapshot): ByteArray? {
        val state = snapshot.state
        return when {
            state.customPhotoChanged -> snapshot.customPhotoPngBytes
            state.isNewGroup || state.iconSpec != state.originalIconSpec -> {
                if (state.iconSpec.mark is GroupIconMark.CustomPhoto) {
                    snapshot.customPhotoPngBytes
                } else {
                    GroupIconCodec.renderGroupIconPng(
                        spec = state.iconSpec,
                        sizePx = GroupIconCodec.DEFAULT_ICON_SIZE_PX,
                        thumbnail = false,
                    )
                }
            }
            else -> null
        }
    }

    fun save(onSaved: (FlashGroup) -> Unit) {
        val snapshot = GroupEditorSaveSnapshot(_uiState.value, customPhotoPngBytes?.copyOf())
        val state = snapshot.state
        if (!state.canSave) return

        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(isSaving = true, errorMessage = null) }

        viewModelScope.launch {
            val pngBytes = withContext(workDispatcher) {
                runCatching { buildPngBytesForSave(snapshot) }.getOrNull()
            }
            val result = if (state.isNewGroup || state.groupId == null) {
                groupRepository.createGroup(
                    name = state.trimmedName,
                    iconSpec = state.iconSpec,
                    iconPngBytes = pngBytes,
                )
            } else {
                groupRepository.updateGroup(
                    groupId = state.groupId,
                    name = state.trimmedName,
                    iconSpec = state.iconSpec,
                    iconPngBytes = pngBytes,
                )
            }
            result.onSuccess { savedGroup ->
                haptics?.play(HapticCue.SUCCESS)
                _uiState.update { it.copy(isSaving = false) }
                onSaved(savedGroup)
            }.onFailure { error ->
                haptics?.play(HapticCue.ERROR)
                _uiState.update {
                    it.copy(
                        isSaving = false,
                        errorMessage = error.localizedMessage ?: "Couldn't save group.",
                    )
                }
            }
        }
    }

    fun deleteGroup(confirmationInput: String, onDeleted: () -> Unit): Boolean {
        val state = _uiState.value
        val targetId = state.groupId ?: return false
        if (!state.canDelete || !DeleteGroupValidator.isConfirmationValid(confirmationInput)) {
            return false
        }
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(isDeleting = true, errorMessage = null) }
        viewModelScope.launch {
            val result = groupRepository.deleteGroup(targetId)
            haptics?.confirm(result.isSuccess)
            result.onSuccess {
                _uiState.update { it.copy(isDeleting = false) }
                onDeleted()
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        isDeleting = false,
                        errorMessage = error.localizedMessage ?: "Couldn't delete group.",
                    )
                }
            }
        }
        return true
    }

    class Factory(
        private val existingGroup: FlashGroup?,
        private val groupRepository: GroupRepository,
        private val haptics: HapticsEngine? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            GroupEditorViewModel(
                existingGroup = existingGroup,
                groupRepository = groupRepository,
                haptics = haptics,
            ) as T
    }
}

private val QuickEmojiSuggestions: List<String> = listOf(
    "🔥", "🎉", "❤️", "🏀", "🍕", "✈️", "🎸", "🐶",
    "🌴", "🎮", "☕️", "⚡", "🌈", "🪩", "📸", "🏠",
)

/**
 * Full group creator and editor mirroring Apple's `GroupEditorViewController.swift`:
 * - Live `136dp x 136dp` (`32dp` radius) rounded tile preview with overlaid name shadow.
 * - Group name field with word capitalization & clear button.
 * - Icon source selector: `Emoji` (validated single emoji via [GroupIconCodec.isValidEmoji]),
 *   `Photo` (Android Photo Picker scaled to 512x512 PNG), and `Members` (live [GroupMemberGrid]).
 * - All 10 curated symbols ([GroupIconSpec.CURATED_SYMBOLS]) in two 5-column rows.
 * - All 7 appearance-invariant sRGB background tint chips ([GroupIconTint.entries]).
 * - Renders 512x512 PNG with embedded `"FlashpaperIcon/1 "` metadata chunk via [GroupIconCodec].
 * - Destructive `"Delete Group"` button (when editing owned groups) opening [DeleteGroupDialog].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupEditorScreen(
    groupRepository: GroupRepository,
    existingGroup: FlashGroup? = null,
    haptics: HapticsEngine? = null,
    currentUserUid: String? = null,
    onDismiss: () -> Unit,
    onSaved: (FlashGroup) -> Unit = { onDismiss() },
    onDeleted: () -> Unit = onDismiss,
    modifier: Modifier = Modifier,
    peerNotifications: PeerNotifications? = null,
) {
    val newGroupInstanceKey = rememberSaveable(existingGroup?.id) { UUID.randomUUID().toString() }
    val viewModelKey = existingGroup?.id ?: "new_group_editor_$newGroupInstanceKey"
    val viewModel: GroupEditorViewModel = viewModel(
        key = viewModelKey,
        factory = remember(existingGroup?.id, groupRepository, haptics) {
            GroupEditorViewModel.Factory(
                existingGroup = existingGroup,
                groupRepository = groupRepository,
                haptics = haptics,
            )
        },
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val customPhotoBitmap by viewModel.customPhotoBitmap.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current

    var creatingLink by remember(existingGroup?.id) { mutableStateOf(false) }
    val canSave = state.canSave && !creatingLink
    var showEmojiDialog by remember { mutableStateOf(false) }
    var showDeleteDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = state.isSaving || state.isDeleting) { }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                loadScaledGroupPhotoPng(context, uri, GroupIconCodec.DEFAULT_ICON_SIZE_PX)?.let { (rawPng, bmp) ->
                    GroupIconCodec.removePngTextChunk(rawPng, GroupIconCodec.PNG_DESCRIPTION_KEYWORD) to bmp
                }
            }
            if (loaded != null) {
                viewModel.applyCustomPhoto(
                    pngBytes = loaded.first,
                    previewBitmap = loaded.second,
                    alreadyStripped = true,
                )
            } else {
                viewModel.reportPhotoError("Unable to open this photo.")
            }
        }
    }

    val screenTitle = if (state.isNewGroup) "New Group" else "Edit Group"
    val saveLabel = if (state.isNewGroup) "Create" else "Save"
    val activeTintColor = groupIconTintColor(state.selectedTint)

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = FlashpaperColors.BackgroundDark,
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = screenTitle,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                },
                navigationIcon = {
                    TextButton(
                        enabled = !state.isSaving && !state.isDeleting,
                        onClick = {
                            keyboardController?.hide()
                            haptics?.play(HapticCue.CANCEL)
                            onDismiss()
                        },
                    ) {
                        Text(
                            text = "Cancel",
                            color = FlashpaperColors.SelectionBlue,
                        )
                    }
                },
                actions = {
                    if (state.isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(end = 16.dp)
                                .size(22.dp),
                            strokeWidth = 2.5.dp,
                            color = FlashpaperColors.SelectionBlue,
                        )
                    } else {
                        TextButton(
                            enabled = canSave,
                            onClick = {
                                keyboardController?.hide()
                                viewModel.save(onSaved)
                            },
                        ) {
                            Text(
                                text = saveLabel,
                                fontWeight = FontWeight.SemiBold,
                                color = if (canSave) {
                                    FlashpaperColors.SelectionBlue
                                } else {
                                    Color.White.copy(alpha = 0.35f)
                                },
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = FlashpaperColors.BackgroundDark,
                ),
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Live 136dp x 136dp rounded camera-tile preview (32dp continuous corner radius)
            Box(
                modifier = Modifier
                    .size(136.dp)
                    .clip(RoundedCornerShape(32.dp)),
            ) {
                AnimatedContent(
                    targetState = state.iconSpec to customPhotoBitmap,
                    transitionSpec = {
                        fadeIn(tween(180)) togetherWith fadeOut(tween(180))
                    },
                    label = "groupIconPreviewTransition",
                ) { (spec, bitmap) ->
                    GroupIconTile(
                        iconSpec = spec,
                        members = existingGroup?.members.orEmpty(),
                        currentUserUid = currentUserUid,
                        customPhotoUrl = state.existingIconUrl,
                        customPhotoBitmap = bitmap,
                        isThumbnail = false,
                        shape = RectangleShape,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                Text(
                    text = state.previewLabel,
                    style = TextStyle(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        shadow = Shadow(
                            color = Color.Black.copy(alpha = 0.65f),
                            offset = Offset.Zero,
                            blurRadius = 6f,
                        ),
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(start = 10.dp, end = 10.dp, bottom = 7.dp),
                )
            }

            Spacer(Modifier.height(22.dp))

            // Group Name Input
            OutlinedTextField(
                value = state.nameInput,
                onValueChange = { viewModel.updateName(it) },
                enabled = !state.isSaving && !state.isDeleting,
                placeholder = {
                    Text(
                        text = "Group Name",
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                        color = Color.White.copy(alpha = 0.42f),
                    )
                },
                textStyle = MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    color = Color.White,
                ),
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Words,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { keyboardController?.hide() },
                ),
                trailingIcon = {
                    if (state.nameInput.isNotEmpty() && !state.isSaving) {
                        IconButton(onClick = { viewModel.updateName("") }) {
                            Icon(
                                imageVector = Icons.Filled.Clear,
                                contentDescription = "Clear group name",
                                tint = Color.White.copy(alpha = 0.55f),
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(17.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = FlashpaperColors.SurfaceDark,
                    unfocusedContainerColor = FlashpaperColors.SurfaceDark,
                    focusedBorderColor = FlashpaperColors.SelectionBlue,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                    cursorColor = FlashpaperColors.SelectionBlue,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
            )

            Spacer(Modifier.height(14.dp))

            if (existingGroup != null && existingGroup.isOwned && existingGroup.ownerUid == currentUserUid && peerNotifications != null) {
                GroupInviteLink(
                    group = existingGroup,
                    createInviteLink = peerNotifications::createPhoneLink,
                    canonicalPhoneLink = peerNotifications::canonicalPhoneLink,
                    haptics = haptics,
                    enabled = !state.isSaving && !state.isDeleting,
                    onLoading = {
                        creatingLink = it
                        if (it) keyboardController?.hide()
                    },
                )
                Spacer(Modifier.height(14.dp))
            }

            // Icon Source Selector Row: Emoji / Photo / Members
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val emojiSelected = state.iconSpec.mark is GroupIconMark.Emoji
                val photoSelected = state.iconSpec.mark is GroupIconMark.CustomPhoto
                val membersSelected = state.iconSpec.mark is GroupIconMark.Members

                IconSourceCard(
                    title = "Emoji",
                    icon = Icons.Filled.Mood,
                    selected = emojiSelected,
                    selectedColor = activeTintColor,
                    enabled = !state.isSaving && !state.isDeleting,
                    onClick = {
                        keyboardController?.hide()
                        haptics?.play(HapticCue.TAP)
                        viewModel.clearEmojiError()
                        showEmojiDialog = true
                    },
                    modifier = Modifier.weight(1f),
                )
                IconSourceCard(
                    title = "Photo",
                    icon = Icons.Filled.Photo,
                    selected = photoSelected,
                    selectedColor = activeTintColor,
                    enabled = !state.isSaving && !state.isDeleting,
                    onClick = {
                        keyboardController?.hide()
                        haptics?.play(HapticCue.TAP)
                        photoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
                IconSourceCard(
                    title = "Members",
                    icon = Icons.Filled.Groups,
                    selected = membersSelected,
                    selectedColor = FlashpaperColors.SelectionBlue,
                    enabled = !state.isSaving && !state.isDeleting,
                    onClick = {
                        keyboardController?.hide()
                        viewModel.selectMembers()
                    },
                    modifier = Modifier.weight(1f),
                )
            }

            AnimatedVisibility(visible = state.showsMembersHint) {
                Text(
                    text = "Each person sees the other members\u2019 photos or initials.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                )
            }

            Spacer(Modifier.height(24.dp))

            // Curated Symbols Section (10 symbols in 2 rows of 5)
            SectionHeading(text = "Symbols")
            Spacer(Modifier.height(12.dp))

            val symbols = GroupIconSpec.CURATED_SYMBOLS
            val symbolRows = remember(symbols) { symbols.chunked(5) }
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                symbolRows.forEach { rowSymbols ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowSymbols.forEach { symbolId ->
                            val isSelected = state.iconSpec.mark == GroupIconMark.Symbol(symbolId)
                            val label = GroupIconCodec.CURATED_SYMBOL_LABELS[symbolId] ?: symbolId
                            Surface(
                                onClick = {
                                    keyboardController?.hide()
                                    viewModel.selectSymbol(symbolId)
                                },
                                enabled = !state.isSaving && !state.isDeleting,
                                shape = RoundedCornerShape(16.dp),
                                color = if (isSelected) activeTintColor else FlashpaperColors.SurfaceDark,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .semantics {
                                        contentDescription = label
                                        selected = isSelected
                                    },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = curatedSymbolVector(symbolId),
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Background Tint Chips (7 sRGB swatches — hidden for Members & Custom Photo)
            AnimatedVisibility(visible = state.showsBackgroundTints) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 28.dp),
                ) {
                    SectionHeading(text = "Background")
                    Spacer(Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GroupIconTint.entries.forEach { tint ->
                            val tintColor = groupIconTintColor(tint)
                            val isSelected = state.iconSpec.tint == tint
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .semantics {
                                        contentDescription = tint.rawValue.replaceFirstChar { it.uppercaseChar() }
                                        selected = isSelected
                                    }
                                    .clickable(enabled = !state.isSaving && !state.isDeleting) {
                                        keyboardController?.hide()
                                        viewModel.selectTint(tint)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (isSelected) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .border(2.5.dp, tintColor, CircleShape)
                                            .padding(4.dp)
                                            .background(tintColor, CircleShape),
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .size(32.dp)
                                            .background(tintColor, CircleShape),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Delete Group button (owned existing groups only)
            if (state.canDelete && !creatingLink) {
                Spacer(Modifier.height(36.dp))
                OutlinedButton(
                    onClick = {
                        keyboardController?.hide()
                        haptics?.play(HapticCue.TAP)
                        showDeleteDialog = true
                    },
                    enabled = !state.isSaving && !state.isDeleting,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, FlashpaperColors.RecordCrimson.copy(alpha = 0.55f)),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = FlashpaperColors.RecordCrimson,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Delete Group",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    if (showEmojiDialog) {
        EmojiPickerDialog(
            currentEmoji = (state.iconSpec.mark as? GroupIconMark.Emoji)?.emoji.orEmpty(),
            errorMessage = state.emojiError,
            onDismiss = {
                haptics?.play(HapticCue.CANCEL)
                viewModel.clearEmojiError()
                showEmojiDialog = false
            },
            onSelectEmoji = { candidate ->
                if (viewModel.selectEmoji(candidate)) {
                    showEmojiDialog = false
                }
            },
        )
    }

    if (showDeleteDialog) {
        DeleteGroupDialog(
            groupName = state.previewLabel,
            haptics = haptics,
            onDismiss = { showDeleteDialog = false },
            onConfirmDelete = { confirmation ->
                val accepted = viewModel.deleteGroup(confirmation) {
                    showDeleteDialog = false
                    onDeleted()
                }
                if (accepted) {
                    showDeleteDialog = false
                }
            },
        )
    }

    state.errorMessage?.let { errorMsg ->
        AlertDialog(
            onDismissRequest = { viewModel.clearError() },
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = Color.White.copy(alpha = 0.85f),
            title = { Text(screenTitle) },
            text = { Text(errorMsg) },
            confirmButton = {
                TextButton(onClick = { viewModel.clearError() }) {
                    Text("Done", color = FlashpaperColors.SelectionBlue)
                }
            },
        )
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { heading() },
    )
}

@Composable
private fun IconSourceCard(
    title: String,
    icon: ImageVector,
    selected: Boolean,
    selectedColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) selectedColor else FlashpaperColors.SurfaceDark,
        border = BorderStroke(
            width = 0.75.dp,
            color = if (selected) Color.White.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.12f),
        ),
        modifier = modifier
            .height(66.dp)
            .semantics {
                this.selected = selected
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun EmojiPickerDialog(
    currentEmoji: String,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onSelectEmoji: (String) -> Unit,
) {
    var input by remember { mutableStateOf(currentEmoji) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FlashpaperColors.SurfaceDark,
        titleContentColor = Color.White,
        title = {
            Text(
                text = "Choose Group Emoji",
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    placeholder = { Text("Type any emoji (e.g. 🔥)") },
                    singleLine = true,
                    isError = errorMessage != null,
                    supportingText = errorMessage?.let { msg ->
                        { Text(msg, color = FlashpaperColors.RecordCrimson) }
                    },
                    textStyle = MaterialTheme.typography.headlineSmall.copy(
                        textAlign = TextAlign.Center,
                        color = Color.White,
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FlashpaperColors.SelectionBlue,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.24f),
                        cursorColor = FlashpaperColors.SelectionBlue,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                val emojiRows = remember { QuickEmojiSuggestions.chunked(4) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    emojiRows.forEach { row ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            row.forEach { emoji ->
                                Surface(
                                    onClick = { onSelectEmoji(emoji) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = FlashpaperColors.SurfaceElevatedDark,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = emoji,
                                            fontSize = 24.sp,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSelectEmoji(input) },
                enabled = input.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = FlashpaperColors.SelectionBlue,
                    contentColor = Color.White,
                ),
            ) {
                Text("Use Emoji")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = Color.White.copy(alpha = 0.8f))
            }
        },
    )
}

/**
 * Decodes a picked photo [Uri], center-crops to a square, scales to [targetSizePx]x[targetSizePx],
 * and compresses to PNG bytes (mirroring Apple's `image.scale(to: 512)`).
 */
private fun loadScaledGroupPhotoPng(
    context: Context,
    uri: Uri,
    targetSizePx: Int,
): Pair<ByteArray, Bitmap>? = runCatching {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

    var sampleSize = 1
    while (bounds.outWidth / (sampleSize * 2) >= targetSizePx &&
        bounds.outHeight / (sampleSize * 2) >= targetSizePx
    ) {
        sampleSize *= 2
    }

    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    val decoded = resolver.openInputStream(uri)?.use { stream ->
        BitmapFactory.decodeStream(stream, null, decodeOpts)
    } ?: return@runCatching null

    val squareSide = min(decoded.width, decoded.height)
    val startX = (decoded.width - squareSide) / 2
    val startY = (decoded.height - squareSide) / 2
    val cropped = Bitmap.createBitmap(decoded, startX, startY, squareSide, squareSide)
    if (cropped !== decoded) decoded.recycle()

    val scaled = Bitmap.createScaledBitmap(cropped, targetSizePx, targetSizePx, true)
    if (scaled !== cropped) cropped.recycle()

    val output = ByteArrayOutputStream()
    if (!scaled.compress(Bitmap.CompressFormat.PNG, 100, output)) {
        scaled.recycle()
        return@runCatching null
    }
    output.toByteArray() to scaled
}.getOrNull()
