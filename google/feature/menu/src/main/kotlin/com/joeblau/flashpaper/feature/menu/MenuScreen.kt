package com.joeblau.flashpaper.feature.menu

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.PersonSearch
import androidx.compose.material.icons.rounded.PrivacyTip
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import com.joeblau.flashpaper.core.design.FlashpaperModalBottomSheet
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.haptics.confirm
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.UserRepository
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import com.joeblau.flashpaper.core.music.MusicProviderMeta
import com.joeblau.flashpaper.core.music.ProviderBadgeIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Manual cloud message flush window mirroring Apple's `MessageFlushWindow`
 * in `CKContainer+Messages.swift:57-94`.
 */
enum class MessageFlushWindow(
    val title: String,
    val shortDescription: String,
    val isDestructive: Boolean = false,
) {
    ONE_WEEK(
        title = "Older than 1 Week",
        shortDescription = "older than 1 week",
    ),
    ONE_MONTH(
        title = "Older than 1 Month",
        shortDescription = "older than 1 month",
    ),
    ONE_YEAR(
        title = "Older than 1 Year",
        shortDescription = "older than 1 year",
    ),
    ALL(
        title = "All Eligible Messages",
        shortDescription = "undownloaded",
        isDestructive = true,
    ),
}

/**
 * Server auto-flush retention policy mirroring Apple's `AutoFlushPolicy`
 * in `CKContainer+Messages.swift:96-140`.
 */
enum class AutoFlushPolicy(
    val title: String,
    val subtitle: String,
    val flushWindow: MessageFlushWindow?,
) {
    OFF(
        title = "Off",
        subtitle = "Off — keep undownloaded messages until opened",
        flushWindow = null,
    ),
    ONE_WEEK(
        title = "1 Week",
        subtitle = "Automatically flush messages older than 1 week",
        flushWindow = MessageFlushWindow.ONE_WEEK,
    ),
    ONE_MONTH(
        title = "1 Month",
        subtitle = "Automatically flush messages older than 1 month",
        flushWindow = MessageFlushWindow.ONE_MONTH,
    ),
    ONE_YEAR(
        title = "1 Year",
        subtitle = "Automatically flush messages older than 1 year",
        flushWindow = MessageFlushWindow.ONE_YEAR,
    ),
}

/**
 * Pure invitation message builder mirroring `apple/Flashpaper/Types/World/CloudKit/GroupInvitation.swift`.
 */
object GroupInvitationFormatter {
    fun ownedGroups(groups: List<FlashGroup>): List<FlashGroup> =
        groups.filter { it.isOwned }

    fun displayName(group: FlashGroup): String =
        group.name.trim().ifEmpty { "Group" }

    fun formatGroupInvite(groupName: String, shareUrl: String): String {
        val cleanName = groupName.trim().ifEmpty { "Group" }
        return "Join “$cleanName” on Flashpaper\n$shareUrl"
    }

    fun formatAppInvite(playStoreLink: String? = null): String {
        val cleanStore = playStoreLink?.trim()?.takeIf { it.startsWith("https://") }
        return if (cleanStore != null) {
            "Try Flashpaper with me!\n$cleanStore"
        } else {
            "Try Flashpaper with me!\nhttps://${Constants.INVITE_HOST}"
        }
    }
}

/**
 * Pure validation helper for in-app permanent account deletion confirmation.
 */
object DeleteAccountValidator {
    const val CONFIRMATION_KEYWORD: String = "DELETE"

    fun isConfirmed(input: String): Boolean =
        input.trim().equals(CONFIRMATION_KEYWORD, ignoreCase = true)
}

/**
 * Immutable UI state for [MenuScreen].
 */
data class MenuUiState(
    val user: FlashUser? = null,
    val groups: List<FlashGroup> = emptyList(),
    val ownedGroups: List<FlashGroup> = GroupInvitationFormatter.ownedGroups(groups),
    val autoSaveEnabled: Boolean = false,
    val visualizerEnabled: Boolean = false,
    val musicPreference: MusicProviderType = MusicProviderType.AUTOMATIC,
    val resolvedMusicProvider: MusicProviderType = MusicProviderType.YOUTUBE_MUSIC,
    val autoFlushPolicy: AutoFlushPolicy = AutoFlushPolicy.OFF,
    val isUpdatingAutoFlushPolicy: Boolean = false,
    val isFlushingMessages: Boolean = false,
    val isPreparingInvite: Boolean = false,
    val showInviteGroupPicker: Boolean = false,
    val showFlushSheet: Boolean = false,
    val showAutoFlushSheet: Boolean = false,
    val showSignOutConfirm: Boolean = false,
    val isSigningOut: Boolean = false,
    val showDeleteAccountConfirm: Boolean = false,
    val deleteAccountInput: String = "",
    val isDeletingAccount: Boolean = false,
    val deleteAccountError: String? = null,
    val alertTitle: String? = null,
    val alertMessage: String? = null,
    val toastMessage: String? = null,
) {
    val canConfirmDeleteAccount: Boolean
        get() = DeleteAccountValidator.isConfirmed(deleteAccountInput) && !isDeletingAccount && !isSigningOut
    val displayName: String
        get() = user?.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: "Flashpaper User"

    val musicSubtitle: String
        get() = if (musicPreference == MusicProviderType.AUTOMATIC) {
            "Automatic · ${MusicProviderMeta.title(resolvedMusicProvider)}"
        } else {
            MusicProviderMeta.title(resolvedMusicProvider)
        }
}

/**
 * Stateful coordinator for [MenuScreen] implementing 1:1 parity with `MenuViewController.swift`:
 * - Profile avatar & metadata observation
 * - Auto-Save & Touch Visualizer toggles (`HapticCue.SELECTION`)
 * - Owned-group / app Invite share flow (`HapticCue.TAP`, error -> `HapticCue.ERROR`)
 * - Manual cloud message flush with confirmation & count toast (`TAP`/`WARNING` -> `SUCCESS`/`ERROR`)
 * - Auto-Flush server retention policy picker (`HapticCue.SELECTION`)
 * - Confirmed Sign Out flow (`HapticCue.WARNING` -> `HapticCue.TAP`)
 */
