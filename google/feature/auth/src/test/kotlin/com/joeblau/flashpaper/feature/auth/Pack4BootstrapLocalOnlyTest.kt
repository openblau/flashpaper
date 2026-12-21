package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies F203: deferring Google Drive consent ("Later") runs local PKI-only bootstrap so
 * `keysReadyUid` is populated (unblocking `PhoneLinkDialog`), while a subsequent Drive consent
 * grant still runs full cloud bootstrap to [LoggedInBootstrapStage.READY].
 */
class Pack4BootstrapLocalOnlyTest {

    @Test
    fun f203_localOnlyBootstrapReadiesPkiKeysAndFullBootstrapStillRunsLater() = runBlocking {
        val pkiCalls = AtomicInteger(0)
        val groupCalls = AtomicInteger(0)
        val inboxCalls = AtomicInteger(0)

        val pki = object : PkiRepository {
            override suspend fun ensureKeysBootstrapped(): Result<Unit> {
                pkiCalls.incrementAndGet()
                return Result.success(Unit)
            }
            override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
            override suspend fun keyByteCount(): Int = 32
        }
        val groups = object : GroupRepository {
            override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
            override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
            override val orderedPages: Flow<List<List<FlashGroup>>> = flowOf(emptyList())
            override suspend fun fetchAllGroups(): Result<List<FlashGroup>> {
                groupCalls.incrementAndGet()
                return Result.success(emptyList())
            }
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
            override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata): Result<Unit> =
                Result.success(Unit)
            override suspend fun syncInbox(): Result<List<InboxTap>> {
                inboxCalls.incrementAndGet()
                return Result.success(emptyList())
            }
            override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
            override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
        }

        val coordinator = LoggedInBootstrapCoordinator(
            pkiRepository = pki,
            groupRepository = groups,
            messageRepository = messages,
            activeUidProvider = { "uid-1" },
        )

        val localResult = coordinator.bootstrapLocalOnlyForUser("uid-1")
        assertTrue(localResult.isSuccess)
        val localState = localResult.getOrThrow()
        assertEquals(LoggedInBootstrapStage.LOCAL_ONLY_READY, localState.stage)
        assertEquals("uid-1", localState.keysReadyUid)
        assertEquals(1, pkiCalls.get())
        assertEquals(0, groupCalls.get())
        assertEquals(0, inboxCalls.get())

        // Later, when Drive consent is granted, full bootstrap upgrades LOCAL_ONLY_READY -> READY.
        val fullResult = coordinator.bootstrapForUser("uid-1")
        assertTrue(fullResult.isSuccess)
        val fullState = fullResult.getOrThrow()
        assertEquals(LoggedInBootstrapStage.READY, fullState.stage)
        assertEquals("uid-1", fullState.keysReadyUid)
        assertEquals(1, groupCalls.get())
        assertEquals(1, inboxCalls.get())
    }
}
