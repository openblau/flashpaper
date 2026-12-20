package com.joeblau.flashpaper.core.cloud

import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.Locale

/**
 * New Android groups use Apple uppercase ids, legacy groups keep lowercase ids, and group
 * signals decode to lowercase. Invites, joins, renames and deletes must work for both.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class GroupIdCaseTest {
    private val legacyId = "0ad2e822-5860-4219-9df3-f89a018c3b5f"

    @Before
    @After
    fun clearState() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("paired_phones", 0).edit().clear().commit()
        app.getSharedPreferences("peer_push_v1", 0).edit().clear().commit()
        File(app.noBackupFilesDir, "peer-media").deleteRecursively()
    }

    @Test
    fun ownedGroupLookupIgnoresTheStoredIdCase() {
        val upper = FlashGroup(legacyId.uppercase(Locale.US), "New", "owner", isOwned = true)
        val lower = FlashGroup(legacyId, "Legacy", "owner", isOwned = true)
        assertEquals(upper, findOwnedGroup(listOf(upper), legacyId))
        assertEquals(lower, findOwnedGroup(listOf(lower), legacyId.uppercase(Locale.US)))
        assertNull(findOwnedGroup(listOf(lower.copy(isOwned = false)), legacyId))
        assertEquals(legacyId, membershipGroupId(legacyId.uppercase(Locale.US)))
    }

    @Test
    fun legacyLowercaseGroupInvitesJoinRenameAndDelete() = verifyLifecycle(legacyId)

    @Test
    fun appleUppercaseGroupInvitesJoinRenameAndDelete() = verifyLifecycle(legacyId.uppercase(Locale.US))

    private fun verifyLifecycle(storedId: String) = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val owner = PublicKeyCryptography.generateAgreementKeyPair()
        val peer = PublicKeyCryptography.generateAgreementKeyPair()
        var group = FlashGroup(storedId, "Weekend", "owner", isOwned = true)
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(owner)
            storeKey("pairing.owner", owner.publicKey)
        }
        val scope = CoroutineScope(SupervisorJob()).apply { cancel() }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            scope,
            ownedGroup = { id -> findOwnedGroup(listOf(group), id) }, onInbox = {}, uid = { "owner" },
        )
        val encoder = Base64.getEncoder()
        app.getSharedPreferences("paired_phones", 0).edit()
            .putBoolean(encoder.encodeToString(owner.publicKey) + "." + encoder.encodeToString(peer.publicKey), true)
            .commit()

        // Invite: the row uses the id the peer's reply decodes to.
        val offer = push.nearbyOffer(group, peer.publicKey).membership
        assertEquals(legacyId, offer.group)
        assertEquals(offer, push.memberships().single())

        // Join: the peer's JOIN signal arrives as 16 bytes and decodes to lowercase.
        val join = GroupSignal.decode(offer.signal(GroupSignal.Action.JOIN).encode(), System.currentTimeMillis() / 1000)
        val joined = applyGroupSignal(push.memberships(), offer.peer, join, System.currentTimeMillis())
        assertNotNull(joined)
        assertEquals(State.MEMBER, joined!!.entry.state)
        val slot = "groups." + owner.publicKey.web64()
        app.getSharedPreferences("peer_push_v1", 0).edit()
            .putString(slot, phoneMembershipJson.encodeToString(listOf(joined.entry))).commit()

        // A re-invite of a member returns the existing row instead of a second generation.
        assertEquals(joined.entry, push.nearbyOffer(group, peer.publicKey).membership)

        // Rename reaches the member row.
        group = group.copy(name = "Renamed")
        push.syncGroupTitles(listOf(group))
        assertEquals("Renamed", push.memberships().single().title)

        // Deleting the group by its stored id closes the row.
        push.deleted("owner", storedId)
        assertTrue(push.memberships().all { it.state == State.CLOSED })
    }
}