class MenuController(
    private val createInviteLink: suspend (FlashGroup) -> String,
    private val appPreferences: AppPreferencesRepository,
    private val userRepository: UserRepository,
    private val groupRepository: GroupRepository,
    private val messageRepository: MessageRepository,
    private val authRepository: AuthRepository,
    private val haptics: HapticsEngine? = null,
    private val resolvedMusicProviderFlow: StateFlow<MusicProviderType>? = null,
    initialAutoFlushPolicy: AutoFlushPolicy = AutoFlushPolicy.OFF,
    private val autoFlushPolicyFlow: StateFlow<AutoFlushPolicy>? = null,
    /** Persists the selected policy. The controller awaits it before running any automatic flush. */
    private val onAutoFlushPolicyChanged: (suspend (AutoFlushPolicy) -> Unit)? = null,
    private val onManualFlush: (suspend (MessageFlushWindow) -> Result<Int>)? = null,
    private val playStoreInviteUrl: String? = null,
    private val onDeleteAccount: (suspend () -> Result<Unit>)? = null,
    private val externalDeletingAccountFlow: StateFlow<Boolean>? = null,
    scope: CoroutineScope? = null,
) {
    private val _uiState = MutableStateFlow(
        MenuUiState(
            user = userRepository.currentUser.value,
            groups = groupRepository.groups.value,
            autoSaveEnabled = appPreferences.autoSaveEnabled.value,
            visualizerEnabled = appPreferences.visualizerEnabled.value,
            musicPreference = appPreferences.musicProvider.value,
            resolvedMusicProvider = resolveInitialMusicProvider(),
            autoFlushPolicy = initialAutoFlushPolicy,
            isSigningOut = authRepository.isSigningOut.value,
            isDeletingAccount = externalDeletingAccountFlow?.value ?: false,
        ),
    )
    val uiState: StateFlow<MenuUiState> = _uiState.asStateFlow()

    init {
        scope?.launch {
            authRepository.isSigningOut.collectLatest { signingOut ->
                _uiState.update { it.copy(isSigningOut = signingOut) }
            }
        }
        if (externalDeletingAccountFlow != null && scope != null) {
            scope.launch {
                externalDeletingAccountFlow.collectLatest { deleting ->
                    _uiState.update { it.copy(isDeletingAccount = deleting) }
                }
            }
        }
        scope?.launch {
            userRepository.currentUser.collectLatest { user ->
                _uiState.update { it.copy(user = user) }
            }
        }
        scope?.launch {
            groupRepository.groups.collectLatest { groups ->
                val owned = GroupInvitationFormatter.ownedGroups(groups)
                _uiState.update { it.copy(groups = groups, ownedGroups = owned) }
            }
        }
        scope?.launch {
            appPreferences.autoSaveEnabled.collectLatest { enabled ->
                _uiState.update { it.copy(autoSaveEnabled = enabled) }
            }
        }
        scope?.launch {
            appPreferences.visualizerEnabled.collectLatest { enabled ->
                _uiState.update { it.copy(visualizerEnabled = enabled) }
            }
        }
        scope?.launch {
            appPreferences.musicProvider.collectLatest { pref ->
                val resolved = resolvedMusicProviderFlow?.value ?: defaultResolvedFor(pref)
                _uiState.update {
                    it.copy(
                        musicPreference = pref,
                        resolvedMusicProvider = resolved,
                    )
                }
            }
        }
        if (resolvedMusicProviderFlow != null && scope != null) {
            scope.launch {
                resolvedMusicProviderFlow.collectLatest { resolved ->
                    _uiState.update { it.copy(resolvedMusicProvider = resolved) }
                }
            }
        }
        if (autoFlushPolicyFlow != null && scope != null) {
            scope.launch {
                autoFlushPolicyFlow.collectLatest { policy ->
                    _uiState.update { it.copy(autoFlushPolicy = policy) }
                }
            }
        }
    }

    fun refreshDynamicState() {
        val pref = appPreferences.musicProvider.value
        val resolved = resolvedMusicProviderFlow?.value ?: defaultResolvedFor(pref)
        val currentGroups = groupRepository.groups.value
        val owned = GroupInvitationFormatter.ownedGroups(currentGroups)
        _uiState.update {
            it.copy(
                user = userRepository.currentUser.value,
                groups = currentGroups,
                ownedGroups = owned,
                autoSaveEnabled = appPreferences.autoSaveEnabled.value,
                visualizerEnabled = appPreferences.visualizerEnabled.value,
                musicPreference = pref,
                resolvedMusicProvider = resolved,
                autoFlushPolicy = autoFlushPolicyFlow?.value ?: it.autoFlushPolicy,
                isSigningOut = authRepository.isSigningOut.value,
                isDeletingAccount = externalDeletingAccountFlow?.value ?: it.isDeletingAccount,
            )
        }
    }

    fun onClose() {
        haptics?.play(HapticCue.CANCEL)
    }

    suspend fun setAutoSave(enabled: Boolean) {
        haptics?.play(HapticCue.SELECTION)
        appPreferences.setAutoSave(enabled)
        _uiState.update { it.copy(autoSaveEnabled = appPreferences.autoSaveEnabled.value) }
    }

    suspend fun toggleAutoSave() {
        setAutoSave(!appPreferences.autoSaveEnabled.value)
    }

    suspend fun setVisualizerEnabled(enabled: Boolean) {
        haptics?.play(HapticCue.SELECTION)
        appPreferences.setVisualizerEnabled(enabled)
        _uiState.update { it.copy(visualizerEnabled = appPreferences.visualizerEnabled.value) }
    }

    suspend fun toggleVisualizer() {
        setVisualizerEnabled(!appPreferences.visualizerEnabled.value)
    }

    /**
     * Exact 1:1 port of `MenuViewController.startInvite`:
     * - 0 owned groups -> immediately shares general Flashpaper app invitation.
     * - 1 owned group -> creates a fresh single-use group invitation.
     * - >1 owned groups -> presents the group picker sheet.
     */
    suspend fun requestInvite(onShareText: (String) -> Unit) {
        if (_uiState.value.isPreparingInvite) return
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(isPreparingInvite = true) }

        try {
            var allGroups = groupRepository.groups.value
            if (allGroups.isEmpty()) {
                allGroups = groupRepository.fetchAllGroups().getOrThrow()
            }
            val owned = GroupInvitationFormatter.ownedGroups(allGroups)
            _uiState.update { it.copy(groups = allGroups, ownedGroups = owned) }
            when {
                owned.size > 1 -> {
                    _uiState.update {
                        it.copy(
                            isPreparingInvite = false,
                            showInviteGroupPicker = true,
                        )
                    }
                }
                owned.size == 1 -> {
                    prepareAndShareGroupInvite(owned.first(), onShareText)
                }
                else -> {
                    _uiState.update { it.copy(isPreparingInvite = false) }
                    onShareText(GroupInvitationFormatter.formatAppInvite(playStoreInviteUrl))
                }
            }
        } catch (e: CancellationException) {
            _uiState.update { it.copy(isPreparingInvite = false) }
            throw e
        } catch (t: Throwable) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update {
                it.copy(
                    isPreparingInvite = false,
                    alertTitle = "Couldn’t create invite",
                    alertMessage = t.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Please try again.",
                )
            }
        }
    }

    suspend fun selectInviteGroup(group: FlashGroup, onShareText: (String) -> Unit) {
        if (_uiState.value.isPreparingInvite) return
        haptics?.play(HapticCue.TAP)
        _uiState.update {
            it.copy(
                showInviteGroupPicker = false,
                isPreparingInvite = true,
            )
        }
        prepareAndShareGroupInvite(group, onShareText)
    }

    fun dismissInviteGroupPicker() {
        haptics?.play(HapticCue.CANCEL)
        _uiState.update { it.copy(showInviteGroupPicker = false) }
    }

    fun openFlushSheet() {
        if (_uiState.value.isFlushingMessages) return
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(showFlushSheet = true) }
    }

    fun dismissFlushSheet() {
        haptics?.play(HapticCue.CANCEL)
        _uiState.update { it.copy(showFlushSheet = false) }
    }

    suspend fun flushPendingMessages(window: MessageFlushWindow): Result<Int> {
        if (_uiState.value.isFlushingMessages) {
            return Result.failure(IllegalStateException("Flush already in progress."))
        }
        haptics?.play(if (window.isDestructive) HapticCue.WARNING else HapticCue.TAP)
        _uiState.update {
            it.copy(
                showFlushSheet = false,
                isFlushingMessages = true,
            )
        }

        return try {
            val result = onManualFlush?.invoke(window)
                ?: messageRepository.flushUndownloadedMessages(manual = true)
            result.fold(
                onSuccess = { deletedCount ->
                    haptics?.confirm(true)
                    val message = formatFlushSummary(deletedCount, window)
                    _uiState.update {
                        it.copy(
                            isFlushingMessages = false,
                            toastMessage = message,
                        )
                    }
                    Result.success(deletedCount)
                },
                onFailure = { error ->
                    haptics?.play(HapticCue.ERROR)
                    _uiState.update {
                        it.copy(
                            isFlushingMessages = false,
                            alertTitle = "Flush Failed",
                            alertMessage = error.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: "Couldn’t flush pending cloud messages.",
                        )
                    }
                    Result.failure(error)
                },
            )
        } catch (e: CancellationException) {
            _uiState.update { it.copy(isFlushingMessages = false) }
            throw e
        } catch (t: Throwable) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update {
                it.copy(
                    isFlushingMessages = false,
                    alertTitle = "Flush Failed",
                    alertMessage = t.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Couldn’t flush pending cloud messages.",
                )
            }
            Result.failure(t)
        }
    }

    private val autoFlushMutex = Mutex()
    private val autoFlushJobLock = Any()
    private var activeAutoFlushSelectionJob: Job? = null
    private val autoFlushSelectionSeq = AtomicLong(0L)

    fun openAutoFlushSheet() {
        if (_uiState.value.isUpdatingAutoFlushPolicy) return
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(showAutoFlushSheet = true) }
    }

    fun dismissAutoFlushSheet() {
        haptics?.play(HapticCue.CANCEL)
        _uiState.update { it.copy(showAutoFlushSheet = false) }
    }

    suspend fun selectAutoFlushPolicy(policy: AutoFlushPolicy) {
        val token = autoFlushSelectionSeq.incrementAndGet()
        val currentJob = currentCoroutineContext()[Job]
        synchronized(autoFlushJobLock) {
            activeAutoFlushSelectionJob?.takeIf { it !== currentJob }?.cancel()
            activeAutoFlushSelectionJob = currentJob
        }
        try {
            autoFlushMutex.withLock {
                if (autoFlushSelectionSeq.get() != token) return@withLock
                haptics?.play(HapticCue.SELECTION)
                val previousPolicy = autoFlushPolicyFlow?.value ?: _uiState.value.autoFlushPolicy
                _uiState.update {
                    it.copy(
                        autoFlushPolicy = policy,
                        showAutoFlushSheet = false,
                        isUpdatingAutoFlushPolicy = true,
                    )
                }
                // The automatic flush reads the persisted policy, so it must not run until the new
                // policy is stored; otherwise it would delete with the window the user just replaced.
                try {
                    onAutoFlushPolicyChanged?.invoke(policy)
                } catch (cancelled: CancellationException) {
                    if (autoFlushSelectionSeq.get() == token) {
                        _uiState.update {
                            it.copy(
                                autoFlushPolicy = autoFlushPolicyFlow?.value ?: previousPolicy,
                                isUpdatingAutoFlushPolicy = false,
                            )
                        }
                    }
                    throw cancelled
                } catch (error: Throwable) {
                    haptics?.play(HapticCue.ERROR)
                    if (autoFlushSelectionSeq.get() == token) {
                        _uiState.update {
                            it.copy(
                                autoFlushPolicy = autoFlushPolicyFlow?.value ?: previousPolicy,
                                isUpdatingAutoFlushPolicy = false,
                                alertTitle = "Auto-Flush Not Saved",
                                alertMessage = error.localizedMessage ?: "Couldn't save the auto-flush setting.",
                            )
                        }
                    }
                    return@withLock
                }
                if (policy != AutoFlushPolicy.OFF && autoFlushSelectionSeq.get() == token) {
                    try {
                        messageRepository.flushUndownloadedMessages(manual = false)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        // Best-effort post-policy auto-flush; the persisted policy stands.
                    }
                }
            }
        } finally {
            synchronized(autoFlushJobLock) {
                if (activeAutoFlushSelectionJob === currentJob) {
                    activeAutoFlushSelectionJob = null
                }
            }
            if (autoFlushSelectionSeq.get() == token) {
                _uiState.update { it.copy(isUpdatingAutoFlushPolicy = false) }
            }
        }
    }

    fun requestSignOut() {
        if (_uiState.value.isSigningOut || _uiState.value.isDeletingAccount) return
        haptics?.play(HapticCue.WARNING)
        _uiState.update { it.copy(showSignOutConfirm = true) }
    }

    fun dismissSignOut() {
        if (_uiState.value.isSigningOut) return
        haptics?.play(HapticCue.CANCEL)
        _uiState.update { it.copy(showSignOutConfirm = false) }
    }

    suspend fun confirmSignOut() {
        if (_uiState.value.isSigningOut || _uiState.value.isDeletingAccount) return
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(showSignOutConfirm = false, isSigningOut = true) }
        try {
            withContext(NonCancellable) {
                authRepository.signOut()
            }
        } finally {
            _uiState.update { it.copy(isSigningOut = authRepository.isSigningOut.value) }
        }
    }

    fun requestDeleteAccount() {
        if (_uiState.value.isDeletingAccount || _uiState.value.isSigningOut) return
        haptics?.play(HapticCue.WARNING)
        _uiState.update {
            it.copy(
                showDeleteAccountConfirm = true,
                deleteAccountInput = "",
                deleteAccountError = null,
            )
        }
    }

    fun dismissDeleteAccount() {
        if (_uiState.value.isDeletingAccount) return
        haptics?.play(HapticCue.CANCEL)
        _uiState.update {
            it.copy(
                showDeleteAccountConfirm = false,
                deleteAccountInput = "",
                deleteAccountError = null,
            )
        }
    }

    fun updateDeleteAccountInput(input: String) {
        _uiState.update {
            it.copy(
                deleteAccountInput = input,
                deleteAccountError = null,
            )
        }
    }

    /**
     * When [externalDeletingAccountFlow] is supplied, the application container owns the
     * single-flight deletion coroutine across recompositions, dismissals, and configuration changes.
     * Otherwise (e.g., standalone tests), the confirmed deletion runs detached from the caller
     * (#95, C0314) while keeping the caller's wait cancellable (#107, C0570).
     */
    private var deleteAccountOperation: Deferred<Result<Unit>>? = null

    suspend fun confirmDeleteAccount(): Result<Unit> {
        val snapshot = _uiState.value
        if (snapshot.isDeletingAccount || snapshot.isSigningOut) {
            return Result.failure(IllegalStateException("Account deletion is already in progress."))
        }
        if (!DeleteAccountValidator.isConfirmed(snapshot.deleteAccountInput)) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update { it.copy(deleteAccountError = "Type DELETE to confirm.") }
            return Result.failure(IllegalArgumentException("Confirmation keyword mismatch."))
        }

        haptics?.play(HapticCue.WARNING)
        _uiState.update { it.copy(isDeletingAccount = true, deleteAccountError = null) }

        return try {
            val result = if (externalDeletingAccountFlow != null && onDeleteAccount != null) {
                onDeleteAccount.invoke()
            } else {
                val operation = deleteAccountOperation?.takeIf { it.isActive }
                    ?: CoroutineScope(currentCoroutineContext() + NonCancellable).async {
                        (onDeleteAccount ?: authRepository::deleteAccount).invoke()
                    }.also { deleteAccountOperation = it }
                operation.await()
            }
            result.fold(
                onSuccess = {
                    haptics?.confirm(true)
                    _uiState.update {
                        it.copy(
                            isDeletingAccount = externalDeletingAccountFlow?.value ?: false,
                            showDeleteAccountConfirm = false,
                            deleteAccountInput = "",
                            deleteAccountError = null,
                        )
                    }
                    Result.success(Unit)
                },
                onFailure = { error ->
                    haptics?.play(HapticCue.ERROR)
                    _uiState.update {
                        it.copy(
                            isDeletingAccount = externalDeletingAccountFlow?.value ?: false,
                            deleteAccountError = error.message?.takeIf { msg -> msg.isNotBlank() }
                                ?: "Couldn’t delete your account right now. Please try again.",
                        )
                    }
                    Result.failure(error)
                },
            )
        } catch (e: CancellationException) {
            _uiState.update { it.copy(isDeletingAccount = externalDeletingAccountFlow?.value ?: false) }
            throw e
        } catch (t: Throwable) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update {
                it.copy(
                    isDeletingAccount = externalDeletingAccountFlow?.value ?: false,
                    deleteAccountError = t.message?.takeIf { msg -> msg.isNotBlank() }
                        ?: "Couldn’t delete your account right now. Please try again.",
                )
            }
            Result.failure(t)
        }
    }

    fun dismissAlert() {
        haptics?.play(HapticCue.TAP)
        _uiState.update { it.copy(alertTitle = null, alertMessage = null) }
    }

    fun consumeToast() {
        _uiState.update { it.copy(toastMessage = null) }
    }

    private suspend fun prepareAndShareGroupInvite(
        group: FlashGroup,
        onShareText: (String) -> Unit,
    ) {
        try {
            val url = createInviteLink(group)
            onShareText(GroupInvitationFormatter.formatGroupInvite(GroupInvitationFormatter.displayName(group), url))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            haptics?.play(HapticCue.ERROR)
            _uiState.update {
                it.copy(
                    alertTitle = "Couldn’t create invite",
                    alertMessage = "Check your connection and try again.",
                )
            }
        } finally {
            _uiState.update { it.copy(isPreparingInvite = false) }
        }
    }

    private fun resolveInitialMusicProvider(): MusicProviderType =
        resolvedMusicProviderFlow?.value ?: defaultResolvedFor(appPreferences.musicProvider.value)

    private fun defaultResolvedFor(pref: MusicProviderType): MusicProviderType = when (pref) {
        MusicProviderType.SPOTIFY -> MusicProviderType.SPOTIFY
        MusicProviderType.YOUTUBE_MUSIC,
        MusicProviderType.AUTOMATIC,
        -> MusicProviderType.YOUTUBE_MUSIC
    }

    companion object {
        fun formatFlushSummary(deletedCount: Int, window: MessageFlushWindow): String = when {
            deletedCount <= 0 ->
                "No pending cloud messages ${window.shortDescription} were found."
            deletedCount == 1 ->
                "Deleted 1 ${window.shortDescription} message from cloud storage."
            else ->
                "Deleted $deletedCount ${window.shortDescription} messages from cloud storage."
        }
    }
}

