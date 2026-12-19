package com.joeblau.flashpaper.feature.groups

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import com.joeblau.flashpaper.core.design.FlashpaperColors
import com.joeblau.flashpaper.core.metadata.GroupMemberGridLayout
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.HapticCue
import com.joeblau.flashpaper.core.model.HapticsEngine
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight device address-book contact read from Android [ContactsContract] when granted.
 */
data class DeviceContact(
    val id: String,
    val displayName: String,
    val detail: String? = null,
    val photoUri: String? = null,
)

/**
 * Pure-JVM friend derivation and case-insensitive search filter mirroring Apple's
 * `SearchContactsViewController.applyFilter(query:)` and `CKContainer.fetchAllFriendsWithApp()`.
 */
object ContactSearchFilter {
    const val DEFAULT_MEMBER_NAME: String = "Flashpaper Member"

    /**
     * Derives the deduplicated, alphabetically sorted list of Flashpaper friends from
     * [repositoryFriends] plus all accepted members across [groups], excluding [currentUserUid].
     */
    fun deriveFriends(
        groups: List<FlashGroup>,
        repositoryFriends: List<FlashUser>,
        currentUserUid: String?,
    ): List<FlashUser> {
        val byUid = LinkedHashMap<String, FlashUser>()

        for (friend in repositoryFriends) {
            if (friend.uid.isBlank() || friend.uid == currentUserUid) continue
            byUid[friend.uid] = friend.copy(
                displayName = friend.displayName.trim().ifEmpty { DEFAULT_MEMBER_NAME },
            )
        }

        for (group in groups) {
            for (member in group.members) {
                if (member.uid.isBlank() || member.uid == currentUserUid) continue
                if (!member.isAccepted && !member.isOwner) continue
                val existing = byUid[member.uid]
                val resolvedName = member.displayName.trim().ifEmpty {
                    existing?.displayName?.ifEmpty { DEFAULT_MEMBER_NAME } ?: DEFAULT_MEMBER_NAME
                }
                val resolvedAvatar = existing?.avatarUrl?.takeIf { it.isNotBlank() } ?: member.avatarUrl
                byUid[member.uid] = existing?.copy(
                    displayName = if (existing.displayName == DEFAULT_MEMBER_NAME) resolvedName else existing.displayName,
                    avatarUrl = resolvedAvatar,
                ) ?: FlashUser(
                    uid = member.uid,
                    displayName = resolvedName,
                    avatarUrl = resolvedAvatar,
                )
            }
        }

        return byUid.values.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
    }

    fun filterFriends(friends: List<FlashUser>, query: String): List<FlashUser> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return friends
        return friends.filter { it.displayName.contains(trimmed, ignoreCase = true) }
    }

    fun filterDeviceContacts(contacts: List<DeviceContact>, query: String): List<DeviceContact> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return contacts
        return contacts.filter { contact ->
            contact.displayName.contains(trimmed, ignoreCase = true) ||
                contact.detail?.contains(trimmed, ignoreCase = true) == true
        }
    }
}

data class ContactSearchUiState(
    val query: String = "",
    val allFriends: List<FlashUser> = emptyList(),
    val filteredFriends: List<FlashUser> = emptyList(),
    val allDeviceContacts: List<DeviceContact> = emptyList(),
    val filteredDeviceContacts: List<DeviceContact> = emptyList(),
    val availableGroups: List<FlashGroup> = emptyList(),
    val hasContactsPermission: Boolean = false,
    val isPreparingInvite: Boolean = false,
    val errorMessage: String? = null,
) {
    val isEmptyVisible: Boolean
        get() = filteredFriends.isEmpty() && filteredDeviceContacts.isEmpty()
}

