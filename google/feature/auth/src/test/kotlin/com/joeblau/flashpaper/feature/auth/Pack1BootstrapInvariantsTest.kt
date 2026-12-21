package com.joeblau.flashpaper.feature.auth

import com.joeblau.flashpaper.core.model.CaptureMediaType
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.InboxTap
import com.joeblau.flashpaper.core.model.MessageRepository
import com.joeblau.flashpaper.core.model.PkiRepository
import com.joeblau.flashpaper.core.model.PlaybackMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class Pack1BootstrapInvariantsTest {

    // F065: activeUidProvider cancels in-flight bootstrap for uidA when uidB starts and blocks stale publication.
    @Test
    fun f065_bootstrapCancelsPriorAccountAndNeverPublishesStaleUid() = runBlocking {
        var activeUid: String? = "alice"
        val aliceStarted = CompletableDeferred<Unit>()
        val releaseAlice = CompletableDeferred<Unit>()
        val pkiCalls = AtomicInteger(0)

        val pki = object : PkiRepository {
            override suspend fun ensureKeysBootstrapped(): Result<Unit> {
                val n = pkiCalls.incrementAndGet()
                if (n == 1) {
                    aliceStarted.complete(Unit)
                    releaseAlice.await()
                }
                return Result.success(Unit)
            }
            override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
            override suspend fun keyByteCount(): Int = 32
        }
        val groups = StubGroupRepository()
        val messages = StubMessageRepository()
        val coordinator = LoggedInBootstrapCoordinator(
            pkiRepository = pki,
            groupRepository = groups,
            messageRepository = messages,
            activeUidProvider = { activeUid },
        )

        val aliceJob = async(Dispatchers.Default) {
            runCatching { coordinator.bootstrapForUser("alice") }
        }
        withTimeout(5_000) { aliceStarted.await() }

        // Account switches to Bob while Alice's bootstrap is in flight.
        activeUid = "bob"
        val bobResult = coordinator.bootstrapForUser("bob")
        assertTrue(bobResult.isSuccess)
        assertEquals(LoggedInBootstrapStage.READY, coordinator.state.value.stage)
        assertEquals("bob", coordinator.state.value.bootstrappedUid)

        releaseAlice.complete(Unit)
        val aliceOutcome = runCatching { aliceJob.await() }
        assertTrue(
            "In-flight bootstrap for Alice must be cancelled when Bob starts",
            aliceJob.isCancelled || aliceOutcome.exceptionOrNull() is CancellationException ||
                aliceOutcome.getOrNull()?.exceptionOrNull() is CancellationException,
        )
        assertEquals("bob", coordinator.state.value.bootstrappedUid)
    }

    // F151: failing fetchAllGroups() or syncInbox() transitions to FAILED (never READY) so retry runs.
    @Test
    fun f151_failedGroupFetchOrInboxSyncTransitionsToFailedAndAllowsRetry() = runBlocking {
        val pki = object : PkiRepository {
            override suspend fun ensureKeysBootstrapped(): Result<Unit> = Result.success(Unit)
            override suspend fun resetKeys(): Result<Unit> = Result.success(Unit)
            override suspend fun keyByteCount(): Int = 32
        }
        val groups = StubGroupRepository(failFetch = true)
        val messages = StubMessageRepository(failSync = false)
        val coordinator = LoggedInBootstrapCoordinator(pki, groups, messages)

        // Step 2 failure -> FAILED, not READY.
        val first = coordinator.bootstrapForUser("alice")
        assertTrue(first.isFailure)
        assertEquals(LoggedInBootstrapStage.FAILED, coordinator.state.value.stage)

        // Now groups succeed but inbox sync fails -> still FAILED, not READY.
        groups.failFetch = false
        messages.failSync = true
        val second = coordinator.bootstrapForUser("alice")
        assertTrue(second.isFailure)
        assertEquals(LoggedInBootstrapStage.FAILED, coordinator.state.value.stage)

        // Now both succeed -> non-forced retry runs and transitions to READY.
        messages.failSync = false
        val third = coordinator.bootstrapForUser("alice")
        assertTrue(third.isSuccess)
        assertEquals(LoggedInBootstrapStage.READY, coordinator.state.value.stage)
        assertEquals("alice", coordinator.state.value.bootstrappedUid)
    }

    private class StubGroupRepository(
        @Volatile var failFetch: Boolean = false,
    ) : GroupRepository {
        override val groups: StateFlow<List<FlashGroup>> = MutableStateFlow(emptyList())
        override val groupOrderIds: StateFlow<List<String>> = MutableStateFlow(emptyList())
        override val orderedPages = kotlinx.coroutines.flow.flowOf(emptyList<List<FlashGroup>>())
        override suspend fun fetchAllGroups(): Result<List<FlashGroup>> =
            if (failFetch) Result.failure(IOException("Drive consent pending")) else Result.success(emptyList())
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

    private class StubMessageRepository(
        @Volatile var failSync: Boolean = false,
    ) : MessageRepository {
        override val inboxTaps: StateFlow<List<InboxTap>> = MutableStateFlow(emptyList())
        override val isUploading: StateFlow<Boolean> = MutableStateFlow(false)
        override val isSyncing: StateFlow<Boolean> = MutableStateFlow(false)
        override suspend fun syncInbox(): Result<List<InboxTap>> =
            if (failSync) Result.failure(IOException("Offline")) else Result.success(emptyList())
        override suspend fun sendMedia(file: File, mediaType: CaptureMediaType, group: FlashGroup, metadata: PlaybackMetadata): Result<Unit> =
            Result.success(Unit)
        override suspend fun consumeLocalTap(tapId: String): Result<Unit> = Result.success(Unit)
        override suspend fun flushUndownloadedMessages(manual: Boolean): Result<Int> = Result.success(0)
    }
}
