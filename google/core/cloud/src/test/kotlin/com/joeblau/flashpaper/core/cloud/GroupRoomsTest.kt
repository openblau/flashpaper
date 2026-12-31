package com.joeblau.flashpaper.core.cloud

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.KeyStoreAliases
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Whole phones and an in-memory relay with the rules of google/cloud/functions/src/room.ts and peer.ts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class GroupRoomsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val relay = Relay()
    private var previousToken: String? = null

    @Before
    fun setUp() {
        previousToken = CloudPushBridge.latestFcmToken
        CloudPushBridge.recordToken("synthetic-fcm-token_".repeat(4))
    }

    @After
    fun tearDown() {
        relay.phones.forEach { it.stop() }
        CloudPushBridge::class.java.getDeclaredField("latestFcmToken").apply { isAccessible = true }
            .set(CloudPushBridge, previousToken)
        assertEquals("The relay would refuse these requests", emptyList<String>(), relay.malformed)
    }

    private fun phone(name: String, hasRooms: Boolean = true) = Phone(name, relay, app, hasRooms)

    private class Trip(val owner: Phone, val anna: Phone, val ben: Phone, val group: String)

    /** An owner, a first member and a second one who joins while the owner's phone is off. */
    private suspend fun trip(): Trip {
        val owner = phone("Owner")
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        anna.join(owner.link(group))
        relay.settle()
        val link = owner.link(group)
        relay.settle()
        assertEquals(1, joinNotices())
        owner.turnOff()
        ben.join(link)
        return Trip(owner, anna, ben, group)
    }

    /** Since the last call, because notice IDs start again with the app. */
    private fun joinNotices(): Int {
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return shadowOf(manager).allNotifications
            .count { it.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == "A new member joined your group." }
            .also { manager.cancelAll() }
    }

    // region Joining

    @Test
    fun joiningWhileTheOwnersPhoneIsOffConnectsEverybodyAtOnce() = runBlocking {
        val trip = trip()
        with(trip) {
            // Joining is complete when the call returns, and the owner has not done anything.
            assertEquals(State.MEMBER, ben.row(group)?.state)
            assertEquals(setOf("Owner", "Anna"), ben.members(group))
            // Ben sends before Anna has heard of Ben.
            ben.flash("from Ben", group)
            relay.settle()
            assertEquals(listOf("from Ben"), anna.flashes)
            assertEquals(setOf("Owner", "Ben"), anna.members(group))
            anna.flash("from Anna", group)
            relay.settle()
            assertEquals(listOf("from Anna"), ben.flashes)

            // The owner's phone gets both later, and does not send them to anybody a second time.
            assertEquals(emptyList<String>(), owner.flashes)
            assertEquals(0, joinNotices())
            owner.turnOn()
            relay.settle()
            assertEquals(listOf("from Anna", "from Ben"), owner.flashes)
            assertEquals(setOf("Anna", "Ben"), owner.members(group))
            assertEquals(1, joinNotices())
            owner.flash("from Owner", group)
            relay.settle()
            assertEquals(listOf("from Ben", "from Owner"), anna.flashes)
            assertEquals(listOf("from Anna", "from Owner"), ben.flashes)
            assertEquals(3, relay.uploads.get())
            // Everybody confirmed, so the uploads are gone.
            assertTrue(relay.blobs.keys.none { it.startsWith("photo") })

            // The other members appear in no list of groups.
            assertEquals(listOf("Owner"), ben.memberships().map { relay.nameOf(it.peer) })
            assertEquals(1, ben.memberships().size)
        }
    }

    @Test
    fun aSenderFindsSomebodyWhoJoinedSinceItLastLooked() = runBlocking {
        with(trip()) {
            // Nothing has been delivered to Anna yet, so only reading the room again shows Ben.
            assertFalse("Ben" in anna.members(group))
            anna.flash("hello Ben", group)
            relay.settle()
            assertEquals(listOf("hello Ben"), ben.flashes)
        }
    }

    @Test
    fun aLinkAdmitsOnePhone() = runBlocking {
        val owner = phone("Owner")
        val ben = phone("Ben")
        val eve = phone("Eve")
        val group = owner.own("Trip")
        val link = owner.link(group)
        relay.settle()
        owner.turnOff()
        ben.join(link)
        assertTrue(runCatching { eve.join(link) }.isFailure)
        relay.settle()
        owner.turnOn()
        relay.settle()
        assertNull(eve.row(group))
        assertEquals(setOf("Ben"), owner.members(group))
        // The owner's phone has forgotten the link, and did not put its push route back.
        assertTrue(owner.push.links(owner.uid, group).isEmpty())
        assertTrue(PhoneGroupLink.parse(link).route !in relay.routes)
        // Opening it again on the same phone changes nothing.
        ben.join(link)
        assertEquals(State.MEMBER, ben.row(group)?.state)
        assertEquals(2, relay.rooms.values.single().cards.size)
    }

    @Test
    fun aLostReplyDoesNotUseUpTheLink() = runBlocking {
        for (lostReplies in 1..2) {
            val owner = phone("Owner $lostReplies")
            val ben = phone("Ben $lostReplies")
            val group = owner.own("Trip")
            val link = owner.link(group)
            relay.settle()
            owner.turnOff()
            var losses = lostReplies
            relay.afterRoom = { action ->
                if (action == "join" && losses > 0) {
                    losses--
                    throw IOException("connection lost")
                }
            }
            ben.join(link)
            assertEquals(0, losses)
            assertEquals(State.MEMBER, ben.row(group)?.state)
            assertEquals(setOf("Owner $lostReplies"), ben.members(group))
        }
    }

    @Test
    fun anUnreachableRoomDoesNotEndAJoinAndIsAskedAgain() = runBlocking {
        val owner = phone("Owner")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        val link = owner.link(group)
        relay.settle()
        owner.turnOff()
        relay.beforeRoom = { 503 to "" }
        ben.join(link)
        assertEquals(State.JOINING, ben.row(group)?.state)
        relay.beforeRoom = { null }
        ben.start()
        relay.settle()
        assertEquals(State.MEMBER, ben.row(group)?.state)
        owner.turnOn()
        relay.settle()
        assertEquals(setOf("Ben"), owner.members(group))
        assertEquals(1, joinNotices())
    }

    @Test
    fun aGreetingThatWasInterruptedIsSentAfterARestart() = runBlocking {
        val owner = phone("Owner")
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        anna.join(owner.link(group))
        relay.settle()
        val link = owner.link(group)
        relay.settle()
        owner.turnOff()
        // Ben's phone loses its connection right after the relay let it in.
        relay.afterRoom = { if (it == "join") ben.isOnline = false }
        ben.join(link)
        assertEquals(State.MEMBER, ben.row(group)?.state)
        relay.afterRoom = {}
        relay.settle()
        assertEquals(setOf("Owner"), anna.members(group))
        ben.turnOn()
        relay.settle()
        assertEquals(setOf("Owner", "Ben"), anna.members(group))
        anna.flash("hello", group)
        relay.settle()
        assertEquals(listOf("hello"), ben.flashes)
    }

    // endregion
    // region Sending and receiving

    @Test
    fun aFlashFromAnUnknownMemberWaitsUntilTheRoomCanBeRead() = runBlocking {
        with(trip()) {
            ben.flash("early", group)
            relay.beforeRoom = { throw IOException("timeout") }
            relay.settle()
            assertEquals(emptyList<String>(), anna.flashes)
            assertTrue(anna.push.pendingOutboxCount() > 0)
            anna.start()
            relay.settle()
            assertEquals(emptyList<String>(), anna.flashes)
            relay.beforeRoom = { null }
            anna.start()
            relay.settle()
            assertEquals(listOf("early"), anna.flashes)
            assertEquals(0, anna.push.pendingOutboxCount())
        }
    }

    @Test
    fun heldFlashesAreHandledByTheBackgroundWorkerToo() = runBlocking {
        with(trip()) {
            ben.flash("early", group)
            relay.beforeRoom = { throw IOException("timeout") }
            relay.settle()
            relay.beforeRoom = { null }
            relay.skew += 6_000
            assertTrue(anna.push.drainPendingFollowUps())
            relay.settle()
            assertEquals(listOf("early"), anna.flashes)
        }
    }

    @Test
    fun aHeldFlashIsDroppedAfterADay() = runBlocking {
        with(trip()) {
            ben.flash("early", group)
            relay.beforeRoom = { throw IOException("timeout") }
            relay.settle()
            relay.skew += DAY_MS + 1
            anna.push.drainPendingFollowUps()
            assertEquals(0, anna.push.pendingOutboxCount())
        }
    }

    @Test
    fun aFlashSentWithoutALookAtTheRoomStillReachesNewMembers() = runBlocking {
        with(trip()) {
            relay.beforeRoom = { throw IOException("timeout") }
            anna.flash("blind", group)
            assertFalse("Ben" in anna.members(group))
            relay.beforeRoom = { null }
            anna.push.refresh()
            relay.settle()
            assertEquals(listOf("blind"), ben.flashes)
            owner.turnOn()
            relay.settle()
            assertEquals(listOf("blind"), ben.flashes)
            assertEquals(listOf("blind"), owner.flashes)
            assertTrue(relay.blobs.keys.none { it.startsWith("photo") })
        }
    }

    @Test
    fun aGroupTapReachesEveryMemberOnceWithoutTheOwner() = runBlocking {
        with(trip()) {
            relay.settle()
            relay.pushes.clear()
            ben.push.tapGroup(requireNotNull(ben.row(group)))
            assertEquals(listOf("Anna", "Owner"), relay.pushes.filter { it.action == "notify" }.map { it.phone.name }.sorted())
            relay.settle()
            relay.pushes.clear()
            owner.turnOn()
            relay.settle()
            // The owner's phone knows that Anna was told already.
            assertEquals(0, relay.pushes.count { it.action == "notify" })
        }
    }

    @Test
    fun otherMembersCannotActAsTheOwner() = runBlocking {
        with(trip()) {
            relay.settle()
            val row = requireNotNull(anna.row(group))
            val edge = ben.push.deliveryMemberships().single { it.coMember && it.peer == anna.peer }
            for (action in listOf(GroupSignal.Action.REMOVE, GroupSignal.Action.CONFIRM, GroupSignal.Action.INVITE)) {
                ben.push.sendSignal(ben.uid, edge.copy(generation = row.generation), action)
            }
            val offer = RoomOffer(group, row.generation, ByteArray(32) { 9 }, relay.now())
            ben.push.sendSilentControl(ben.uid, anna.peer, offer.encode(), group)
            relay.settle()
            assertEquals(row, anna.row(group))
            assertEquals(1, anna.memberships().size)
            assertNotNull(anna.room(group))
            assertEquals(0, relay.requests.count { it["invite"]?.jsonPrimitive?.content == RoomInvitation(ByteArray(32) { 9 }).id })
        }
    }

    @Test
    fun iCloudMembersGetFlashesButNoGroupTaps() = runBlocking {
        with(trip()) {
            // Cloe is in the group through iCloud, which only an iPhone can do.
            val cloe = phone("Cloe")
            val inbox = ByteArray(32) { 6 }.web64()
            relay.routes[inbox] = Relay.Route("cloe", cloe)
            val id = ByteArray(32) { 7 }.web64()
            val key = requireNotNull(ben.room(group)).keys.first().bytes
            val card = RoomCard(0, RoomCard.CLOUD, cloe.key.publicKey, inbox, relay.now(), "Cloe", ByteArray(16) { 8 })
            relay.rooms.values.single().let {
                it.cards[id] = Relay.Card("cloe", card.seal(id, key), relay.now(), null)
                it.version++
            }
            ben.flash("from Ben", group)
            assertEquals(1, relay.pushes.count { it.route == inbox })
            assertEquals(setOf("Owner", "Anna", "Cloe"), ben.members(group))
            ben.push.tapGroup(requireNotNull(ben.row(group)))
            assertEquals(1, relay.pushes.count { it.route == inbox })
            // An Android owner has no iCloud group that Cloe could belong to, and does not make one up.
            owner.turnOn()
            relay.settle()
            assertEquals(setOf("Anna", "Ben"), owner.members(group))
        }
    }

    // endregion
    // region Leaving

    @Test
    fun aRemovedMemberCanNeitherReadNorReachTheGroup() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            val known = requireNotNull(ben.room(group)).cards.values.map { it.inbox }
            assertEquals(2, known.size)
            ben.turnOff()
            owner.push.endMembership(owner.memberships().single { it.peer == ben.peer })
            relay.settle()
            val room = relay.rooms.values.single()
            assertEquals(1, room.epoch)
            assertEquals(2, room.cards.size)
            assertEquals(setOf("Owner"), anna.members(group))
            assertEquals(1, anna.room(group)?.epoch)
            // The inbox routes that Ben knew are gone.
            assertTrue(known.none { it in relay.routes })

            ben.turnOn()
            relay.settle()
            assertNull(ben.row(group))
            assertNull(ben.room(group))
            assertEquals(emptySet<String>(), ben.members(group))

            anna.flash("still here", group)
            relay.settle()
            assertEquals(listOf("still here"), owner.flashes)
            assertEquals(emptyList<String>(), ben.flashes)

            // The same person can come back with a new link.
            ben.join(owner.link(group))
            relay.settle()
            ben.flash("back", group)
            relay.settle()
            assertEquals(listOf("back"), anna.flashes)
            assertEquals(setOf("Anna", "Ben"), owner.members(group))
        }
    }

    @Test
    fun aRemovalThatTheRelayMissedIsRepeatedAndNeverUndone() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            assertEquals(1, joinNotices())
            ben.turnOff()
            relay.beforeRoom = { action -> if (action == "rekey") 503 to "" else null }
            runCatching { owner.push.endMembership(owner.memberships().single { it.peer == ben.peer }) }
            relay.settle()
            assertEquals(3, relay.rooms.values.single().cards.size)
            // Even without the closed row, the card must not bring the member back.
            owner.forgetClosedRows()
            owner.start()
            relay.settle()
            assertEquals(setOf("Anna"), owner.members(group))
            assertEquals(0, joinNotices())
            relay.beforeRoom = { null }
            owner.start()
            relay.settle()
            assertEquals(2, relay.rooms.values.single().cards.size)
            assertEquals(1, relay.rooms.values.single().epoch)
            assertEquals(setOf("Anna"), owner.members(group))
        }
    }

    @Test
    fun leavingTakesEffectForEverybodyWithoutTheOwnersPhone() = runBlocking {
        with(trip()) {
            relay.settle()
            assertTrue("Ben" in anna.members(group))
            ben.push.endMembership(requireNotNull(ben.row(group)))
            relay.settle()
            assertNull(ben.room(group))
            anna.flash("without Ben", group)
            relay.settle()
            assertEquals(emptyList<String>(), ben.flashes)
            assertFalse("Ben" in anna.members(group))
            owner.turnOn()
            relay.settle()
            assertEquals(setOf("Anna"), owner.members(group))
            assertEquals(listOf("without Ben"), owner.flashes)

            // The owner knew Anna, so the key changes when Anna leaves.
            anna.push.endMembership(requireNotNull(anna.row(group)))
            relay.settle()
            assertEquals(emptySet<String>(), owner.members(group))
            assertEquals(1, relay.rooms.values.single().epoch)
            assertEquals(1, relay.rooms.values.single().cards.size)
        }
    }

    @Test
    fun deletingAGroupClosesItsRoom() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            owner.owned.clear()
            owner.push.deleted(owner.uid, group)
            relay.settle()
            assertTrue(relay.rooms.isEmpty())
            assertNull(owner.room(group))
            assertEquals(emptySet<String>(), anna.members(group))
            assertEquals(emptySet<String>(), ben.members(group))
        }
    }

    @Test
    fun anExpiredRoomIsOpenedAgainAndOfferedToEverybody() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            // Nobody opened the app for two months, so the relay has forgotten the room.
            relay.rooms.clear()
            relay.invites.clear()
            relay.skew += 61 * DAY_MS
            anna.start()
            relay.settle()
            assertEquals(State.MEMBER, anna.row(group)?.state)
            assertEquals(setOf("Owner"), anna.members(group))
            owner.start()
            relay.settle()
            // Ben finds a room without Ben's card in it, which does not mean that the owner removed Ben this time.
            assertEquals(State.MEMBER, ben.row(group)?.state)
            owner.turnOff()
            assertEquals(setOf("Owner", "Ben"), anna.members(group))
            ben.flash("again", group)
            relay.settle()
            assertEquals(listOf("again"), anna.flashes)
            assertTrue(requireNotNull(anna.room(group)).epoch > 0)
        }
    }

    @Test
    fun aKeyChangeWaitsForACardThatCannotBeOpened() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            val room = relay.rooms.values.single()
            // Somebody is in the middle of joining with an invitation that this phone does not know.
            room.cards[ByteArray(32) { 5 }.web64()] = Relay.Card("someone", "A".repeat(64), relay.now(), null)
            room.version++
            ben.turnOff()
            owner.push.endMembership(owner.memberships().single { it.peer == ben.peer })
            relay.settle()
            assertEquals(0, room.epoch)
            assertEquals(4, room.cards.size)
            relay.skew += DAY_MS + 1
            owner.start()
            relay.settle()
            assertEquals(1, room.epoch)
            assertEquals(2, room.cards.size)
            assertEquals(setOf("Owner"), anna.members(group))
        }
    }

    @Test
    fun aPhoneThatHasNotFinishedJoiningKeepsUpWithAKeyChange() = runBlocking {
        val owner = phone("Owner")
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        anna.join(owner.link(group))
        relay.settle()
        val link = owner.link(group)
        relay.settle()
        // Ben's phone stops after the relay let it in, before it published a card with an inbox.
        relay.beforeRoom = { action -> if (action == "write") 503 to "" else null }
        ben.join(link)
        ben.turnOff()
        owner.start()
        relay.settle()
        assertEquals(setOf("Anna", "Ben"), owner.members(group))
        assertTrue(owner.push.links(owner.uid, group).isEmpty())
        // Nothing is sent to the empty inbox of that card.
        anna.flash("hello", group)
        assertTrue(relay.pushes.none { it.route == RoomCard.NO_INBOX })
        assertEquals(setOf("Owner"), anna.members(group))

        owner.push.endMembership(owner.memberships().single { it.peer == anna.peer })
        relay.beforeRoom = { null }
        relay.settle()
        owner.start()
        ben.turnOn()
        relay.settle()
        assertEquals(1, relay.rooms.values.single().epoch)
        assertEquals(1, ben.room(group)?.epoch)
        assertEquals(setOf("Owner"), ben.members(group))
        owner.flash("welcome", group)
        relay.settle()
        assertEquals(listOf("welcome"), ben.flashes)
    }

    // endregion
    // region Other versions

    @Test
    fun phonesWithoutRoomsStillGetEverythingThroughTheOwnerOnce() = runBlocking {
        val owner = phone("Owner")
        val old = phone("Old", hasRooms = false)
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        for (phone in listOf(old, anna, ben)) {
            phone.join(owner.link(group))
            relay.settle()
        }
        assertEquals(setOf("Old", "Anna", "Ben"), owner.members(group))
        assertEquals(State.MEMBER, old.row(group)?.state)
        old.flash("old phone", group)
        relay.settle()
        for (phone in listOf(owner, anna, ben)) assertEquals(listOf("old phone"), phone.flashes)
        ben.flash("new phone", group)
        relay.settle()
        for (phone in listOf(owner, anna)) assertEquals(listOf("new phone", "old phone"), phone.flashes)
        assertEquals(listOf("new phone"), old.flashes)

        // A group tap from either kind reaches the others once.
        for (sender in listOf(old, ben)) {
            relay.pushes.clear()
            sender.push.tapGroup(requireNotNull(sender.row(group)))
            relay.settle()
            assertEquals(
                listOf("Anna", "Ben", "Old", "Owner").filter { it != sender.name },
                relay.pushes.filter { it.action == "notify" }.map { it.phone.name }.sorted(),
            )
        }
    }

    @Test
    fun anOwnerWithoutRoomsConfirmsAndForwardsAsBefore() = runBlocking {
        val owner = phone("Owner", hasRooms = false)
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        for (phone in listOf(anna, ben)) {
            phone.join(owner.link(group))
            assertEquals(State.JOINING, phone.row(group)?.state)
            relay.settle()
            assertEquals(State.MEMBER, phone.row(group)?.state)
        }
        anna.flash("hello", group)
        relay.settle()
        assertEquals(listOf("hello"), owner.flashes)
        assertEquals(listOf("hello"), ben.flashes)
        assertTrue(relay.rooms.isEmpty())
    }

    @Test
    fun aGroupFromBeforeRoomsIsOfferedOne() = runBlocking {
        // The page that Google serves for a function that does not exist.
        relay.beforeRoom = { 404 to "<html><title>404 Page not found</title></html>" }
        val owner = phone("Owner")
        val anna = phone("Anna")
        val ben = phone("Ben")
        val group = owner.own("Trip")
        for (phone in listOf(anna, ben)) {
            phone.join(owner.link(group))
            relay.settle()
            assertEquals(State.MEMBER, phone.row(group)?.state)
        }
        assertEquals(setOf("Owner"), anna.members(group))
        anna.flash("through the owner", group)
        relay.settle()
        assertEquals(listOf("through the owner"), ben.flashes)

        relay.beforeRoom = { null }
        owner.start()
        relay.settle()
        owner.turnOff()
        assertEquals(setOf("Owner", "Ben"), anna.members(group))
        ben.flash("direct", group)
        relay.settle()
        assertEquals(listOf("direct"), anna.flashes)

        // Nobody without a card is left, so there is nothing to offer tomorrow either.
        val offered = relay.requests.count { it.action == "invite" }
        relay.skew += DAY_MS
        owner.turnOn()
        relay.settle()
        assertEquals(offered, relay.requests.count { it.action == "invite" })
    }

    @Test
    fun aMemberWithoutACardIsOfferedTheRoomOnceADay() = runBlocking {
        val owner = phone("Owner")
        val old = phone("Old", hasRooms = false)
        val group = owner.own("Trip")
        old.join(owner.link(group))
        relay.settle()
        fun offers() = relay.pushes.count { push ->
            push.phone == old && push.action == "silent" && RoomOffer.isPacket(PeerChannel(old.key, owner.key.publicKey).decrypt(push.box))
        }
        owner.start()
        relay.settle()
        assertEquals(1, offers())
        owner.start()
        relay.settle()
        assertEquals(1, offers())
        relay.skew += DAY_MS
        owner.start()
        relay.settle()
        assertEquals(2, offers())
    }

    // endregion
    // region Keys, requests and the queue

    @Test
    fun signingOutStopsDeliveriesUntilTheAccountIsBack() = runBlocking {
        with(trip()) {
            relay.settle()
            val inbox = requireNotNull(ben.room(group)).inboxes.first().route
            assertTrue(inbox in relay.routes)
            ben.push.revokeAllForIdentityChange(ben.uid)
            assertFalse(inbox in relay.routes)
            anna.flash("while Ben was away", group)
            relay.settle()
            assertEquals(emptyList<String>(), ben.flashes)
            ben.start()
            relay.settle()
            assertTrue(inbox in relay.routes)
            anna.push.refresh()
            relay.settle()
            assertEquals(listOf("while Ben was away"), ben.flashes)
        }
    }

    @Test
    fun resettingKeysTakesThePhoneOutOfItsRooms() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            ben.resetKeys()
            relay.settle()
            assertNull(ben.room(group))
            assertEquals(2, relay.rooms.values.single().cards.size)
            anna.flash("hello", group)
            relay.settle()
            assertEquals(setOf("Owner"), anna.members(group))
            assertEquals(emptyList<String>(), ben.flashes)
            owner.resetKeys()
            relay.settle()
            assertTrue(relay.rooms.isEmpty())
            assertNull(owner.room(group))
        }
    }

    @Test
    fun aNewIdentityKeyKeepsAMemberReachable() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            assertEquals(1, joinNotices())
            for (phone in listOf(ben, owner)) {
                relay.pushes.clear()
                val old = phone.peer
                phone.rotateKey()
                relay.settle()
                // Nobody waits for a flash to find out about the new key.
                for (other in listOf(owner, anna, ben)) {
                    assertTrue(
                        "${other.name} still sends to the old key of ${phone.name}",
                        requireNotNull(other.room(group)).cards.values.none { it.peer == old },
                    )
                }
            }
            assertEquals(1, relay.rooms.size)
            assertEquals(setOf("Owner", "Ben"), anna.members(group))
            assertEquals(setOf("Owner", "Anna"), ben.members(group))
            ben.flash("new key", group)
            relay.settle()
            assertEquals(listOf("new key"), anna.flashes)
            assertEquals(listOf("new key"), owner.flashes)
            anna.flash("answer", group)
            relay.settle()
            assertEquals(listOf("answer"), ben.flashes)
            assertEquals(listOf("answer", "new key"), owner.flashes)
            assertEquals(0, joinNotices())
        }
    }

    @Test
    fun aMemberWhoseNewIdentityKeyTheOwnerOnlyKnowsFromTheRoomMissesNothing() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            // Also somebody who joined through the room can reach the owner directly.
            val direct = PeerChannel(owner.key, ben.key.publicKey).incoming
            assertTrue(direct in relay.routes)
            relay.routes.remove(direct)
            ben.rotateKey()
            relay.settle()
            anna.turnOff()
            ben.waitsForPushes = true
            owner.push.endMembership(owner.memberships().single { it.peer == anna.peer })
            relay.settle()
            // Ben moves to a new inbox while this flash is on its way to the old one.
            owner.flash("on its way", group)
            relay.settle()
            ben.waitsForPushes = false
            relay.settle()
            assertEquals(1, ben.room(group)?.epoch)
            assertEquals(listOf("on its way"), ben.flashes)
            owner.flash("after removal", group)
            relay.settle()
            ben.flash("reply", group)
            relay.settle()
            assertEquals(listOf("after removal", "on its way"), ben.flashes)
            owner.push.tapGroup(owner.memberships().single { it.state == State.MEMBER })
            relay.settle()
            assertTrue(ben.hasHandledLastPush)
            assertEquals(listOf("reply"), owner.flashes)
        }
    }

    @Test
    fun aMemberWhoseKeyChangeWasNeverConfirmedMissesNothing() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            ben.waitsForPushes = true
            ben.rotateKey()
            relay.settle()
            // The owner has moved to the new key, but its confirmation is lost.
            relay.losePushes(ben)
            ben.waitsForPushes = false
            owner.flash("to the new key", group)
            relay.settle()
            assertEquals(listOf("to the new key"), ben.flashes)
            owner.push.tapGroup(owner.memberships().single { it.peer == ben.peer })
            relay.settle()
            assertTrue(ben.hasHandledLastPush)
            ben.flash("reply", group)
            relay.settle()
            assertEquals(listOf("reply"), owner.flashes)
        }
    }

    @Test
    fun flashesSentHalfwayThroughAKeyChangeArrive() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            for (phone in listOf(ben, owner)) {
                // The others learn the new key, but their confirmation does not get through yet.
                phone.waitsForPushes = true
                phone.rotateKey()
                relay.settle()
                phone.flash("halfway ${phone.name}", group)
                relay.settle()
            }
            assertEquals(listOf("halfway Ben", "halfway Owner"), anna.flashes)
            assertEquals(listOf("halfway Ben"), owner.flashes)
            for (phone in listOf(ben, owner)) phone.waitsForPushes = false
            relay.settle()
            assertEquals(listOf("halfway Owner"), ben.flashes)
            assertEquals(listOf("halfway Ben"), owner.flashes)
            anna.flash("answer", group)
            relay.settle()
            assertEquals(listOf("answer", "halfway Owner"), ben.flashes)
            assertEquals(listOf("answer", "halfway Ben"), owner.flashes)
        }
    }

    @Test
    fun everyRequestHasExactlyTheFieldsTheRelayAllows() = runBlocking {
        with(trip()) {
            owner.turnOn()
            relay.settle()
            // write, rekey with something to drop, revoke of a used standing invitation, leave and close
            owner.push.endMembership(owner.memberships().single { it.peer == ben.peer })
            relay.settle()
            val old = phone("Old", hasRooms = false)
            old.join(owner.link(group))
            relay.settle()
            anna.push.endMembership(requireNotNull(anna.row(group)))
            relay.settle()
            owner.start()
            relay.settle()
            owner.push.deleted(owner.uid, group)
            relay.settle()
        }
        val sent = relay.requests.groupBy({ it.action }, { (it.keys - "action").sorted() }).mapValues { it.value.toSet() }
        val expected = mapOf(
            "open" to setOf(listOf("admin", "box", "card", "owner", "room")),
            "invite" to setOf(listOf("admin", "box", "invite", "room", "route"), listOf("admin", "box", "invite", "room")),
            "revoke" to setOf(listOf("admin", "invite", "room")),
            "join" to setOf(listOf("box", "card", "invite", "owner")),
            "read" to setOf(listOf("card", "owner", "room", "version")),
            "write" to setOf(listOf("box", "card", "owner", "room")),
            "leave" to setOf(listOf("card", "owner", "room")),
            "rekey" to setOf(listOf("admin", "drop", "grants", "room", "version")),
            "close" to setOf(listOf("admin", "room")),
        )
        assertEquals(expected, sent)
        // Leaving takes the card along, so that key change has nothing to drop and says so.
        assertTrue(relay.requests.any { it.action == "rekey" && it.getValue("drop").jsonArray.isEmpty() })
        assertTrue(relay.requests.none { body -> body.values.any { it is kotlinx.serialization.json.JsonNull } })
    }

    @Test
    fun aRoomThatIsAlreadyGoneCountsAsClosed() = runBlocking {
        for (answer in listOf(204, 403, 404)) {
            val owner = phone("Owner $answer")
            val group = owner.own("Trip")
            owner.link(group)
            relay.settle()
            relay.beforeRoom = { action -> if (action == "close") answer to "" else null }
            owner.push.deleted(owner.uid, group)
            relay.settle()
            relay.requests.clear()
            owner.start()
            relay.settle()
            assertEquals("$answer", 0, relay.requests.count { it.action == "close" })
        }
    }

    @Test
    fun aRefreshThatIsStillQueuedDoesNotBlockTheQueue() = runBlocking {
        val anna = phone("Anna")
        relay.settle()
        val item = PendingPeerFollowUp(user = anna.uid, kind = PendingPeerFollowUp.Kind.REFRESH, createdAtMs = relay.now())
        anna.preferences("peer_push_v1").edit()
            .putString(PeerPush.FOLLOW_UP_OUTBOX_KEY, phoneMembershipJson.encodeToString(listOf(item))).commit()
        assertEquals(true, withTimeoutOrNull(5_000) { anna.push.drainPendingFollowUps() })
        assertEquals(0, anna.push.pendingOutboxCount())
    }

    // endregion

    private class Relay {
        class Route(val owner: String, val phone: Phone)
        class Card(val owner: String, var box: String, val at: Long, var grant: String?)
        class Room(val admin: String, val cards: MutableMap<String, Card>, var version: Long = 1, var epoch: Int = 0)
        class Invite(val room: String, val grant: String, val epoch: Int, val route: String?, var claimed: String?)
        class Push(val phone: Phone, val action: String, val route: String, val box: String)
        private class Rejected(val status: Int) : Exception()

        val phones = java.util.concurrent.CopyOnWriteArrayList<Phone>()
        val routes: MutableMap<String, Route> = ConcurrentHashMap()
        val rooms: MutableMap<String, Room> = ConcurrentHashMap()
        val invites: MutableMap<String, Invite> = ConcurrentHashMap()
        val blobs: MutableMap<String, ByteArray> = ConcurrentHashMap()
        val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()
        val pushes = java.util.concurrent.CopyOnWriteArrayList<Push>()
        val malformed = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Uploaded flashes, without profiles and member lists. */
        val uploads = AtomicInteger()
        private val queue = ArrayDeque<Push>()

        /** Answers instead of the room when it returns something, or fails the connection. */
        @Volatile var beforeRoom: (action: String) -> Pair<Int, String>? = { null }

        /** Runs once the room has handled a request, so an exception is a lost reply. */
        @Volatile var afterRoom: (action: String) -> Unit = {}

        /** Added to the clocks of every phone. */
        @Volatile var skew = 0L

        fun now() = System.currentTimeMillis() + skew

        fun nameOf(peer: String) = phones.firstOrNull { it.peer == peer }?.name ?: "somebody unknown"

        private fun reject(status: Int): Nothing = throw Rejected(status)
        private fun isKey(text: String?) = text != null && runCatching { RoomFormat.decodeKey(text) }.isSuccess
        private fun isSealed(text: String?) = text != null && text.length in 64..512 && runCatching { RoomFormat.decode(text) }.isSuccess

        @Synchronized
        fun push(phone: Phone, fields: Map<String, String>): Int {
            if (!phone.isOnline) throw IOException("offline")
            val action = fields.getValue("action")
            val route = fields.getValue("route")
            if (!isKey(route)) return 400.also { malformed += "$action $route" }
            fields["box"]?.let { box ->
                if (fields.size != 3 || box.length !in 64..512) return 400.also { malformed += "$action box" }
                val target = routes[route]?.phone ?: return 404
                Push(target, action, route, box).let {
                    pushes += it
                    queue += it
                }
                return 204
            }
            val owner = fields["owner"]
            if (!isKey(owner) || owner == route) return 400.also { malformed += "$action owner" }
            val old = routes[route]
            if (old != null && old.owner != owner) return 403
            if (action == "register") routes[route] = Route(requireNotNull(owner), phone) else routes.remove(route)
            return 204
        }

        @Synchronized
        fun room(phone: Phone, body: JsonObject): Pair<Int, String> {
            if (!phone.isOnline) throw IOException("offline")
            requests += body
            beforeRoom(body.action)?.let { return it }
            val reply = try {
                if (!isValid(body)) {
                    malformed += body.toString()
                    reject(400)
                }
                handle(body)
            } catch (rejected: Rejected) {
                return rejected.status to ""
            }
            afterRoom(body.action)
            return if (reply == null) 204 to "" else 200 to reply.toString()
        }

        /** `parseRoomRequest`. */
        private fun isValid(body: JsonObject): Boolean {
            fun string(name: String) = body[name]?.jsonPrimitive?.takeIf { it.isString }?.content
            fun has(vararg names: String) = body.keys == names.toSet() + "action"
            fun keys(vararg names: String) = names.all { isKey(string(it)) }
            fun hasVersion() = body.getValue("version").jsonPrimitive.let { !it.isString && it.long >= 0 }
            return when (body.action) {
                "open" -> has("room", "admin", "card", "owner", "box") && keys("room", "admin", "card", "owner") && isSealed(string("box"))
                "invite" -> (has("room", "admin", "invite", "box") || has("room", "admin", "invite", "box", "route") && keys("route")) &&
                    keys("room", "admin", "invite") && isSealed(string("box"))
                "revoke" -> has("room", "admin", "invite") && keys("room", "admin", "invite")
                "join" -> has("invite", "card", "owner", "box") && keys("invite", "card", "owner") && isSealed(string("box"))
                "read" -> (has("room", "card", "owner") || has("room", "card", "owner", "version") && hasVersion()) &&
                    keys("room", "card", "owner")
                "write" -> has("room", "card", "owner", "box") && keys("room", "card", "owner") && isSealed(string("box"))
                "leave" -> has("room", "card", "owner") && keys("room", "card", "owner")
                "rekey" -> has("room", "admin", "version", "drop", "grants") && keys("room", "admin") && hasVersion() &&
                    body.getValue("drop").jsonArray.all { isKey(it.jsonPrimitive.content) } &&
                    body.getValue("grants").jsonObject.all { (id, box) -> isKey(id) && isSealed(box.jsonPrimitive.content) }
                "close" -> has("room", "admin") && keys("room", "admin")
                else -> false
            }
        }

        private fun reply(room: Room, grant: String?): JsonObject = JsonObject(
            buildMap {
                put("version", JsonPrimitive(room.version))
                put(
                    "cards",
                    JsonObject(room.cards.mapValues { (_, card) -> JsonObject(mapOf("box" to JsonPrimitive(card.box), "at" to JsonPrimitive(card.at))) }),
                )
                if (grant != null) put("grant", JsonPrimitive(grant))
            },
        )

        private fun handle(body: JsonObject): JsonObject? {
            fun text(name: String) = body.getValue(name).jsonPrimitive.content
            fun administered(): Room {
                val room = rooms[text("room")] ?: reject(404)
                return if (room.admin == text("admin")) room else reject(403)
            }
            fun held(): Room {
                val room = rooms[text("room")] ?: reject(404)
                val card = room.cards[text("card")] ?: reject(410)
                return if (card.owner == text("owner")) room else reject(403)
            }
            when (body.action) {
                "open" -> {
                    val id = text("card")
                    if (text("room") !in rooms) {
                        val card = Card(text("owner"), text("box"), now(), null)
                        rooms[text("room")] = Room(text("admin"), linkedMapOf(id to card))
                    } else {
                        val room = administered()
                        val old = room.cards[id]
                        if (old != null && old.owner != text("owner")) reject(403)
                        if (old?.box != text("box")) {
                            room.cards[id] = Card(text("owner"), text("box"), old?.at ?: now(), null)
                            room.version++
                        }
                    }
                    val room = rooms.getValue(text("room"))
                    return reply(room, room.cards[id]?.grant)
                }
                "invite" -> {
                    val room = administered()
                    val old = invites[text("invite")]
                    val route = body["route"]?.jsonPrimitive?.content
                    if (old != null && (old.room != text("room") || (old.route == null) != (route == null))) reject(403)
                    invites[text("invite")] = Invite(text("room"), text("box"), room.epoch, route, old?.claimed)
                    return null
                }
                "revoke" -> {
                    administered()
                    invites.remove(text("invite"))
                    return null
                }
                "join" -> {
                    val id = text("card")
                    val claimant = id + text("owner")
                    val invite = invites[text("invite")] ?: reject(404)
                    if (invite.route != null && invite.claimed != null && invite.claimed != claimant) reject(410)
                    val room = rooms[invite.room] ?: reject(410)
                    val old = room.cards[id]
                    if (invite.epoch != room.epoch && old == null) reject(409)
                    if (old != null && old.owner != text("owner")) reject(403)
                    if (old == null && invite.claimed == claimant) reject(410)
                    if (old == null && room.cards.size >= 128) reject(409)
                    val grant = old?.grant ?: invite.grant
                    if (old?.box != text("box")) {
                        room.cards[id] = Card(text("owner"), text("box"), old?.at ?: now(), old?.grant)
                        room.version++
                    }
                    if (invite.route != null) {
                        routes.remove(invite.route)
                        invite.claimed = claimant
                    }
                    return reply(room, grant)
                }
                "read" -> {
                    val room = held()
                    return if (body["version"]?.jsonPrimitive?.long == room.version) null else reply(room, room.cards[text("card")]?.grant)
                }
                "write" -> {
                    val room = held()
                    val card = room.cards.getValue(text("card"))
                    if (card.box != text("box")) {
                        card.box = text("box")
                        room.version++
                    }
                    return reply(room, card.grant)
                }
                "leave" -> {
                    held().let {
                        it.cards.remove(text("card"))
                        it.version++
                    }
                    return null
                }
                "rekey" -> {
                    val room = administered()
                    if (body.getValue("version").jsonPrimitive.long != room.version) reject(409)
                    val drop = (body.getValue("drop") as JsonArray).map { it.jsonPrimitive.content }.toSet()
                    val grants = body.getValue("grants").jsonObject
                    if (room.cards.keys.any { it !in drop && it !in grants }) reject(409)
                    room.cards.keys.removeAll(drop)
                    for ((id, card) in room.cards) card.grant = grants.getValue(id).jsonPrimitive.content
                    room.version++
                    room.epoch++
                    return reply(room, null)
                }
                "close" -> {
                    if (text("room") in rooms) administered()
                    rooms.remove(text("room"))
                    return null
                }
                else -> reject(400)
            }
        }

        fun upload(phone: Phone, kind: String, bytes: ByteArray): String {
            if (!phone.isOnline) throw IOException("offline")
            if (kind == "photo") uploads.incrementAndGet()
            return "${kind}_${UUID.randomUUID()}".also { blobs[it] = bytes }
        }

        fun download(phone: Phone, id: String): ByteArray {
            if (!phone.isOnline) throw IOException("offline")
            return blobs[id] ?: throw DriveFileNotFoundException("gone")
        }

        @Synchronized
        fun losePushes(phone: Phone) {
            queue.removeAll { it.phone === phone }
        }

        /** Delivers pushes to phones that are on, until nobody has anything left to do. */
        suspend fun settle() = withTimeout(60_000) {
            while (true) {
                val next = synchronized(this@Relay) { queue.firstOrNull { it.phone.takesPushes }?.also { queue.remove(it) } }
                if (next != null) next.phone.deliver(next)
                else if (phones.any { it.isBusy }) delay(3)
                else if (synchronized(this@Relay) { queue.none { it.phone.takesPushes } }) break
            }
        }
    }

    private class Phone(val name: String, private val relay: Relay, base: Context, private val hasRooms: Boolean) {
        val uid = name.lowercase().replace(' ', '-')
        val owned: MutableMap<String, FlashGroup> = ConcurrentHashMap()
        private val context = PhoneContext(base, UUID.randomUUID().toString())
        private val keys = InMemorySecretKeyStore()
        private var scope = CoroutineScope(SupervisorJob())
        private var resident = emptySet<Job>()

        @Volatile var isOnline = true

        /** Pushes to this phone stay on their way, while it can still send. */
        @Volatile var waitsForPushes = false
        val takesPushes: Boolean get() = isOnline && !waitsForPushes
        lateinit var push: PeerPush
            private set
        var key: AgreementKeyPair = PublicKeyCryptography.generateAgreementKeyPair()
            private set
        val peer: String get() = key.publicKey.web64()

        init {
            keys.storeAgreementKeyPair(key)
            keys.storeKey("pairing.$uid", key.publicKey)
            relay.phones += this
            start()
        }

        /** Work that ends by itself. The account listener never does. */
        val isBusy: Boolean get() = scope.coroutineContext[Job]!!.children.any { it.isActive && it !in resident }

        fun preferences(name: String): SharedPreferences = context.getSharedPreferences(name, 0)

        /** Starts the app again with what it stored. */
        fun start() {
            scope.cancel()
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val transport: suspend (String, JsonObject) -> Pair<Int, String> = { _, body -> relay.room(this, body) }
            push = PeerPush(
                authState = MutableStateFlow(AuthState.SignedIn(FlashUser(uid, name, "$uid@example.com"), needsProfileSetup = false)),
                context = context,
                keyStore = keys,
                notifications = NotificationHelper(context, scope = scope, isAppInForeground = { false }),
                scope = scope,
                ownedGroup = { id -> owned[membershipGroupId(id)] },
                onInbox = {},
                driveTransport = object : PeerDriveTransport {
                    override suspend fun upload(
                        uid: String,
                        recipients: Set<String>,
                        ciphertext: ByteArray,
                        transferId: String,
                        kind: String,
                    ) = relay.upload(this@Phone, kind, ciphertext.copyOf())

                    override suspend fun download(uid: String, fileId: String, limit: Long) = relay.download(this@Phone, fileId)
                    override suspend fun delete(uid: String, fileId: String) {
                        relay.blobs.remove(fileId)
                    }

                    override suspend fun pruneExpired(uid: String, maxAgeMs: Long) = Unit
                },
                postForResponseOverride = { _, fields -> relay.push(this, fields) to "" },
                uid = { uid },
                clockMs = relay::now,
                monotonicClockMs = { System.nanoTime() / 1_000_000 + relay.skew },
                requestBudget = 100_000,
                joinRetryDelaysMs = emptyList(),
                roomTransport = transport.takeIf { hasRooms },
            )
            resident = scope.coroutineContext[Job]!!.children.toSet()
            scope.launch { push.refresh() }
        }

        var hasHandledLastPush = false
            private set

        suspend fun deliver(item: Relay.Push) {
            val result = push.receive(mapOf("route" to item.route, "box" to item.box))
            hasHandledLastPush = result.handled
            for (followUp in result.followUps) runCatching { followUp() }
            if (result.mediaPeerId != null) push.media.syncInBackground(result.mediaPeerId, result.mediaId)
            push.drainPendingFollowUps()
        }

        fun stop() = scope.cancel()

        fun turnOff() {
            isOnline = false
        }

        fun turnOn() {
            isOnline = true
            start()
        }

        suspend fun resetKeys() {
            val old = key
            key = PublicKeyCryptography.generateAgreementKeyPair()
            keys.storeAgreementKeyPair(key)
            keys.storeKey("pairing.$uid", key.publicKey)
            push.revokeAllForKeyReset(uid, listOf(old))
        }

        fun rotateKey() {
            keys.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, key.privateKey)
            keys.storeKey("legacyPairing.$uid", key.publicKey)
            keys.storeString(KeyStoreAliases.PKI_KEY_METADATA, "v2:${relay.now()}")
            key = PublicKeyCryptography.generateAgreementKeyPair()
            keys.storeAgreementKeyPair(key)
            keys.storeKey("pairing.$uid", key.publicKey)
            start()
        }

        fun own(title: String): String {
            val id = UUID.randomUUID().toString()
            owned[id] = FlashGroup(id, title, uid, isOwned = true)
            return id
        }

        suspend fun link(group: String): String = push.createPhoneLink(owned.getValue(group))
        suspend fun join(link: String) = push.joinPhoneLink(link)
        suspend fun memberships() = push.memberships().filter { it.state != State.CLOSED }
        suspend fun row(group: String) = memberships().firstOrNull { it.group == group && !it.owned }
        fun room(group: String) = push.rooms.room(uid, group, owned = group in owned)

        /** Everybody this phone sends to. */
        suspend fun members(group: String) = push.deliveryMemberships()
            .filter { it.group == group && it.state == State.MEMBER }.map { relay.nameOf(it.peer) }.toSet()

        fun forgetClosedRows() {
            val slot = "groups.$peer"
            val rows = phoneMembershipJson.decodeFromString<List<PhoneMembership>>(requireNotNull(preferences("peer_push_v1").getString(slot, null)))
            preferences("peer_push_v1").edit()
                .putString(slot, phoneMembershipJson.encodeToString(rows.filter { it.state != State.CLOSED })).commit()
        }

        /** What `CloudMessageRepository` does for the phones of a group. */
        suspend fun flash(text: String, group: String) {
            suspend fun phones() = memberships().filter { it.state == State.MEMBER && it.group == group && it.owned == (group in owned) }
            if (group in owned && phones().isEmpty()) push.rooms.freshen(uid, group, owned = true)
            val file = File(context.cacheDir, "${UUID.randomUUID()}.jpg").apply { writeText(text) }
            push.media.enqueueFile(file, 1, phones(), sent = relay.now(), sender = name, expectedUser = uid, wholeGroup = true)
        }

        /** Every flash this phone shows, so a duplicate appears twice. */
        val flashes: List<String>
            get() = MediaStoragePaths.inboxDirectory(context.filesDir, uid).listFiles().orEmpty()
                .filter { it.isFile && !it.name.startsWith(".") }.map { it.readText() }.sorted()
    }

    /** Gives each phone its own storage. */
    private class PhoneContext(base: Context, private val id: String) : ContextWrapper(base) {
        private fun directory(name: String) = File(baseContext.cacheDir, "phones/$id/$name").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = baseContext.getSharedPreferences("$id.$name", mode)
        override fun getFilesDir() = directory("files")
        override fun getCacheDir() = directory("cache")
        override fun getNoBackupFilesDir() = directory("no-backup")
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        val JsonObject.action: String get() = getValue("action").jsonPrimitive.content
    }
}