class ContactSearchViewModel(
    private val createInviteLink: suspend (FlashGroup) -> String,
    private val userRepository: UserRepository,
    private val groupRepository: GroupRepository,
    private val haptics: HapticsEngine? = null,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ContactSearchUiState())
    val uiState: StateFlow<ContactSearchUiState> = _uiState.asStateFlow()
    private var filterJob: Job? = null

    init {
        viewModelScope.launch {
            combine(
                userRepository.friends,
                userRepository.currentUser,
                groupRepository.groups,
            ) { friends, currentUser, groups ->
                val derived = if (friends.size + groups.size > INLINE_FILTER_THRESHOLD) {
                    withContext(Dispatchers.Default) {
                        ContactSearchFilter.deriveFriends(
                            groups = groups,
                            repositoryFriends = friends,
                            currentUserUid = currentUser?.uid,
                        )
                    }
                } else {
                    ContactSearchFilter.deriveFriends(
                        groups = groups,
                        repositoryFriends = friends,
                        currentUserUid = currentUser?.uid,
                    )
                }
                derived to groups.filter { it.isOwned && it.ownerUid == currentUser?.uid }
            }.collect { (derivedFriends, groups) ->
                val query = _uiState.value.query
                val filtered = if (derivedFriends.size > INLINE_FILTER_THRESHOLD && query.isNotBlank()) {
                    withContext(Dispatchers.Default) {
                        ContactSearchFilter.filterFriends(derivedFriends, query)
                    }
                } else {
                    ContactSearchFilter.filterFriends(derivedFriends, query)
                }
                _uiState.update { state ->
                    val nextFiltered = if (state.query == query) {
                        filtered
                    } else {
                        ContactSearchFilter.filterFriends(derivedFriends, state.query)
                    }
                    state.copy(
                        allFriends = derivedFriends,
                        filteredFriends = nextFiltered,
                        availableGroups = groups,
                    )
                }
            }
        }

        viewModelScope.launch {
            runCatching { groupRepository.fetchAllGroups() }
            runCatching { userRepository.refreshFriends() }
        }
    }

    fun updateQuery(query: String) {
        filterJob?.cancel()
        val current = _uiState.value
        val totalSize = current.allFriends.size + current.allDeviceContacts.size
        if (totalSize <= INLINE_FILTER_THRESHOLD || query.isBlank()) {
            _uiState.update { state ->
                state.copy(
                    query = query,
                    filteredFriends = ContactSearchFilter.filterFriends(state.allFriends, query),
                    filteredDeviceContacts = ContactSearchFilter.filterDeviceContacts(state.allDeviceContacts, query),
                )
            }
            return
        }
        _uiState.update { it.copy(query = query) }
        val friendsSnapshot = current.allFriends
        val contactsSnapshot = current.allDeviceContacts
        filterJob = viewModelScope.launch {
            val (nextFriends, nextContacts) = withContext(Dispatchers.Default) {
                ContactSearchFilter.filterFriends(friendsSnapshot, query) to
                    ContactSearchFilter.filterDeviceContacts(contactsSnapshot, query)
            }
            _uiState.update { state ->
                if (state.query != query) {
                    state
                } else {
                    state.copy(
                        filteredFriends = nextFriends,
                        filteredDeviceContacts = nextContacts,
                    )
                }
            }
        }
    }

    fun updateDeviceContacts(contacts: List<DeviceContact>, hasPermission: Boolean) {
        val query = _uiState.value.query
        if (contacts.size <= INLINE_FILTER_THRESHOLD || query.isBlank()) {
            _uiState.update { state ->
                state.copy(
                    hasContactsPermission = hasPermission,
                    allDeviceContacts = contacts,
                    filteredDeviceContacts = ContactSearchFilter.filterDeviceContacts(contacts, state.query),
                )
            }
            return
        }
        _uiState.update { state ->
            state.copy(
                hasContactsPermission = hasPermission,
                allDeviceContacts = contacts,
            )
        }
        filterJob?.cancel()
        val friendsSnapshot = _uiState.value.allFriends
        filterJob = viewModelScope.launch {
            val (nextFriends, nextContacts) = withContext(Dispatchers.Default) {
                ContactSearchFilter.filterFriends(friendsSnapshot, query) to
                    ContactSearchFilter.filterDeviceContacts(contacts, query)
            }
            _uiState.update { state ->
                if (state.query != query) {
                    state
                } else {
                    state.copy(
                        filteredFriends = nextFriends,
                        filteredDeviceContacts = nextContacts,
                    )
                }
            }
        }
    }

    companion object {
        private const val INLINE_FILTER_THRESHOLD = 32
    }

    fun prepareGroupInvite(
        group: FlashGroup?,
        onInviteReady: (groupName: String, inviteUrl: String) -> Unit,
    ) {
        if (_uiState.value.isPreparingInvite) return
        haptics?.play(HapticCue.TAP)

        val owned = _uiState.value.availableGroups
        val targetGroup = if (group == null) owned.firstOrNull() else owned.firstOrNull { it.id == group.id }
        if (targetGroup == null) {
            _uiState.update { it.copy(errorMessage = "Create a group to invite contacts.") }
            return
        }

        _uiState.update { it.copy(isPreparingInvite = true, errorMessage = null) }
        viewModelScope.launch {
            try {
                val url = createInviteLink(targetGroup)
                onInviteReady(targetGroup.name.ifBlank { "Flashpaper Group" }, url)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                haptics?.play(HapticCue.ERROR)
                _uiState.update { it.copy(errorMessage = "Couldn’t create the link. Check your connection and try again.") }
            } finally {
                _uiState.update { it.copy(isPreparingInvite = false) }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    class Factory(
        private val createInviteLink: suspend (FlashGroup) -> String,
        private val userRepository: UserRepository,
        private val groupRepository: GroupRepository,
        private val haptics: HapticsEngine? = null,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ContactSearchViewModel(
                createInviteLink = createInviteLink,
                userRepository = userRepository,
                groupRepository = groupRepository,
                haptics = haptics,
            ) as T
    }
}

/**
 * Contact Search screen mirroring Apple's `SearchContactsViewController` and `EmptyDataView`:
 * - Live case-insensitive search bar filtering group-derived Flashpaper friends.
 * - Optional privacy-preserving Android `ContactsContract` integration (when `READ_CONTACTS` is granted)
 *   with one-tap group invitation sharing.
 * - Animated floating crying-emoji `EmptyDataView` (`"You have no friends."`, 1000ms vertical bob + shadow).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactSearchScreen(
    createInviteLink: suspend (FlashGroup) -> String,
    userRepository: UserRepository,
    groupRepository: GroupRepository,
    haptics: HapticsEngine? = null,
    onNavigateBack: (() -> Unit)? = null,
    onSelectFriend: ((FlashUser) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val viewModel: ContactSearchViewModel = viewModel(
        factory = remember(userRepository, groupRepository, haptics, createInviteLink) {
            ContactSearchViewModel.Factory(
                createInviteLink = createInviteLink,
                userRepository = userRepository,
                groupRepository = groupRepository,
                haptics = haptics,
            )
        },
    )
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val snackbarHostState = remember { SnackbarHostState() }

    var pendingInviteContact by remember { mutableStateOf<DeviceContact?>(null) }
    var permissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val contactsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionGranted = granted
        if (!granted) {
            viewModel.updateDeviceContacts(emptyList(), hasPermission = false)
        }
    }

    LaunchedEffect(permissionGranted) {
        if (permissionGranted) {
            val loaded = withContext(Dispatchers.IO) {
                loadAndroidContacts(context)
            }
            viewModel.updateDeviceContacts(loaded, hasPermission = true)
        } else {
            viewModel.updateDeviceContacts(emptyList(), hasPermission = false)
        }
    }

    LaunchedEffect(state.errorMessage) {
        val message = state.errorMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearError()
    }

    val launchShareIntent: (String, String) -> Unit = { groupName, inviteUrl ->
        runCatching {
            context.startActivity(
                GroupShareLinkFormatter.createShareChooserIntent(groupName, inviteUrl),
            )
        }.onFailure {
            haptics?.play(HapticCue.ERROR)
        }
    }

    val triggerContactInvite: (DeviceContact) -> Unit = { contact ->
        if (state.availableGroups.size > 1) {
            haptics?.play(HapticCue.TAP)
            pendingInviteContact = contact
        } else {
            viewModel.prepareGroupInvite(
                group = state.availableGroups.firstOrNull(),
                onInviteReady = launchShareIntent,
            )
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = FlashpaperColors.BackgroundDark,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = "Search",
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                },
                navigationIcon = {
                    if (onNavigateBack != null) {
                        IconButton(
                            onClick = {
                                keyboardController?.hide()
                                haptics?.play(HapticCue.CANCEL)
                                onNavigateBack()
                            },
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = Color.White,
                            )
                        }
                    }
                },
                actions = {
                    if (!state.hasContactsPermission) {
                        IconButton(
                            onClick = {
                                haptics?.play(HapticCue.TAP)
                                contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Contacts,
                                contentDescription = "Invite from Phone Contacts",
                                tint = FlashpaperColors.SelectionBlue,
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
                .padding(innerPadding),
        ) {
            // Live Search Bar (autocapitalization = None matching Apple's UISearchController)
            OutlinedTextField(
                value = state.query,
                onValueChange = { viewModel.updateQuery(it) },
                placeholder = {
                    Text(
                        text = "Search",
                        color = Color.White.copy(alpha = 0.45f),
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.55f),
                    )
                },
                trailingIcon = {
                    if (state.query.isNotEmpty()) {
                        IconButton(onClick = { viewModel.updateQuery("") }) {
                            Icon(
                                imageVector = Icons.Filled.Clear,
                                contentDescription = "Clear search",
                                tint = Color.White.copy(alpha = 0.55f),
                            )
                        }
                    }
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    imeAction = ImeAction.Search,
                ),
                keyboardActions = KeyboardActions(
                    onSearch = { keyboardController?.hide() },
                ),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = FlashpaperColors.SurfaceDark,
                    unfocusedContainerColor = FlashpaperColors.SurfaceDark,
                    focusedBorderColor = FlashpaperColors.SelectionBlue,
                    unfocusedBorderColor = Color.White.copy(alpha = 0.12f),
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    cursorColor = FlashpaperColors.SelectionBlue,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )

            Box(modifier = Modifier.fillMaxSize()) {
                if (!state.isEmptyVisible) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (state.filteredFriends.isNotEmpty()) {
                            item(key = "friends_header", contentType = "section_header") {
                                ContactSectionHeader("Flashpaper Friends")
                            }
                            val lastFriendUid = state.filteredFriends.lastOrNull()?.uid
                            items(
                                items = state.filteredFriends,
                                key = { user -> "friend_${user.uid}" },
                                contentType = { "friend_row" },
                            ) { friend ->
                                FriendContactRow(
                                    friend = friend,
                                    onClick = {
                                        keyboardController?.hide()
                                        haptics?.play(HapticCue.TAP)
                                        if (onSelectFriend != null) {
                                            onSelectFriend(friend)
                                        }
                                    },
                                )
                                if (friend.uid != lastFriendUid) {
                                    HorizontalDivider(
                                        color = Color.White.copy(alpha = 0.08f),
                                        modifier = Modifier.padding(start = 56.dp),
                                    )
                                }
                            }
                        }

                        if (state.filteredDeviceContacts.isNotEmpty()) {
                            item(key = "device_contacts_header", contentType = "section_header") {
                                Spacer(Modifier.height(if (state.filteredFriends.isNotEmpty()) 14.dp else 0.dp))
                                ContactSectionHeader("Invite from Contacts")
                            }
                            val lastContactId = state.filteredDeviceContacts.lastOrNull()?.id
                            items(
                                items = state.filteredDeviceContacts,
                                key = { contact -> "device_${contact.id}" },
                                contentType = { "device_contact_row" },
                            ) { contact ->
                                DeviceContactRow(
                                    contact = contact,
                                    enabled = !state.isPreparingInvite,
                                    onInviteClick = {
                                        keyboardController?.hide()
                                        triggerContactInvite(contact)
                                    },
                                )
                                if (contact.id != lastContactId) {
                                    HorizontalDivider(
                                        color = Color.White.copy(alpha = 0.08f),
                                        modifier = Modifier.padding(start = 56.dp),
                                    )
                                }
                            }
                        }

                        if (!state.hasContactsPermission) {
                            item(key = "contacts_permission_footer", contentType = "contacts_banner") {
                                Spacer(Modifier.height(16.dp))
                                ContactsInviteBanner(
                                    onGrantClick = {
                                        haptics?.play(HapticCue.TAP)
                                        contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                                    },
                                )
                            }
                        }

                        item(key = "search_bottom_spacer", contentType = "spacer") {
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }

                // Exact Apple EmptyDataView floating crying emoji (300ms alpha fade in/out)
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.isEmptyVisible,
                    enter = fadeIn(animationSpec = tween(300)),
                    exit = fadeOut(animationSpec = tween(300)),
                    modifier = Modifier.align(Alignment.Center),
                ) {
                    FloatingCryingEmptyView(
                        query = state.query,
                        showInviteContactsButton = !state.hasContactsPermission,
                        onInviteContactsClick = {
                            haptics?.play(HapticCue.TAP)
                            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
                        },
                    )
                }
            }
        }
    }

    // Group picker dialog when inviting a phone contact and user belongs to multiple groups
    pendingInviteContact?.let { contact ->
        AlertDialog(
            onDismissRequest = {
                haptics?.play(HapticCue.CANCEL)
                pendingInviteContact = null
            },
            containerColor = FlashpaperColors.SurfaceDark,
            titleContentColor = Color.White,
            title = {
                Text(
                    text = "Invite ${contact.displayName}",
                    fontWeight = FontWeight.SemiBold,
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Choose a group to share an invite link:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    state.availableGroups.forEach { group ->
                        Surface(
                            onClick = {
                                pendingInviteContact = null
                                viewModel.prepareGroupInvite(group, launchShareIntent)
                            },
                            shape = RoundedCornerShape(12.dp),
                            color = FlashpaperColors.SurfaceElevatedDark,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = group.name.ifBlank { "Group Name" },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = {
                        haptics?.play(HapticCue.CANCEL)
                        pendingInviteContact = null
                    },
                ) {
                    Text("Cancel", color = Color.White.copy(alpha = 0.8f))
                }
            },
        )
    }
}

@Composable
private fun ContactSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .semantics { heading() },
    )
}

@Composable
private fun FriendContactRow(
    friend: FlashUser,
    onClick: () -> Unit,
) {
    val initials = remember(friend.displayName) {
        GroupMemberGridLayout.initials(friend.displayName)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(Color(0xFF47546B)),
            contentAlignment = Alignment.Center,
        ) {
            if (initials.isNotEmpty()) {
                Text(
                    text = initials,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }
            if (!friend.avatarUrl.isNullOrBlank()) {
                AsyncImage(
                    model = friend.avatarUrl,
                    contentDescription = friend.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Text(
            text = friend.displayName,
            style = MaterialTheme.typography.bodyLarge,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DeviceContactRow(
    contact: DeviceContact,
    enabled: Boolean,
    onInviteClick: () -> Unit,
) {
    val initials = remember(contact.displayName) {
        GroupMemberGridLayout.initials(contact.displayName)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(FlashpaperColors.SurfaceElevatedDark),
            contentAlignment = Alignment.Center,
        ) {
            if (initials.isNotEmpty()) {
                Text(
                    text = initials,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Person,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.75f),
                    modifier = Modifier.size(20.dp),
                )
            }
            if (!contact.photoUri.isNullOrBlank()) {
                AsyncImage(
                    model = contact.photoUri,
                    contentDescription = contact.displayName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!contact.detail.isNullOrBlank()) {
                Text(
                    text = contact.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Spacer(Modifier.width(8.dp))

        OutlinedButton(
            onClick = onInviteClick,
            enabled = enabled,
            shape = CircleShape,
            border = BorderStroke(1.dp, FlashpaperColors.SelectionBlue.copy(alpha = 0.55f)),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = FlashpaperColors.SelectionBlue,
            ),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.PersonAdd,
                contentDescription = null,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = "Invite",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun ContactsInviteBanner(
    onGrantClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = FlashpaperColors.SurfaceDark,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Contacts,
                contentDescription = null,
                tint = FlashpaperColors.SelectionBlue,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Invite from Contacts",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                Text(
                    text = "Find people from your address book to share a group invite.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onGrantClick) {
                Text("Allow", color = FlashpaperColors.SelectionBlue, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

/**
 * Exact 1:1 Compose port of `apple/Flashpaper/Types/World/EmptyDataView.swift`:
 * - Centered `300dp x 300dp` stage.
 * - `"😢"` emoji (`60sp`) bobbing smoothly between `-50dp` and `-60dp` over `1000ms` autoreverse.
 * - Oval shadow beneath bobbing synchronously between `30dp x 12dp` and `26dp x 10dp`.
 * - `"You have no friends."` headline `+50dp` below center.
 */
@Composable
fun FloatingCryingEmptyView(
    query: String = "",
    showInviteContactsButton: Boolean = false,
    onInviteContactsClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val reduceMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f) == 0f
        }.getOrDefault(false)
    }

    val phaseState: State<Float> = if (reduceMotion) {
        remember { mutableFloatStateOf(0f) }
    } else {
        val transition = rememberInfiniteTransition(label = "emptyFriendsFloat")
        transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "cryingEmojiBob",
        )
    }

    Column(
        modifier = modifier.width(300.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.size(width = 300.dp, height = 220.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "\uD83D\uDE22",
                fontSize = 60.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.graphicsLayer {
                    translationY = (-50f - (10f * phaseState.value)).dp.toPx()
                },
            )

            Box(
                modifier = Modifier
                    .size(width = 30.dp, height = 12.dp)
                    .graphicsLayer {
                        val phase = phaseState.value
                        scaleX = (30f - (4f * phase)) / 30f
                        scaleY = (12f - (2f * phase)) / 12f
                    }
                    .clip(CircleShape)
                    .background(FlashpaperColors.SurfaceElevatedDark),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(y = 50.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "You have no friends.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                )
                val trimmed = query.trim()
                if (trimmed.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "No results for \"$trimmed\"",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        if (showInviteContactsButton && onInviteContactsClick != null) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onInviteContactsClick,
                shape = CircleShape,
                border = BorderStroke(1.dp, FlashpaperColors.SelectionBlue.copy(alpha = 0.55f)),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = FlashpaperColors.SelectionBlue),
            ) {
                Icon(
                    imageVector = Icons.Filled.Contacts,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text("Invite from Contacts", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

private fun loadAndroidContacts(context: Context, maxResults: Int = 500): List<DeviceContact> = runCatching {
    val result = LinkedHashMap<String, DeviceContact>()
    val projection = arrayOf(
        ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
        ContactsContract.CommonDataKinds.Phone.NUMBER,
        ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI,
    )
    context.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
        projection,
        null,
        null,
        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} ASC",
    )?.use { cursor ->
        val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
        val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY)
        val phoneIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
        val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_THUMBNAIL_URI)

        while (cursor.moveToNext() && result.size < maxResults) {
            val id = if (idIdx >= 0) cursor.getString(idIdx) else null
            val name = if (nameIdx >= 0) cursor.getString(nameIdx)?.trim() else null
            if (id.isNullOrBlank() || name.isNullOrBlank()) continue
            if (id in result) continue

            val number = if (phoneIdx >= 0) cursor.getString(phoneIdx)?.trim()?.ifEmpty { null } else null
            val photoUri = if (photoIdx >= 0) cursor.getString(photoIdx)?.trim()?.ifEmpty { null } else null
            result[id] = DeviceContact(
                id = id,
                displayName = name,
                detail = number,
                photoUri = photoUri,
            )
        }
    }
    result.values.toList()
}.getOrDefault(emptyList())
