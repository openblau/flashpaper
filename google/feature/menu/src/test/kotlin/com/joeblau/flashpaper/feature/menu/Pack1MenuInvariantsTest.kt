package com.joeblau.flashpaper.feature.menu

import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GlobalSensorPauses
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class Pack1MenuInvariantsTest {

    // F152: requestInvite surfaces an error alert when fetchAllGroups() fails instead of sharing a
    // generic app link, and reads live groupRepository.groups even without a scope collector.
    @Test
    fun f152_requestInviteReportsFetchFailureAndUsesFreshRepositoryGroups() = runTest {
        val groupsFlow = MutableStateFlow<List<FlashGroup>>(emptyList())
        var failFetch = true
        val groupsRepo = object : GroupRepository {
            override val groups: StateFlow<List<FlashGroup>> = groupsFlow
            override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
            override val orderedPages = flowOf(emptyList<List<FlashGroup>>())
            override suspend fun fetchAllGroups(): Result<List<FlashGroup>> =
                if (failFetch) Result.failure(IOException("Offline")) else Result.success(groupsFlow.value)
            override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
                Result.failure<FlashGroup>(UnsupportedOperationException())
            override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
                Result.failure<FlashGroup>(UnsupportedOperationException())
            override suspend fun deleteGroup(groupId: String) = Result.success(Unit)
            override suspend fun leaveGroup(groupId: String) = Result.success(Unit)
            override suspend fun removeMember(groupId: String, memberUid: String) = Result.success(Unit)
            override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
            override suspend fun ensureShareUrl(groupId: String) = Result.failure<String>(UnsupportedOperationException())
            override suspend fun acceptInvitation(inviteUrl: String) = Result.failure<FlashGroup>(UnsupportedOperationException())
            override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
            override suspend fun processPendingInvites(): Int = 0
        }
        val shared = mutableListOf<String>()
        val controller = MenuController(
            createInviteLink = { "https://flashpaper-app.web.app/join/#${it.id}" },
            appPreferences = StubPrefs(),
            userRepository = StubUsers(),
            groupRepository = groupsRepo,
            messageRepository = StubMessages(),
            authRepository = StubAuth(),
            scope = null,
        )

        controller.requestInvite { shared += it }
        assertTrue("Must NOT share generic app link when fetchAllGroups fails", shared.isEmpty())
        assertEquals("Couldn’t create invite", controller.uiState.value.alertTitle)
        assertNotNull(controller.uiState.value.alertMessage)

        // Add owned group directly to repository while scope == null (UI snapshot would be stale).
        controller.dismissAlert()
        failFetch = false
        groupsFlow.value = listOf(FlashGroup("g1", "Family", "alice", isOwned = true))
        controller.requestInvite { shared += it }
        assertEquals(1, shared.size)
        assertTrue(shared.single().contains("Family"))
        assertNull(controller.uiState.value.alertTitle)
    }

    // F066 + F068: MenuController reflects container-level isDeletingAccount and auth isSigningOut on creation.
    @Test
    fun f066_f068_menuControllerReflectsExternalDeletionAndSigningOutLocks() = runTest {
        val externalDeleting = MutableStateFlow(true)
        val auth = StubAuth().apply { signingOutFlow.value = true }
        val controller = MenuController(
            createInviteLink = { "" },
            appPreferences = StubPrefs(),
            userRepository = StubUsers(),
            groupRepository = EmptyGroups(),
            messageRepository = StubMessages(),
            authRepository = auth,
            externalDeletingAccountFlow = externalDeleting,
        )

        assertTrue(controller.uiState.value.isDeletingAccount)
        assertTrue(controller.uiState.value.isSigningOut)
        assertFalse(controller.uiState.value.canConfirmDeleteAccount)
        controller.requestSignOut()
        assertFalse(controller.uiState.value.showSignOutConfirm)
        controller.requestDeleteAccount()
        assertFalse(controller.uiState.value.showDeleteAccountConfirm)
    }

    private class StubPrefs : AppPreferencesRepository {
        override val autoSaveEnabled = MutableStateFlow(false)
        override val visualizerEnabled = MutableStateFlow(false)
        override val onboardingCompleted = MutableStateFlow(true)
        override val musicProvider = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val globalSensorPauses = MutableStateFlow(GlobalSensorPauses())
        override suspend fun setAutoSave(enabled: Boolean) = Unit
        override suspend fun setVisualizerEnabled(enabled: Boolean) = Unit
        override suspend fun setOnboardingCompleted(completed: Boolean) = Unit
        override suspend fun setMusicProvider(provider: MusicProviderType) = Unit
        override suspend fun updateGlobalSensorPauses(transform: (GlobalSensorPauses) -> GlobalSensorPauses) = Unit
    }

    private class StubUsers : UserRepository {
        override val currentUser = MutableStateFlow<FlashUser?>(FlashUser("alice", "Alice"))
        override val friends = MutableStateFlow<List<FlashUser>>(emptyList())
        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?) =
            Result.success(FlashUser("alice", displayName))
        override suspend fun refreshFriends() = Result.success(emptyList<FlashUser>())
    }

    private class StubAuth : AuthRepository {
        val signingOutFlow = MutableStateFlow(false)
        override val authState: StateFlow<AuthState> = MutableStateFlow(
            AuthState.SignedIn(FlashUser("alice", "Alice"), needsProfileSetup = false),
        )
        override val isSigningOut: StateFlow<Boolean> = signingOutFlow
        override suspend fun refreshSession(): AuthState = authState.value
        override suspend fun signInWithGoogle(idToken: String, displayName: String?, email: String?, photoUrl: String?) =
            Result.success(FlashUser("alice", "Alice"))
        override suspend fun signInDemoOffline(displayName: String) = Result.success(FlashUser("demo", displayName))
        override suspend fun signOut() = Unit
        override suspend fun deleteAccount() = Result.success(Unit)
    }

    private class StubMessages : MessageRepository {
        override val inboxTaps = MutableStateFlow<List<InboxTap>>(emptyList())
        override val isUploading = MutableStateFlow(false)
        override val isSyncing = MutableStateFlow(false)
        override suspend fun syncInbox() = Result.success(emptyList<InboxTap>())
        override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata) =
            Result.success(Unit)
        override suspend fun consumeLocalTap(tapId: String) = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean) = Result.success(0)
    }

    private class EmptyGroups : GroupRepository {
        override val groups = MutableStateFlow<List<FlashGroup>>(emptyList())
        override val groupOrderIds = MutableStateFlow<List<String>>(emptyList())
        override val orderedPages = flowOf(emptyList<List<FlashGroup>>())
        override suspend fun fetchAllGroups() = Result.success(emptyList<FlashGroup>())
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun deleteGroup(groupId: String) = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String) = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String) = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String) = Result.failure<String>(UnsupportedOperationException())
        override suspend fun acceptInvitation(inviteUrl: String) = Result.failure<FlashGroup>(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }
}