/**
 * Stateful Main Menu screen wired to [MenuController] with Android Share Sheet and
 * `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` defaults.
 */
@Composable
fun MenuScreen(
    controller: MenuController,
    onClose: () -> Unit,
    onEditProfile: () -> Unit,
    onNavigateMyGroups: () -> Unit,
    onNavigateSavedTaps: () -> Unit,
    onNavigateTapToPair: () -> Unit,
    onNavigateSearchContacts: () -> Unit,
    onNavigateSensors: () -> Unit,
    onNavigateMusic: () -> Unit,
    onNavigateWeatherDataSources: () -> Unit,
    onNavigateResetKeys: () -> Unit,
    onSignedOut: () -> Unit = {},
    onPickAvatar: (() -> Unit)? = null,
    onShareInviteText: ((String) -> Unit)? = null,
    onOpenAppSettings: (() -> Unit)? = null,
    haptics: HapticsEngine? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by controller.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(controller) {
        controller.refreshDynamicState()
    }

    val dispatchShare: (String) -> Unit = { text ->
        if (onShareInviteText != null) {
            onShareInviteText(text)
        } else {
            sharePlainText(context, text)
        }
    }

    MenuScreen(
        uiState = uiState,
        onClose = {
            controller.onClose()
            onClose()
        },
        onInviteClick = {
            scope.launch {
                controller.requestInvite(dispatchShare)
            }
        },
        onSelectInviteGroup = { group ->
            scope.launch {
                controller.selectInviteGroup(group, dispatchShare)
            }
        },
        onDismissInviteGroupPicker = controller::dismissInviteGroupPicker,
        onEditProfile = {
            haptics?.play(HapticCue.TAP)
            onEditProfile()
        },
        onPickAvatar = {
            haptics?.play(HapticCue.TAP)
            if (onPickAvatar != null) {
                onPickAvatar()
            } else {
                onEditProfile()
            }
        },
        onNavigateSavedTaps = {
            haptics?.play(HapticCue.TAP)
            onNavigateSavedTaps()
        },
        onNavigateMyGroups = {
            haptics?.play(HapticCue.TAP)
            onNavigateMyGroups()
        },
        onNavigateTapToPair = {
            haptics?.play(HapticCue.TAP)
            onNavigateTapToPair()
        },
        onNavigateSearchContacts = {
            haptics?.play(HapticCue.TAP)
            onNavigateSearchContacts()
        },
        onToggleAutoSave = { enabled ->
            scope.launch {
                controller.setAutoSave(enabled)
            }
        },
        onToggleVisualizer = { enabled ->
            scope.launch {
                controller.setVisualizerEnabled(enabled)
            }
        },
        onNavigateMusic = {
            haptics?.play(HapticCue.SELECTION)
            onNavigateMusic()
        },
        onNavigateSensors = {
            haptics?.play(HapticCue.SELECTION)
            onNavigateSensors()
        },
        onOpenAppSettings = {
            haptics?.play(HapticCue.TAP)
            if (onOpenAppSettings != null) {
                onOpenAppSettings()
            } else {
                openAndroidAppSettings(context)
            }
        },
        onNavigateWeatherDataSources = {
            haptics?.play(HapticCue.TAP)
            onNavigateWeatherDataSources()
        },
        onOpenFlushSheet = controller::openFlushSheet,
        onDismissFlushSheet = controller::dismissFlushSheet,
        onSelectFlushWindow = { window ->
            scope.launch {
                controller.flushPendingMessages(window)
            }
        },
        onOpenAutoFlushSheet = controller::openAutoFlushSheet,
        onDismissAutoFlushSheet = controller::dismissAutoFlushSheet,
        onSelectAutoFlushPolicy = { policy ->
            scope.launch {
                controller.selectAutoFlushPolicy(policy)
            }
        },
        onNavigateResetKeys = {
            haptics?.play(HapticCue.TAP)
            onNavigateResetKeys()
        },
        onRequestSignOut = controller::requestSignOut,
        onDismissSignOut = controller::dismissSignOut,
        onConfirmSignOut = {
            scope.launch {
                controller.confirmSignOut()
                onSignedOut()
            }
        },
        onRequestDeleteAccount = controller::requestDeleteAccount,
        onDismissDeleteAccount = controller::dismissDeleteAccount,
        onUpdateDeleteAccountInput = controller::updateDeleteAccountInput,
        onConfirmDeleteAccount = {
            scope.launch {
                if (controller.confirmDeleteAccount().isSuccess) {
                    onSignedOut()
                }
            }
        },
        onDismissAlert = controller::dismissAlert,
        onConsumeToast = controller::consumeToast,
        modifier = modifier,
    )
}

