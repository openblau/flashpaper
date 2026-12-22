package com.joeblau.flashpaper.feature.menu

import com.joeblau.flashpaper.core.haptics.RecordingHapticsEngine
import com.joeblau.flashpaper.core.model.AppPreferencesRepository
import com.joeblau.flashpaper.core.model.AuthRepository
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.MusicProviderType
import com.joeblau.flashpaper.core.model.UserRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pack 2 Menu invariants covering F014:
 * - Rapid policy changes cancel & serialize behind a single mutex so a superseded window
 *   never deletes messages after the user switches back to OFF or a longer retention window.
 * - Cancelling an in-flight persist rolls back optimistic UI state when not superseded.
 * - CancellationException during post-policy auto-flush propagates cleanly instead of being swallowed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack2MenuAutoFlushTest {

    @Test
    fun selectAutoFlushPolicy_supersedingOffCancelsInFlightPolicyAndPreventsStaleFlush() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.OFF)
        val firstPersistStarted = CompletableDeferred<Unit>()
        val firstPersistGate = CompletableDeferred<Unit>()
        val flushInvocations = mutableListOf<Boolean>()

        val controller = MenuController(
            createInviteLink = { "https://flashpaper.joeblau.com/invite/test" },
            appPreferences = StubAppPreferencesRepository(),
            userRepository = StubUserRepository(),
            groupRepository = StubGroupRepository(),
            messageRepository = StubMessageRepository(onFlush = { manual ->
                flushInvocations.add(manual)
                Result.success(0)
            }),
            authRepository = StubAuthRepository(),
            haptics = RecordingHapticsEngine(),
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            onAutoFlushPolicyChanged = { policy ->
                if (policy == AutoFlushPolicy.ONE_WEEK) {
                    firstPersistStarted.complete(Unit)
                    firstPersistGate.await()
                }
                persistedPolicy.value = policy
            },
        )

        val firstJob = launch { controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK) }
        firstPersistStarted.await()
        assertTrue(controller.uiState.value.isUpdatingAutoFlushPolicy)

        // Rapidly switch back to OFF before the ONE_WEEK write completes.
        val secondJob = launch { controller.selectAutoFlushPolicy(AutoFlushPolicy.OFF) }
        advanceUntilIdle()
        firstJob.join()
        secondJob.join()

        assertTrue(firstJob.isCancelled)
        assertEquals(AutoFlushPolicy.OFF, persistedPolicy.value)
        assertEquals(AutoFlushPolicy.OFF, controller.uiState.value.autoFlushPolicy)
        assertFalse(controller.uiState.value.isUpdatingAutoFlushPolicy)
        assertTrue("Superseded ONE_WEEK must never trigger an automatic flush", flushInvocations.isEmpty())
    }

    @Test
    fun selectAutoFlushPolicy_externalCancellationRollsBackOptimisticState() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.ONE_YEAR)
        val persistStarted = CompletableDeferred<Unit>()
        val persistGate = CompletableDeferred<Unit>()

        val controller = MenuController(
            createInviteLink = { "https://flashpaper.joeblau.com/invite/test" },
            appPreferences = StubAppPreferencesRepository(),
            userRepository = StubUserRepository(),
            groupRepository = StubGroupRepository(),
            messageRepository = StubMessageRepository(),
            authRepository = StubAuthRepository(),
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            onAutoFlushPolicyChanged = { policy ->
                persistStarted.complete(Unit)
                persistGate.await()
                persistedPolicy.value = policy
            },
        )

        val job = launch { controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_WEEK) }
        persistStarted.await()
        assertEquals(AutoFlushPolicy.ONE_WEEK, controller.uiState.value.autoFlushPolicy)

        job.cancel()
        job.join()

        // Not superseded by another selection, so optimistic UI rolls back to persisted policy.
        assertEquals(AutoFlushPolicy.ONE_YEAR, controller.uiState.value.autoFlushPolicy)
        assertFalse(controller.uiState.value.isUpdatingAutoFlushPolicy)
    }

    @Test
    fun selectAutoFlushPolicy_propagatesCancellationDuringPostPolicyFlush() = runTest {
        val persistedPolicy = MutableStateFlow(AutoFlushPolicy.OFF)
        val flushStarted = CompletableDeferred<Unit>()
        val flushGate = CompletableDeferred<Unit>()
        var caughtCancellation = false

        val controller = MenuController(
            createInviteLink = { "https://flashpaper.joeblau.com/invite/test" },
            appPreferences = StubAppPreferencesRepository(),
            userRepository = StubUserRepository(),
            groupRepository = StubGroupRepository(),
            messageRepository = StubMessageRepository(onFlush = {
                flushStarted.complete(Unit)
                flushGate.await()
                Result.success(0)
            }),
            authRepository = StubAuthRepository(),
            initialAutoFlushPolicy = persistedPolicy.value,
            autoFlushPolicyFlow = persistedPolicy,
            onAutoFlushPolicyChanged = { persistedPolicy.value = it },
        )

        val job = launch {
            try {
                controller.selectAutoFlushPolicy(AutoFlushPolicy.ONE_MONTH)
            } catch (cancelled: CancellationException) {
                caughtCancellation = true
                throw cancelled
            }
        }
        flushStarted.await()
        job.cancel()
        runCurrent()
        job.join()

        assertTrue(caughtCancellation)
        assertFalse(controller.uiState.value.isUpdatingAutoFlushPolicy)
    }

    private class StubAppPreferencesRepository : AppPreferencesRepository {
        override val onboardingCompleted: StateFlow<Boolean> = MutableStateFlow(true)
        override val autoSaveEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val visualizerEnabled: StateFlow<Boolean> = MutableStateFlow(false)
        override val musicProvider: StateFlow<MusicProviderType> = MutableStateFlow(MusicProviderType.AUTOMATIC)
        override val globalSensorPauses: StateFlow<com.joeblau.flashpaper.core.model.GlobalSensorPauses> =
            MutableStateFlow(com.joeblau.flashpaper.core.model.GlobalSensorPauses())
        override suspend fun setOnboardingCompleted(completed: Boolean) = Unit
        override suspend fun setAutoSave(enabled: Boolean) = Unit
        override suspend fun setVisualizerEnabled(enabled: Boolean) = Unit
        override suspend fun setMusicProvider(provider: MusicProviderType) = Unit
        override suspend fun updateGlobalSensorPauses(
            transform: (com.joeblau.flashpaper.core.model.GlobalSensorPauses) -> com.joeblau.flashpaper.core.model.GlobalSensorPauses,
        ) = Unit
    }

    private class StubUserRepository : UserRepository {
        override val currentUser: StateFlow<FlashUser?> = MutableStateFlow(FlashUser("u1", "Alice"))
        override val friends: StateFlow<List<FlashUser>> = MutableStateFlow(emptyList())
        override suspend fun updateProfile(displayName: String, avatarBytes: ByteArray?): Result<FlashUser> =
            Result.success(FlashUser("u1", displayName))
        override suspend fun refreshFriends(): Result<List<FlashUser>> = Result.success(emptyList())
    }

    private class StubGroupRepository : GroupRepository {
        override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val orderedPages: kotlinx.coroutines.flow.Flow<List<List<FlashGroup>>> = MutableStateFlow(emptyList())
        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = Result.success(emptyList())
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
            Result.failure(UnsupportedOperationException())
        override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.success("https://flashpaper.joeblau.com/invite/x")
        override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = Result.failure(UnsupportedOperationException())
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites(): Int = 0
    }

    private class StubMessageRepository(
        private val onFlush: suspend (Boolean) -> Result<Int> = { Result.success(0) },
    ) : MessageRepository {
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(emptyList())
        override suspend fun sendMedia(
            file: File,
            mediaType: CaptureMediaType,
            group: FlashGroup,
            metadata: com.joeblau.flashpaper.core.model.PlaybackMetadata,
        ): Result<Unit> = Result.success(Unit)
        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = onFlush(manual)
    }

    private class StubAuthRepository : AuthRepository {
        override val authState: StateFlow<AuthState> =
            MutableStateFlow(AuthState.SignedIn(FlashUser("u1", "Alice"), needsProfileSetup = false))
        override suspend fun signInWithGoogle(idToken: String, displayName: String?, email: String?, photoUrl: String?): Result<FlashUser> =
            Result.success(FlashUser("u1", "Alice"))
        override suspend fun signInDemoOffline(displayName: String): Result<FlashUser> =
            Result.success(FlashUser("u1", displayName))
        override suspend fun signOut() = Unit
        override suspend fun deleteAccount(): Result<Unit> = Result.success(Unit)
        override suspend fun refreshSession(): AuthState = authState.value
    }
}
