package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class PeerMediaRefreshTest {
    @Test
    fun pushAndManualRefreshWaitForActualTransferActivity() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joining = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner", owner.publicKey)
        }
        val group = FlashGroup(UUID.randomUUID().toString(), "Transfers", "owner", isOwned = true)
        val transfers = AtomicInteger()
        val scope = CoroutineScope(SupervisorJob()).apply { cancel() }
        val push = PeerPush(
            authState = MutableStateFlow(AuthState.SignedOut),
            context = app,
            keyStore = keys,
            notifications = NotificationHelper(app, isAppInForeground = { true }),
            scope = scope,
            ownedGroup = { group },
            onInbox = {},
            mediaBackgroundConnector = { _, _, _, _ ->
                transfers.incrementAndGet()
                delay(25)
            },
            uid = { "owner" },
        )
        val now = System.currentTimeMillis()
        val offer = GroupSignal(GroupSignal.Action.INVITE, group.id, now, group.name, now / 1000)
        val link = PhoneGroupLink(owner.publicKey, offer)
        push.saveLink(link, offer.id.toString(), now)
        push.receive(mapOf("route" to link.route, "box" to link.request(joining)))
        assertEquals(1, push.memberships().size)
        push.mediaForeground(true)

        assertTrue(push.syncMediaInBackground(peerId = null, expectedMediaId = null, timeoutMs = 1_000L))
        assertEquals(1, transfers.get())
        push.refresh()
        assertEquals(2, transfers.get())
    }

    @Test
    fun foregroundRefreshDoesNotWaitBehindALiveRouteSession() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        app.getSharedPreferences("peer_push_v1", 0).edit().clear().commit()
        app.getSharedPreferences("peer_media_receipts", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val joining = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner", owner.publicKey)
        }
        val group = FlashGroup(UUID.randomUUID().toString(), "Live", "owner", isOwned = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // No background connector: the real connect path and its per-route lock are used.
            val push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedOut),
                context = app,
                keyStore = keys,
                notifications = NotificationHelper(app, scope = scope, isAppInForeground = { true }),
                scope = scope,
                ownedGroup = { group },
                onInbox = {},
                postForResponseOverride = { _, _ -> 500 to "" },
                uid = { "owner" },
            )
            val now = System.currentTimeMillis()
            val offer = GroupSignal(GroupSignal.Action.INVITE, group.id, now, group.name, now / 1000)
            val link = PhoneGroupLink(owner.publicKey, offer)
            push.saveLink(link, offer.id.toString(), now)
            push.receive(mapOf("route" to link.route, "box" to link.request(joining)))
            val peer = push.memberships().single().peer
            val route = push.channel("owner", peer).incoming

            // A foreground session is connected on the route and holds it for its whole life.
            val sessionStarted = CompletableDeferred<Unit>()
            val sessionEnded = CompletableDeferred<Unit>()
            val session = scope.launch {
                push.media.withRouteSession(route) {
                    sessionStarted.complete(Unit)
                    sessionEnded.await()
                }
            }
            sessionStarted.await()
            push.mediaForeground(true)

            val started = System.nanoTime()
            val completed = push.syncMediaInBackground(peerId = null, expectedMediaId = null, timeoutMs = 3_000L)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("A refresh behind a live session reported failure", completed)
            assertTrue("A refresh waited ${elapsedMs}ms behind a live session", elapsedMs < 2_000L)

            sessionEnded.complete(Unit)
            session.join()
        } finally {
            scope.cancel()
        }
    }
}
