package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pack 3 regression tests for F116:
 * LoggedInBootstrapState.keysReadyUid is non-null ONLY after ensureKeysBootstrapped() succeeds
 * (SyncingGroups / SyncingInbox / Ready) and is ALWAYS null in Idle / BootstrappingKeys / Failed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Pack3BootstrapInvariantsTest {

    @Test
    fun `F116 keysReadyUid is null during BootstrappingKeys and Failed and non-null only after PKI succeeds`() = runTest {
        val keyGate = CompletableDeferred<Result<Unit>>()
        val groupGate = CompletableDeferred<Result<List<FlashGroup>>>()
        val pki = object : PkiRepository {
            override suspend fun ensureKeysBootstrapped(): Result<Unit> = keyGate.await()
            override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
            override suspend fun keyByteCount(): Int = 32
        }
        val groups = object : GroupRepository {
            override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
            override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
            override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())
            override suspend fun fetchAllGroups(): Result<List<FlashGroup>> = groupGate.await()
            override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
                Result.failure(UnsupportedOperationException())
            override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?): Result<FlashGroup> =
                Result.failure(UnsupportedOperationException())
            override suspend fun deleteGroup(groupId: String): Result<Unit> = Result.success(Unit)
            override suspend fun leaveGroup(groupId: String): Result<Unit> = Result.success(Unit)
            override suspend fun removeMember(groupId: String, memberUid: String): Result<Unit> = Result.success(Unit)
            override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
            override suspend fun ensureShareUrl(groupId: String): Result<String> = Result.failure(UnsupportedOperationException())
            override suspend fun acceptInvitation(inviteUrl: String): Result<FlashGroup> = Result.failure(UnsupportedOperationException())
            override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
            override suspend fun processPendingInvites(): Int = 0
        }
        val messages = object : MessageRepository {
            override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
            override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
            override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
            override suspend fun syncInbox(): Result<List<InboxTap>> = Result.success(emptyList())
            override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata): Result<Unit> =
                Result.success(Unit)
            override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
            override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
        }

        val coordinator = LoggedInBootstrapCoordinator(pki, groups, messages)
        assertNull(coordinator.state.value.keysReadyUid)
        assertTrue(coordinator.state.value.phase is LoggedInBootstrapPhase.Idle)

        val job = launch { coordinator.bootstrapForUser("alice") }
        runCurrent()

        // While PKI bootstrap is in flight, bootstrappedUid may identify the active target,
        // but keysReadyUid MUST be null and phase MUST be BootstrappingKeys.
        assertEquals(LoggedInBootstrapStage.BOOTSTRAPPING_KEYS, coordinator.state.value.stage)
        assertTrue(coordinator.state.value.phase is LoggedInBootstrapPhase.BootstrappingKeys)
        assertNull(coordinator.state.value.keysReadyUid)

        // Once PKI succeeds and we move to SyncingGroups, keysReadyUid becomes non-null.
        keyGate.complete(Result.success(Unit))
        runCurrent()
        assertEquals(LoggedInBootstrapStage.SYNCING_GROUPS, coordinator.state.value.stage)
        assertTrue(coordinator.state.value.phase is LoggedInBootstrapPhase.SyncingGroups)
        assertEquals("alice", coordinator.state.value.keysReadyUid)

        // If a later stage fails, phase becomes Failed and keysReadyUid is cleared to null.
        groupGate.complete(Result.failure(IllegalStateException("network offline")))
        advanceUntilIdle()
        job.join()
        assertEquals(LoggedInBootstrapStage.FAILED, coordinator.state.value.stage)
        assertTrue(coordinator.state.value.phase is LoggedInBootstrapPhase.Failed)
        assertNull(coordinator.state.value.keysReadyUid)
    }
}