/**
 * Stateless Main Menu screen matching `MenuViewController.swift`'s 6-section inset-grouped layout
 * and all Flashpaper Android settings & actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MenuScreen(
    uiState: MenuUiState,
    onClose: () -> Unit,
    onInviteClick: () -> Unit,
    onSelectInviteGroup: (FlashGroup) -> Unit,
    onDismissInviteGroupPicker: () -> Unit,
    onEditProfile: () -> Unit,
    onPickAvatar: () -> Unit,
    onNavigateSavedTaps: () -> Unit,
    onNavigateMyGroups: () -> Unit,
    onNavigateTapToPair: () -> Unit,
    onNavigateSearchContacts: () -> Unit,
    onToggleAutoSave: (Boolean) -> Unit,
    onToggleVisualizer: (Boolean) -> Unit,
    onNavigateMusic: () -> Unit,
    onNavigateSensors: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onNavigateWeatherDataSources: () -> Unit,
    onOpenFlushSheet: () -> Unit,
    onDismissFlushSheet: () -> Unit,
    onSelectFlushWindow: (MessageFlushWindow) -> Unit,
    onOpenAutoFlushSheet: () -> Unit,
    onDismissAutoFlushSheet: () -> Unit,
    onSelectAutoFlushPolicy: (AutoFlushPolicy) -> Unit,
    onNavigateResetKeys: () -> Unit,
    onRequestSignOut: () -> Unit,
    onDismissSignOut: () -> Unit,
    onConfirmSignOut: () -> Unit,
    onRequestDeleteAccount: () -> Unit = {},
    onDismissDeleteAccount: () -> Unit = {},
    onUpdateDeleteAccountInput: (String) -> Unit = {},
    onConfirmDeleteAccount: () -> Unit = {},
    onDismissAlert: () -> Unit,
    onConsumeToast: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val sheetScope = rememberCoroutineScope()
    val context = LocalContext.current

    fun openPolicy(path: String) {
        val url = "https://flashpaper.joeblau.com/$path"
        if (!openExternalUrl(context, url)) {
            sheetScope.launch { snackbarHostState.showSnackbar("Open $url in a browser.") }
        }
    }

    LaunchedEffect(uiState.toastMessage) {
        val message = uiState.toastMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        onConsumeToast()
    }

    val isAccountActionLocked = uiState.isSigningOut || uiState.isDeletingAccount
    BackHandler(enabled = isAccountActionLocked) {}

    Scaffold(
        modifier = modifier,
        containerColor = FlashpaperColors.BackgroundDark,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Menu", fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(
                        onClick = onClose,
                        enabled = !isAccountActionLocked,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                        )
                    }
                },
                actions = {
                    TextButton(
                        onClick = onInviteClick,
                        enabled = !uiState.isPreparingInvite && !isAccountActionLocked,
                    ) {
                        Text(
                            text = if (uiState.isPreparingInvite) "Preparing…" else "Invite",
                            color = if (uiState.isPreparingInvite) {
                                FlashpaperColors.SelectionBlue.copy(alpha = 0.55f)
                            } else {
                                FlashpaperColors.SelectionBlue
                            },
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = FlashpaperColors.BackgroundDark,
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                ),
            )
        },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            // Section 0: Profile + Saved Taps
            MenuSectionGroup(header = "Profile") {
                ProfileHeaderRow(
                    user = uiState.user,
                    displayName = uiState.displayName,
                    onRowClick = onEditProfile,
                    onAvatarClick = onPickAvatar,
                )
                MenuDivider(startPadding = 92.dp)
                MenuActionRow(
                    title = "Saved Taps",
                    subtitle = "On this device",
                    icon = Icons.Rounded.Favorite,
                    iconTint = FlashpaperColors.SavedHeartPink,
                    showDisclosure = true,
                    onClick = onNavigateSavedTaps,
                )
            }

            // Section 1: Groups, Tap to Pair & Search Contacts
            MenuSectionGroup {
                MenuActionRow(
                    title = "My Groups",
                    icon = Icons.Rounded.Group,
                    showDisclosure = true,
                    onClick = onNavigateMyGroups,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Tap to Pair",
                    subtitle = "Touch two phones together to share or join a group",
                    icon = Icons.Rounded.Nfc,
                    showDisclosure = true,
                    onClick = onNavigateTapToPair,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Search Contacts",
                    subtitle = "Find friends on Flashpaper",
                    icon = Icons.Rounded.PersonSearch,
                    showDisclosure = true,
                    onClick = onNavigateSearchContacts,
                )
            }

            // Section 2: Preferences (Auto-Save, Visualizer, Music, Sensors)
            MenuSectionGroup {
                MenuToggleRow(
                    title = "Auto-Save",
                    subtitle = "Automatically save sent taps",
                    icon = Icons.Rounded.Download,
                    checked = uiState.autoSaveEnabled,
                    onCheckedChange = onToggleAutoSave,
                )
                MenuDivider()
                MenuToggleRow(
                    title = "Visualizer",
                    subtitle = "Visualize touches on screen",
                    icon = Icons.Rounded.TouchApp,
                    checked = uiState.visualizerEnabled,
                    onCheckedChange = onToggleVisualizer,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Music",
                    subtitle = uiState.musicSubtitle,
                    leadingContent = {
                        ProviderBadgeIcon(
                            provider = uiState.resolvedMusicProvider,
                            size = 30.dp,
                            cornerRadius = 7.dp,
                        )
                    },
                    showDisclosure = true,
                    onClick = onNavigateMusic,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Sensors",
                    subtitle = "Location, motion and weather",
                    icon = Icons.Rounded.Tune,
                    showDisclosure = true,
                    onClick = onNavigateSensors,
                )
            }

            // Section 3: Android App Settings & Google Weather Attribution
            MenuSectionGroup {
                MenuActionRow(
                    title = "Android App Settings",
                    subtitle = "Permissions, notifications, and system settings",
                    icon = Icons.Rounded.Settings,
                    showDisclosure = true,
                    onClick = onOpenAppSettings,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Google Weather",
                    subtitle = "Data Sources",
                    icon = Icons.Rounded.WbSunny,
                    iconTint = FlashpaperColors.SensorWeatherGreen,
                    showDisclosure = true,
                    accessibilityLabel = "Google Weather data sources",
                    onClick = onNavigateWeatherDataSources,
                )
            }

            // Section 4: Cloud Storage (Flush & Auto-Flush)
            MenuSectionGroup(header = "Cloud Storage") {
                MenuActionRow(
                    title = "Flush Pending Cloud Messages",
                    subtitle = "Delete unopened messages from cloud storage",
                    icon = Icons.Rounded.CloudOff,
                    isLoading = uiState.isFlushingMessages,
                    onClick = onOpenFlushSheet,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Auto-Flush Server Messages",
                    subtitle = uiState.autoFlushPolicy.subtitle,
                    icon = Icons.Rounded.History,
                    isLoading = uiState.isUpdatingAutoFlushPolicy,
                    showDisclosure = !uiState.isUpdatingAutoFlushPolicy,
                    onClick = onOpenAutoFlushSheet,
                )
            }

            MenuSectionGroup(header = "Privacy and Terms") {
                MenuActionRow(
                    title = "Privacy Policy",
                    icon = Icons.Rounded.PrivacyTip,
                    showDisclosure = true,
                    onClick = { openPolicy("privacy") },
                )
                MenuDivider()
                MenuActionRow(
                    title = "Terms and Conditions",
                    icon = Icons.Rounded.Description,
                    showDisclosure = true,
                    onClick = { openPolicy("terms") },
                )
                MenuDivider()
                MenuActionRow(
                    title = "Delete Account",
                    subtitle = "Permanently delete your Flashpaper account and data",
                    icon = Icons.Rounded.PersonRemove,
                    iconTint = FlashpaperColors.RecordCrimson,
                    titleColor = FlashpaperColors.RecordCrimson,
                    isLoading = uiState.isDeletingAccount,
                    onClick = onRequestDeleteAccount,
                )
            }

            MenuSectionGroup(header = "Security") {
                MenuActionRow(
                    title = "Reset Keys",
                    subtitle = ResetKeysValidator.SUBTITLE,
                    icon = Icons.Rounded.Security,
                    showDisclosure = true,
                    onClick = onNavigateResetKeys,
                )
                MenuDivider()
                MenuActionRow(
                    title = "Sign Out",
                    subtitle = if (uiState.isSigningOut) "Signing out…" else (uiState.user?.email ?: "Sign out of this device"),
                    icon = Icons.AutoMirrored.Rounded.Logout,
                    iconTint = FlashpaperColors.RecordCrimson,
                    titleColor = FlashpaperColors.RecordCrimson,
                    isLoading = uiState.isSigningOut,
                    onClick = {
                        if (!isAccountActionLocked) onRequestSignOut()
                    },
                )
            }

            Spacer(Modifier.height(16.dp))
        }
    }

    // Group Invite Picker Sheet (when user owns > 1 group)
    if (uiState.showInviteGroupPicker) {
        MenuActionBottomSheet(
            title = "Invite to a group",
            subtitle = "Each link works once on iPhone or Android.",
            subtitleSpacing = 4.dp,
            onDismiss = onDismissInviteGroupPicker,
        ) { isLocked, commitRow ->
            uiState.ownedGroups.forEach { group ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isLocked) {
                            commitRow { onSelectInviteGroup(group) }
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = GroupInvitationFormatter.displayName(group),
                        color = FlashpaperColors.SelectionBlue,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 20.dp),
                    color = Color.White.copy(alpha = 0.06f),
                )
            }
        }
    }

    // Flush Pending Cloud Messages Sheet
    if (uiState.showFlushSheet) {
        MenuActionBottomSheet(
            title = "Flush Pending Cloud Messages",
            subtitle = "Clear unopened photos and older messages from cloud storage. New videos stay available until everyone downloads them. Local copies are safe.",
            onDismiss = onDismissFlushSheet,
        ) { isLocked, commitRow ->
            MessageFlushWindow.entries.forEach { window ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isLocked) {
                            commitRow { onSelectFlushWindow(window) }
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = window.title,
                        color = if (window.isDestructive) {
                            FlashpaperColors.RecordCrimson
                        } else {
                            FlashpaperColors.SelectionBlue
                        },
                        fontSize = 16.sp,
                        fontWeight = if (window.isDestructive) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 20.dp),
                    color = Color.White.copy(alpha = 0.06f),
                )
            }
        }
    }

    // Auto-Flush Policy Sheet
    if (uiState.showAutoFlushSheet) {
        MenuActionBottomSheet(
            title = "Auto-Flush Server Messages",
            subtitle = "Automatically clear unopened photos and older messages from cloud storage. New videos stay available until everyone downloads them.",
            onDismiss = onDismissAutoFlushSheet,
        ) { isLocked, commitRow ->
            AutoFlushPolicy.entries.forEach { policy ->
                val isSelected = policy == uiState.autoFlushPolicy
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isLocked) {
                            commitRow { onSelectAutoFlushPolicy(policy) }
                        }
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = policy.title,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.weight(1f),
                    )
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "Selected",
                            tint = FlashpaperColors.SelectionBlue,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 20.dp),
                    color = Color.White.copy(alpha = 0.06f),
                )
            }
        }
    }

    // Sign Out Confirmation Dialog
    if (uiState.showSignOutConfirm) {
        AlertDialog(
            onDismissRequest = onDismissSignOut,
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Sign Out", fontWeight = FontWeight.SemiBold) },
            text = {
                Text("Sign out of Flashpaper on this device? You can sign back in anytime.")
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissSignOut,
                    enabled = !uiState.isSigningOut,
                ) {
                    Text("Cancel", color = Color.White)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmSignOut,
                    enabled = !uiState.isSigningOut,
                ) {
                    Text(
                        text = if (uiState.isSigningOut) "Signing Out…" else "Sign Out",
                        color = FlashpaperColors.RecordCrimson,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )
    }

    // Delete Account Confirmation Dialog
    if (uiState.showDeleteAccountConfirm) {
        AlertDialog(
            onDismissRequest = onDismissDeleteAccount,
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text("Delete Account", fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "This permanently deletes your Flashpaper profile, encryption keys, device registrations, groups you own, memberships, and local taps on this phone. Your Google Account stays intact.",
                    )
                    OutlinedTextField(
                        value = uiState.deleteAccountInput,
                        onValueChange = onUpdateDeleteAccountInput,
                        enabled = !uiState.isDeletingAccount,
                        singleLine = true,
                        label = { Text("Type DELETE to confirm") },
                        isError = uiState.deleteAccountError != null,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (uiState.canConfirmDeleteAccount) {
                                    onConfirmDeleteAccount()
                                }
                            },
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = FlashpaperColors.RecordCrimson,
                            unfocusedBorderColor = Color.White.copy(alpha = 0.25f),
                            focusedLabelColor = FlashpaperColors.RecordCrimson,
                            unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            cursorColor = FlashpaperColors.RecordCrimson,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    uiState.deleteAccountError?.let { errorText ->
                        Text(
                            text = errorText,
                            color = FlashpaperColors.RecordCrimson,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(
                        onClick = { openPolicy("privacy#delete-account") },
                        enabled = !uiState.isDeletingAccount,
                    ) {
                        Text(
                            text = "View web deletion instructions",
                            color = FlashpaperColors.SelectionBlue,
                            fontSize = 13.sp,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissDeleteAccount,
                    enabled = !uiState.isDeletingAccount,
                ) {
                    Text("Cancel", color = Color.White)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDeleteAccount,
                    enabled = uiState.canConfirmDeleteAccount,
                ) {
                    if (uiState.isDeletingAccount) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = FlashpaperColors.RecordCrimson,
                        )
                    } else {
                        Text(
                            text = "Delete Account",
                            color = if (uiState.canConfirmDeleteAccount) {
                                FlashpaperColors.RecordCrimson
                            } else {
                                FlashpaperColors.RecordCrimson.copy(alpha = 0.4f)
                            },
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            },
        )
    }

    // Error / Status Alert Dialog
    if (uiState.alertTitle != null && uiState.alertMessage != null) {
        AlertDialog(
            onDismissRequest = onDismissAlert,
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = { Text(uiState.alertTitle, fontWeight = FontWeight.SemiBold) },
            text = { Text(uiState.alertMessage) },
            confirmButton = {
                TextButton(onClick = onDismissAlert) {
                    Text("Done", color = FlashpaperColors.SelectionBlue, fontWeight = FontWeight.SemiBold)
                }
            },
        )
    }
}

/**
 * Exact 1:1 mirror of `AvatarNameTableViewCell.swift`:
 * - Min height 80dp, left 64dp circular avatar button wired directly to photo picker (`onAvatarClick`),
 *   right vertical stack with user display name + `"Edit profile or use your contact card"`.
 */
@Composable
internal fun ProfileHeaderRow(
    user: FlashUser?,
    displayName: String,
    onRowClick: () -> Unit,
    onAvatarClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 80.dp)
            .clickable(role = Role.Button, onClick = onRowClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val context = LocalContext.current
        val sanitizedRemoteAvatar = AvatarUrlSecurity.sanitizeRemoteAvatarUrl(user?.avatarUrl)
        val avatarModel: Any? by produceState<Any?>(
            initialValue = sanitizedRemoteAvatar,
            user?.localAvatarPath,
            sanitizedRemoteAvatar,
            user?.updatedAtEpochMs,
        ) {
            value = withContext(Dispatchers.IO) {
                val localFile = user?.localAvatarPath?.takeIf { it.isNotBlank() }?.let(::File)
                when {
                    localFile != null && localFile.exists() -> localFile
                    sanitizedRemoteAvatar != null -> sanitizedRemoteAvatar
                    else -> null
                }
            }
        }

        val avatarCacheKey = user?.let(::profileAvatarCacheKey)
        val avatarRequest = remember(context, avatarModel, avatarCacheKey) {
            avatarModel?.let { model ->
                ImageRequest.Builder(context)
                    .data(model)
                    .memoryCacheKey(avatarCacheKey)
                    .diskCacheKey(avatarCacheKey)
                    .build()
            }
        }

        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(FlashpaperColors.SurfaceElevatedDark)
                .clickable(role = Role.Button, onClick = onAvatarClick)
                .semantics { contentDescription = "Change profile photo" },
            contentAlignment = Alignment.Center,
        ) {
            if (avatarRequest != null) {
                AsyncImage(
                    model = avatarRequest,
                    contentDescription = "Profile avatar",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(48.dp),
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = displayName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "Edit profile or use your contact card",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.width(8.dp))

        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * Typed single-commit state machine for modal action sheets in [MenuScreen] (F067).
 * Ensures at most one row or Cancel action commits per presentation and invokes its callback
 * only when `hide()` completes without cancellation while the sheet is hidden.
 */
internal class SingleCommitSheetController {
    enum class State { IDLE, HIDING, COMMITTED, DISMISSED }

    var state: State by mutableStateOf(State.IDLE)
        private set

    val isLocked: Boolean
        get() = state != State.IDLE

    private var activeHideJob: Job? = null

    fun commit(
        scope: CoroutineScope,
        hide: suspend () -> Unit,
        isHidden: () -> Boolean = { true },
        onCommitted: () -> Unit,
    ): Boolean {
        if (state != State.IDLE) return false
        state = State.HIDING
        val job = scope.launch {
            try {
                hide()
                if (state == State.HIDING && isHidden()) {
                    state = State.COMMITTED
                    onCommitted()
                } else if (state == State.HIDING) {
                    state = State.IDLE
                }
            } catch (cancelled: CancellationException) {
                if (state == State.HIDING) {
                    state = State.IDLE
                }
                throw cancelled
            }
        }
        activeHideJob = job
        return true
    }

    fun dismissFromOutside(onDismiss: () -> Unit) {
        if (state == State.COMMITTED || state == State.DISMISSED) return
        val pendingJob = activeHideJob
        activeHideJob = null
        state = State.DISMISSED
        pendingJob?.cancel()
        onDismiss()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MenuActionBottomSheet(
    title: String,
    subtitle: String,
    subtitleSpacing: androidx.compose.ui.unit.Dp = 6.dp,
    onDismiss: () -> Unit,
    rows: @Composable (isLocked: Boolean, commitRow: (onCommitted: () -> Unit) -> Unit) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val localSheetScope = rememberCoroutineScope()
    val controller = remember { SingleCommitSheetController() }
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    val commitAction: (() -> Unit) -> Unit = { action ->
        controller.commit(
            scope = localSheetScope,
            hide = { sheetState.hide() },
            isHidden = { !sheetState.isVisible },
            onCommitted = action,
        )
    }

    FlashpaperModalBottomSheet(
        onDismissRequest = { controller.dismissFromOutside(latestOnDismiss) },
        sheetState = sheetState,
        containerColor = FlashpaperColors.SurfaceDark,
        contentColor = Color.White,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(subtitleSpacing),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
            rows(controller.isLocked, commitAction)
            TextButton(
                enabled = !controller.isLocked,
                onClick = { commitAction(latestOnDismiss) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text("Cancel", color = Color.White, fontSize = 16.sp)
            }
        }
    }
}
