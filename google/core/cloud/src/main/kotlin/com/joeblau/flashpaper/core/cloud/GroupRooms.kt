package com.joeblau.flashpaper.core.cloud

import android.content.Context
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
internal data class RoomKey(val epoch: Int, val value: String) {
    val bytes: ByteArray get() = RoomFormat.decodeKey(value)
}

@Serializable
internal data class RoomInbox(val epoch: Int, val route: String, val credential: String, val revoked: Boolean = false)

/** An invitation the relay holds, by the key change it was sealed for. */
@Serializable
internal data class RoomIssue(val epoch: Int, val at: Long, val standing: Boolean, val used: Boolean = false)

@Serializable
internal data class KnownCard(
    val epoch: Int,
    val flags: Int,
    val peer: String,
    val inbox: String,
    val generation: Long,
    val name: String,
) {
    constructor(card: RoomCard) : this(card.epoch, card.flags, card.peer.web64(), card.inbox, card.generation, card.name)

    val isOwner: Boolean get() = flags and RoomCard.OWNER != 0
    val isCloud: Boolean get() = flags and RoomCard.CLOUD != 0
    val isReachable: Boolean get() = inbox != RoomCard.NO_INBOX
}

@Serializable
internal data class StoredRoom(
    val user: String,
    val group: String,
    val title: String,
    /** The owner's public key when this phone opened or joined the room. Derived values depend on it. */
    val owner: String,
    val owned: Boolean,
    val room: String,
    val admin: String? = null,
    val card: String,
    val credential: String,
    val generation: Long,
    /** Newest first. Earlier keys still open cards and envelopes that were already on their way. */
    val keys: List<RoomKey>,
    val inboxes: List<RoomInbox>,
    val version: Long = 0L,
    val readAt: Long = 0L,
    /** The cards of the other phones. */
    val cards: Map<String, KnownCard> = emptyMap(),
    val ownerCard: String? = null,
    /** This phone's card as the relay has it. */
    val published: KnownCard? = null,
    /** When this phone deleted the group or left it. The relay is told until it answers. */
    val closedAt: Long? = null,
    // The rest is only used by the owner.
    /** The relay has forgotten the room, so it has to be opened again. */
    val isLost: Boolean = false,
    /** Cards that no key opens, with the time they appeared. */
    val unreadable: Map<String, Long> = emptyMap(),
    /** Removed cards by the generation that was removed. They never come back as members. */
    val dropped: Map<String, Long> = emptyMap(),
    val needsNewKey: Boolean = false,
    val issued: Map<String, RoomIssue> = emptyMap(),
    /** When members without a card were last offered the room, by generation. */
    val offers: Map<Long, Long> = emptyMap(),
) {
    val slot: String get() = slot(user, group, owner)
    val ownerKey: ByteArray get() = Base64.getUrlDecoder().decode(owner)
    val scope: RoomScope get() = RoomScope(group, ownerKey)
    val epoch: Int get() = keys.first().epoch

    fun isDropped(id: String, card: KnownCard): Boolean = dropped[id]?.let { card.generation <= it } == true

    companion object {
        fun slot(user: String, group: String, owner: String) = "$user.$group.$owner"
    }
}

@Serializable
private data class RoomReply(val version: Long, val cards: Map<String, Card>, val grant: String? = null) {
    @Serializable
    data class Card(val box: String, val at: Long)
}

/** Who sent an envelope. */
internal class RoomSender(
    /** The key that sealed the packet inside. */
    val sealer: ByteArray,
    /** The key that this phone knows the sender by, which is a newer one right after the sender changed its key. */
    val peer: ByteArray,
    /** The key of this phone that has the membership, which is an older one right after this phone changed its key. */
    val local: AgreementKeyPair,
)

/**
 * Lets the phones of a group find and reach each other without the owner's phone: see google/docs/group-rooms.md.
 * Every room request may fail. The owner's phone then confirms joins and forwards flashes as it did before rooms.
 *
 * State changes hold the lock of [push], like the memberships they belong to. Requests never do.
 */
internal class GroupRooms(
    context: Context,
    private val push: PeerPush,
    private val scope: CoroutineScope,
    private val uid: () -> String?,
    private val clockMs: () -> Long,
    private val monotonicClockMs: () -> Long,
    /** Null when this build or test has no room service. */
    private val transport: (suspend (user: String, body: JsonObject) -> Pair<Int, String>)?,
) {
    enum class Outcome { CURRENT, GONE, REMOVED, FAILED }

    enum class Joining {
        JOINED,

        /** The relay has no use for this invitation. */
        REFUSED,

        /** The same invitation may work later. */
        LATER,

        /** The relay may have accepted it, but its answer was lost. */
        UNKNOWN,
    }

    private class Address(val room: StoredRoom, val card: KnownCard, val key: ByteArray)

    private val prefs = context.getSharedPreferences("peer_rooms_v1", Context.MODE_PRIVATE)
    private var stored: MutableMap<String, StoredRoom>? = null
    private val reading = ConcurrentHashMap<String, Mutex>()
    private val keeping = ConcurrentHashMap<String, Mutex>()
    private val opening = Mutex()
    private val reads = ConcurrentHashMap<String, Int>()
    private val outcomes = ConcurrentHashMap<String, Outcome>()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val openFailedAt = ConcurrentHashMap<String, Long>()
    private val recentRequests = ArrayDeque<Long>()

    // region Requests

    private suspend fun request(user: String, action: String, vararg fields: Pair<String, JsonElement>): RoomReply? {
        val send = transport ?: throw PeerPushRejectedException(503)
        synchronized(recentRequests) {
            val now = System.nanoTime() / 1_000_000
            while (recentRequests.isNotEmpty() && now - recentRequests.first() >= PeerPush.REQUEST_WINDOW_MS) recentRequests.removeFirst()
            // Nothing in a room is worth waiting a minute for: the next refresh tries again.
            if (recentRequests.size >= PeerPush.REQUEST_BUDGET) throw PeerPushRateLimited()
            recentRequests.addLast(now)
        }
        val (status, body) = send(user, JsonObject(mapOf("action" to JsonPrimitive(action), *fields)))
        return when {
            status == 200 -> phoneMembershipJson.decodeFromString<RoomReply>(body)
            status == 204 -> null
            status == 429 -> throw PeerPushRateLimited()
            // The relay's own errors are empty. A page means that the function does not exist.
            status == 404 && body.isNotEmpty() -> throw PeerPushRejectedException(503)
            else -> throw PeerPushRejectedException(status)
        }
    }

    /** Asks again when the answer was lost. The relay treats the repetition as the same request. */
    private suspend fun persistentRequest(user: String, action: String, vararg fields: Pair<String, JsonElement>): RoomReply? {
        try {
            return request(user, action, *fields)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (limited: PeerPushRateLimited) {
            throw limited
        } catch (rejected: PeerPushRejectedException) {
            if (rejected.statusCode < 500) throw rejected
        } catch (_: Exception) {
        }
        return request(user, action, *fields)
    }

    private val String.json: JsonElement get() = JsonPrimitive(this)

    // endregion
    // region State

    private fun all(): MutableMap<String, StoredRoom> = synchronized(push) {
        stored ?: prefs.all.mapNotNull { (slot, text) ->
            runCatching { slot to phoneMembershipJson.decodeFromString<StoredRoom>(text as String) }.getOrNull()
        }.toMap(LinkedHashMap()).also { stored = it }
    }

    private fun rooms(user: String): List<StoredRoom> = synchronized(push) { all().values.filter { it.user == user } }

    private fun room(slot: String): StoredRoom? = synchronized(push) { all()[slot] }?.takeIf { it.closedAt == null }

    fun room(user: String, group: String, owned: Boolean): StoredRoom? {
        val id = membershipGroupId(group)
        return rooms(user).firstOrNull { it.closedAt == null && it.group == id && it.owned == owned }
    }

    /** The room of [group], if [peer] is in it. During a key rotation its card and its membership can name different keys. */
    fun roomWith(user: String, group: String, peer: String): StoredRoom? =
        rooms(user).firstOrNull { it.closedAt == null && it.group == group && knows(it, peer) }

    private fun save(state: StoredRoom) = synchronized(push) {
        all()[state.slot] = state
        check(prefs.edit().putString(state.slot, phoneMembershipJson.encodeToString(state)).commit())
    }

    private fun update(slot: String, change: (StoredRoom) -> StoredRoom): StoredRoom? = synchronized(push) {
        val old = all()[slot] ?: return null
        change(old).also { if (it != old) save(it) }
    }

    private fun forget(slot: String) = synchronized(push) {
        all().remove(slot)
        reads.remove(slot)
        check(prefs.edit().remove(slot).commit())
    }

    /** Forgets the room and stops deliveries to this phone's inbox. */
    private fun retire(state: StoredRoom) {
        forget(state.slot)
        revokeInboxes(state)
    }

    private fun revokeInboxes(state: StoredRoom) {
        for (inbox in state.inboxes) if (!inbox.revoked) {
            scope.launch(Dispatchers.IO) { push.revokeInbox(state.user, inbox) }
        }
    }

    fun inboxes(user: String): List<RoomInbox> = rooms(user).flatMap { it.inboxes }.filterNot { it.revoked }

    fun liveRoutes(user: String): Set<String> =
        rooms(user).filter { it.closedAt == null }.mapNotNullTo(HashSet()) { it.inboxes.firstOrNull()?.route }

    fun ownedGroups(user: String): Set<String> =
        rooms(user).filter { it.owned && it.closedAt == null }.mapTo(HashSet()) { it.group }

    /** The relay deleted the push route of a link that somebody used, and only the room says which one. */
    fun hasUnreadRoom(user: String, group: String): Boolean =
        transport != null && room(user, group, owned = true)?.let { reads[it.slot] == null } == true

    // endregion
    // region Who is here

    /** The other members of groups this phone joined, except the owner, whose membership is stored. */
    fun coMembers(user: String, memberships: List<PhoneMembership>, includesCloud: Boolean = true): List<PhoneMembership> {
        val joined = rooms(user).filter { !it.owned && it.closedAt == null && it.cards.isNotEmpty() }
        if (joined.isEmpty()) return emptyList()
        val own = push.activeIdentities(user).mapTo(HashSet()) { it.publicKey.web64() }
        return joined.flatMap { state ->
            val row = memberships.firstOrNull {
                !it.owned && !it.coMember && it.state == State.MEMBER && it.group == state.group && it.generation == state.generation
            } ?: return@flatMap emptyList()
            state.cards.filter { (id, card) ->
                card.isReachable && !card.isOwner && id != state.ownerCard && card.peer != row.peer && card.peer !in own &&
                    (includesCloud || !card.isCloud)
            }.values.distinctBy { it.peer }.map { card ->
                PhoneMembership(
                    state.group, row.title, card.peer, owned = false, PhoneMembership.CO_MEMBER_GENERATION, State.MEMBER,
                    viaLink = true, coMember = true,
                )
            }
        }
    }

    /** The key that the other members know this phone by, which is not the newest one right after a rotation. */
    fun publishedKey(user: String, peer: String): String? = rooms(user).firstNotNullOfOrNull { state ->
        state.published?.peer?.takeIf { state.cards.values.any { it.peer == peer } }
    }

    fun memberName(user: String, peer: String): String? = rooms(user).firstNotNullOfOrNull { state ->
        state.cards.values.firstOrNull { it.peer == peer }?.name?.ifBlank { null }
    }

    /** A card names its phone's newest key, which the stored membership only learns after the key rotation. */
    private fun card(state: StoredRoom, peer: String): KnownCard? {
        state.cards.values.firstOrNull { it.peer == peer && it.isReachable }?.let { return it }
        val row = push.allRows(state.user).firstOrNull { it.group == state.group && it.owned == state.owned && it.peer == peer } ?: return null
        return if (state.owned) {
            state.cards.values.firstOrNull { it.generation == row.generation && !it.isCloud && it.isReachable }
        } else {
            state.cards[state.ownerCard]?.takeIf { row.generation == state.generation && it.isReachable }
        }
    }

    private fun address(user: String, peer: String, group: String?): Address? = synchronized(push) {
        val id = group?.let(::membershipGroupId)
        rooms(user).filter { id == null || it.group == id }.firstNotNullOfOrNull { state ->
            card(state, peer)?.let { card ->
                state.keys.firstOrNull { it.epoch == card.epoch }?.let { Address(state, card, it.bytes) }
            }
        }
    }

    fun reaches(user: String, peer: String, group: String): Boolean = address(user, peer, group) != null

    /** Two members with cards send to each other themselves. */
    fun areConnected(user: String, group: String, sender: String, recipient: String): Boolean =
        room(user, group, owned = true) != null && reaches(user, sender, group) && reaches(user, recipient, group)

    // endregion
    // region Reading

    suspend fun sync(slot: String): Outcome {
        val asked = reads[slot] ?: 0
        return reading.getOrPut(slot) { Mutex() }.withLock {
            // A read that was already running may have missed what the caller is looking for.
            if ((reads[slot] ?: 0) > asked) outcomes[slot]?.let { return@withLock it }
            val state = room(slot) ?: return@withLock Outcome.GONE
            read(state).also {
                outcomes[slot] = it
                if (it == Outcome.FAILED) failedAt[slot] = monotonicClockMs() else failedAt.remove(slot)
            }
        }
    }

    /** Looks for people who joined since the last read, without holding a sender up for long. Null without a room. */
    suspend fun freshen(user: String, group: String, owned: Boolean): Outcome? {
        if (transport == null) return null
        val slot = room(user, group, owned)?.slot ?: return null
        val outcome = withTimeoutOrNull(PATIENCE_MS) { sync(slot) } ?: Outcome.FAILED
        if (outcome == Outcome.CURRENT && needsUpkeep(slot) || outcome == Outcome.GONE && owned) {
            scope.launch(Dispatchers.IO) { keepUp(slot) }
        }
        return outcome
    }

    /** True right after a failed read, so a queue of waiting envelopes does not try the relay once for each. */
    private fun failedRecently(slot: String): Boolean =
        failedAt[slot]?.let { WallClock.elapsed(it, monotonicClockMs()) < FAILURE_PAUSE_MS } == true

    private suspend fun read(state: StoredRoom): Outcome {
        val fields = buildList {
            add("room" to state.room.json)
            add("card" to state.card.json)
            add("owner" to state.credential.json)
            if (state.version > 0) add("version" to JsonPrimitive(state.version))
        }
        if (state.isLost) return Outcome.GONE
        return try {
            val reply = request(state.user, "read", *fields.toTypedArray())
            wasRead(state.slot)
            if (reply == null) update(state.slot) { it.copy(readAt = clockMs()) } else absorb(state.slot, reply)
            Outcome.CURRENT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: PeerPushRejectedException) {
            when (rejected.statusCode) {
                404 -> {
                    lost(state)
                    Outcome.GONE
                }
                410 -> removed(state)
                else -> Outcome.FAILED
            }
        } catch (_: Exception) {
            Outcome.FAILED
        }
    }

    private fun wasRead(slot: String) {
        reads.merge(slot, 1, Int::plus)
        outcomes[slot] = Outcome.CURRENT
    }

    /** The owner's phone carries the group until the room is open again and it has offered it to everybody. */
    private fun lost(state: StoredRoom) {
        if (!state.owned) return retire(state)
        update(state.slot) {
            it.copy(version = 0, cards = emptyMap(), unreadable = emptyMap(), issued = emptyMap(), offers = emptyMap(),
                published = null, isLost = true)
        }
    }

    private fun removed(state: StoredRoom): Outcome {
        if (state.owned) {
            lost(state)
            return Outcome.GONE
        }
        retire(state)
        // After so long without a read, the room itself expired and the owner opened a new one without this phone in it.
        if (WallClock.elapsed(state.readAt, clockMs()) > ROOM_LIFETIME_MS - DAY_MS) return Outcome.GONE
        push.removedFromRoom(state.user, state.group, state.generation)
        return Outcome.REMOVED
    }

    private fun absorb(slot: String, reply: RoomReply): Unit = synchronized(push) {
        val old = all()[slot] ?: return
        if (reply.version < old.version) return
        val grant = reply.grant?.let { openGrant(old, it) }?.takeIf { it.room == old.room && it.epoch > old.epoch }
        val current = if (grant == null) old else changeKey(old, grant)
        val cards = LinkedHashMap<String, KnownCard>()
        val unreadable = LinkedHashMap<String, Long>()
        for ((id, sealed) in reply.cards) {
            if (id == old.card) continue
            val card = openCard(current, id, sealed.box) ?: old.cards[id]
            if (card != null) cards[id] = card else unreadable[id] = sealed.at
        }
        val usedEpochs = cards.values.mapTo(HashSet()) { it.epoch }
        val state = current.copy(
            version = reply.version,
            readAt = clockMs(),
            cards = cards,
            unreadable = if (old.owned) unreadable else emptyMap(),
            keys = current.keys.filterIndexed { index, key -> index < 2 || key.epoch in usedEpochs },
            ownerCard = old.ownerCard ?: cards.entries.firstOrNull { it.value.isOwner && it.value.peer == old.owner }?.key,
        )
        save(if (old.owned) settle(old, state) else state)
    }

    private fun openCard(state: StoredRoom, id: String, box: String): KnownCard? {
        fun open(key: ByteArray) = runCatching { KnownCard(RoomCard.open(box, id, key)) }.getOrNull()
        state.keys.firstNotNullOfOrNull { open(it.bytes) }?.let { return it }
        if (!state.owned) return null
        // A phone that is still joining only knows its invitation.
        val secrets = state.keys.flatMap { key -> push.activeIdentities(state.user).map { state.scope.standing(it, key.epoch) } } +
            push.links(state.user, state.group).map { it.link.bytes }
        return secrets.firstNotNullOfOrNull { open(RoomInvitation(it).grantKey) }
    }

    private fun openGrant(state: StoredRoom, box: String): RoomGrant? {
        val identities = push.activeIdentities(state.user)
        if (state.owned) {
            return identities.firstNotNullOfOrNull { runCatching { RoomGrant.open(box, state.scope.selfKey(it)) }.getOrNull() }
        }
        val rows = push.allRows(state.user).filter { !it.owned && it.group == state.group && it.generation == state.generation }
        val owners = (rows.map { it.peer } + state.owner + listOfNotNull(state.cards[state.ownerCard]?.peer)).distinct()
        return identities.firstNotNullOfOrNull { key ->
            owners.firstNotNullOfOrNull { openPairwiseGrant(key, Base64.getUrlDecoder().decode(it), box) }
        }
    }

    private fun openPairwiseGrant(key: AgreementKeyPair, owner: ByteArray, box: String): RoomGrant? =
        runCatching { RoomGrant.decode(PeerChannel(key, owner).decrypt(box)) }.getOrNull()

    private fun changeKey(state: StoredRoom, grant: RoomGrant): StoredRoom {
        val key = push.local(state.user) ?: return state
        return state.copy(
            keys = listOf(RoomKey(grant.epoch, grant.key.web64())) + state.keys,
            inboxes = listOf(inbox(state.scope, key, grant.epoch)) + state.inboxes.take(1),
        )
    }

    private fun inbox(scope: RoomScope, key: AgreementKeyPair, epoch: Int) =
        RoomInbox(epoch, scope.inbox(key, epoch), scope.inboxCredential(key, epoch))

    /** The owner's memberships follow the cards: a new card is a new member, and a missing one has left. */
    private fun settle(old: StoredRoom, read: StoredRoom): StoredRoom {
        var state = read
        for ((id, card) in read.cards) {
            if (card.isCloud) continue
            val removed = state.dropped[id]
            if (removed != null && card.generation <= removed) continue
            state = if (push.admit(state, card.peer, card.generation)) {
                state.copy(dropped = state.dropped - id)
            } else {
                state.copy(dropped = state.dropped + (id to card.generation))
            }
        }
        for ((id, card) in old.cards) {
            if (id in read.cards) continue
            state = state.copy(needsNewKey = true)
            if (!card.isCloud) push.leftRoom(state.user, state.group, card.peer, card.generation)
        }
        return state
    }

    // endregion
    // region Joining

    suspend fun join(
        user: String,
        key: AgreementKeyPair,
        secret: ByteArray,
        group: String,
        title: String,
        owner: ByteArray,
        generation: Long,
    ): Joining {
        if (transport == null) return Joining.REFUSED
        // Leaving and joining again use the same card, so an earlier leave must not remove the new one.
        return keeping.getOrPut(StoredRoom.slot(user, group, owner.web64())) { Mutex() }.withLock {
            joinLocked(user, key, secret, group, title, owner, generation)
        }
    }

    private suspend fun joinLocked(
        user: String,
        key: AgreementKeyPair,
        secret: ByteArray,
        group: String,
        title: String,
        owner: ByteArray,
        generation: Long,
    ): Joining {
        val scope = RoomScope(group, owner)
        val invitation = RoomInvitation(secret)
        val card = scope.card(key)
        val credential = scope.cardCredential(key)
        val request = RoomCard(0, 0, key.publicKey, RoomCard.NO_INBOX, generation, push.senderName(user))
        val reply = try {
            persistentRequest(
                user, "join", "invite" to invitation.id.json, "card" to card.json, "owner" to credential.json,
                "box" to request.seal(card, invitation.grantKey).json,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: PeerPushRateLimited) {
            return Joining.LATER
        } catch (rejected: PeerPushRejectedException) {
            return when {
                rejected.statusCode >= 500 -> Joining.UNKNOWN
                rejected.statusCode == 409 -> Joining.LATER
                else -> Joining.REFUSED
            }
        } catch (_: Exception) {
            return Joining.UNKNOWN
        }
        val sealed = reply?.grant ?: return Joining.REFUSED
        val grant = runCatching { RoomGrant.open(sealed, invitation.grantKey) }.getOrNull()
            ?: openPairwiseGrant(key, owner, sealed) ?: return Joining.REFUSED
        synchronized(push) {
            if (uid() != user) return Joining.UNKNOWN
            val state = StoredRoom(
                user = user, group = group, title = title, owner = owner.web64(), owned = false, room = grant.room, card = card,
                credential = credential, generation = generation, keys = listOf(RoomKey(grant.epoch, grant.key.web64())),
                inboxes = listOf(inbox(scope, key, grant.epoch)),
            )
            save(state)
            absorb(state.slot, reply)
            wasRead(state.slot)
        }
        return Joining.JOINED
    }

    /** Makes this phone reachable, then tells the others to look. */
    suspend fun greet(slot: String): Boolean {
        val state = room(slot) ?: return true
        publish(slot)
        val row = push.allRows(state.user).firstOrNull {
            !it.owned && it.group == state.group && it.generation == state.generation && it.state == State.MEMBER
        } ?: return true
        try {
            push.sendSignal(state.user, row, GroupSignal.Action.JOIN)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The owner's phone finds the card the next time it reads the room.
        }
        tell(slot, RoomHello.JOINED, except = row.peer)
        return true
    }

    private suspend fun tell(slot: String, kind: Int, except: String? = null) {
        val state = room(slot) ?: return
        val others = state.cards.filter { (id, card) -> card.isReachable && !state.isDropped(id, card) && card.peer != except }.values
        for (some in others.chunked(PARALLEL_SENDS)) coroutineScope {
            for (card in some) launch {
                try {
                    push.sendSilentControl(state.user, card.peer, RoomHello(kind, state.group, clockMs()).encode(), state.group)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // It reads the room before it sends, or when it hears from a key it does not know.
                }
            }
        }
    }

    /** An owner that had members before rooms existed sends them the room. False to try the same offer again. */
    suspend fun accept(user: String, offer: RoomOffer): Boolean {
        val (key, row) = push.membership(user, offer.group, offer.generation) ?: return true
        room(user, offer.group, owned = false)?.let { known ->
            when (sync(known.slot)) {
                Outcome.CURRENT, Outcome.REMOVED -> return true
                Outcome.FAILED -> return false
                Outcome.GONE -> Unit
            }
        }
        val owner = Base64.getUrlDecoder().decode(row.peer)
        return when (join(user, key, offer.standing, offer.group, row.title, owner, offer.generation)) {
            Joining.JOINED -> {
                val slot = StoredRoom.slot(user, offer.group, row.peer)
                if (push.membership(user, offer.group, offer.generation) == null) endOrphans(user)
                greet(slot)
            }
            Joining.REFUSED -> true
            Joining.LATER, Joining.UNKNOWN -> false
        }
    }

    // endregion
    // region Leaving

    /** The membership was closed on this phone, whichever way it ended. Call [catchUp] once its last packet is sent. */
    fun ended(user: String, row: PhoneMembership): Unit = synchronized(push) {
        val state = room(user, row.group, row.owned) ?: return
        if (row.owned) {
            val removed = state.cards.filter { (_, card) ->
                !card.isCloud && card.generation <= row.generation && (card.peer == row.peer || card.generation == row.generation)
            }
            update(state.slot) { it.copy(dropped = it.dropped + removed.mapValues { (_, card) -> card.generation }) }
        } else if (row.generation == state.generation) {
            update(state.slot) { it.copy(closedAt = clockMs()) }
        }
    }

    fun groupDeleted(user: String, group: String) {
        val state = room(user, group, owned = true) ?: return
        update(state.slot) { it.copy(closedAt = clockMs()) }
        catchUp(user)
    }

    /** A key reset ends every membership, so the rooms go with it. */
    fun reset(user: String, identities: Set<String>) = synchronized(push) {
        for (state in rooms(user)) {
            if (state.closedAt == null && (state.owner in identities || state.published?.peer in identities)) {
                update(state.slot) { it.copy(closedAt = clockMs()) }
            }
        }
    }

    /** Joined rooms whose membership is no longer there. */
    private fun endOrphans(user: String) = synchronized(push) {
        val rows = push.allRows(user)
        for (state in rooms(user)) {
            if (state.owned || state.closedAt != null) continue
            if (rows.none { !it.owned && it.group == state.group && it.generation == state.generation && it.state != State.CLOSED }) {
                update(state.slot) { it.copy(closedAt = clockMs()) }
            }
        }
    }

    /** Tells the relay about ended memberships in the background. */
    fun catchUp(user: String) {
        if (transport == null || rooms(user).isEmpty()) return
        scope.launch(Dispatchers.IO) { tidy(user) }
    }

    suspend fun tidy(user: String) {
        finishClosing()
        for (state in rooms(user)) if (needsUpkeep(state.slot)) keepUp(state.slot)
    }

    suspend fun finishClosing() {
        if (transport == null) return
        for (slot in synchronized(push) { all().values.filter { it.closedAt != null }.map { it.slot } }) {
            keeping.getOrPut(slot) { Mutex() }.withLock { finishClosing(slot) }
        }
    }

    private suspend fun finishClosing(slot: String) {
        val state = synchronized(push) { all()[slot] } ?: return
        val isExpired = WallClock.elapsed(state.closedAt ?: return, clockMs()) > CLOSING_RETRY_MS
        try {
            if (isExpired) {
                // The relay forgets the room by itself.
            } else if (state.owned) {
                persistentRequest(state.user, "close", "room" to state.room.json, "admin" to state.admin.orEmpty().json)
            } else {
                persistentRequest(
                    state.user, "leave", "room" to state.room.json, "card" to state.card.json, "owner" to state.credential.json,
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: PeerPushRejectedException) {
            if (rejected.statusCode !in setOf(403, 404, 410)) return
        } catch (_: Exception) {
            return
        }
        retire(state)
    }

    // endregion
    // region Sending

    /** Sends a pairwise box to the peer's inbox. False when no room reaches this peer. */
    suspend fun send(
        user: String,
        key: AgreementKeyPair,
        peer: String,
        group: String?,
        action: String,
        box: String,
        mayRead: Boolean,
    ): Boolean {
        for (isRetry in listOf(false, true)) {
            val address = address(user, peer, group) ?: return false
            val envelope = runCatching { RoomEnvelope(key.publicKey, box).seal(address.card.inbox, address.key) }.getOrNull() ?: return false
            try {
                push.postBox(user, action, address.card.inbox, envelope)
                return true
            } catch (rejected: PeerPushRejectedException) {
                if (rejected.statusCode != 404) throw rejected
                // The phone may have moved to a new inbox after a key change.
                if (isRetry || !mayRead || sync(address.room.slot) != Outcome.CURRENT) return false
                if (address(user, peer, group)?.card?.inbox == address.card.inbox) return false
            }
        }
        return false
    }

    // endregion
    // region Receiving

    /** Null when the route is not one of this phone's inboxes. Runs under the lock of [push]. */
    fun receive(user: String, route: String, box: String, isLastTry: Boolean): PeerPushReceiveResult? {
        val state = rooms(user).firstOrNull { it.closedAt == null && it.inboxes.any { inbox -> inbox.route == route } } ?: return null
        val envelope = state.keys.firstNotNullOfOrNull { runCatching { RoomEnvelope.open(box, route, it.bytes) }.getOrNull() }
            ?: return PeerPushReceiveResult()
        val sender = knownKey(state, envelope.sender)
            ?: return if (isLastTry) PeerPushReceiveResult() else push.holdEnvelope(user, state.slot, route, box)
        for (key in push.activeIdentities(user)) {
            val channel = runCatching { PeerChannel(key, envelope.sender) }.getOrNull() ?: continue
            if (runCatching { channel.decrypt(envelope.box) }.isFailure) continue
            val local = push.membershipKey(state, sender.web64()) ?: key
            return push.receivePairwise(channel.incoming, envelope.box, RoomSender(envelope.sender, sender, local))
        }
        return PeerPushReceiveResult()
    }

    /**
     * The key that this phone knows the sender by. After a key change the sender uses its old key until it hears back,
     * while this phone's membership may already name the new one.
     */
    private fun knownKey(state: StoredRoom, sender: ByteArray): ByteArray? =
        listOfNotNull(push.successor(state.user, sender), sender).firstOrNull { knows(state, it.web64()) }

    private fun knows(state: StoredRoom, sender: String): Boolean =
        push.allRows(state.user).any {
            it.group == state.group && it.owned == state.owned && it.peer == sender && it.state == State.MEMBER
        } || state.cards.any { (id, card) -> card.peer == sender && card.isReachable && !state.isDropped(id, card) }

    /**
     * Reads the room for an envelope from an unknown key and handles it if its sender is there now.
     * False to keep it, when the room cannot be read.
     */
    suspend fun retry(user: String, slot: String, route: String, box: String): Boolean {
        val state = room(slot) ?: return true
        val isKnown = runCatching {
            state.keys.firstNotNullOf { runCatching { RoomEnvelope.open(box, route, it.bytes) }.getOrNull() }
        }.getOrNull()?.let { knownKey(state, it.sender) != null } ?: return true
        if (!isKnown) {
            if (failedRecently(slot)) return false
            when (sync(slot)) {
                Outcome.FAILED -> return false
                Outcome.REMOVED -> return true
                Outcome.CURRENT, Outcome.GONE -> Unit
            }
        }
        push.receiveHeld(user, route, box)
        if (needsUpkeep(slot)) keepUp(slot)
        return true
    }

    // endregion
    // region Upkeep

    suspend fun refresh(user: String) {
        if (transport == null) return
        endOrphans(user)
        finishClosing()
        for ((group, title) in push.groupsWithPhones(user)) {
            val pausedSince = openFailedAt[group]
            if (pausedSince != null && WallClock.elapsed(pausedSince, monotonicClockMs()) < OPEN_PAUSE_MS) continue
            attempt { ensure(user, group, title) }
        }
        for (state in rooms(user)) {
            if (state.closedAt != null) continue
            val isRecent = reads[state.slot] != null && WallClock.elapsed(state.readAt, clockMs()) < READ_INTERVAL_MS
            // A relay that does not answer keeps the remaining rooms waiting too.
            if (!isRecent && sync(state.slot) == Outcome.FAILED) return
            keepUp(state.slot)
        }
    }

    private suspend fun attempt(work: suspend () -> Unit) {
        try {
            work()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            FirebaseRuntime.safeLogWarn("GroupRooms", "Group room request deferred")
        }
    }

    /** Reads the room and does whatever is left to do in it. False when the relay did not answer. */
    suspend fun revisit(slot: String): Boolean {
        if (room(slot) == null) return true
        if (failedRecently(slot) || sync(slot) == Outcome.FAILED) return false
        keepUp(slot)
        return true
    }

    private fun needsUpkeep(slot: String): Boolean = synchronized(push) {
        val state = room(slot) ?: return false
        val key = push.local(state.user) ?: return false
        state.isLost || state.published != content(state, key) || state.owned && (
            state.needsNewKey || state.cards.any { (id, card) -> state.isDropped(id, card) } ||
                state.issued.values.any { it.used } || uninvited(state).isNotEmpty()
            )
    }

    suspend fun keepUp(slot: String) = keeping.getOrPut(slot) { Mutex() }.withLock {
        attempt {
            val state = room(slot) ?: return@attempt
            if (state.isLost) reopen(state)
            // Nobody should keep sending to the old key until their next look at the room.
            if (publish(slot)) tell(slot, RoomHello.CHANGED)
            if (!state.owned) return@attempt
            val changed = changeKeyIfNeeded(slot)
            if (changed) publish(slot)
            issueInvitations(slot)
            if (changed) tell(slot, RoomHello.CHANGED)
            offerRoom(slot)
        }
    }

    private suspend fun ensure(user: String, group: String, title: String): StoredRoom {
        room(user, group, owned = true)?.let { known ->
            return requireNotNull(update(known.slot) { it.copy(title = title) })
        }
        return opening.withLock {
            room(user, group, owned = true)?.let { return@withLock it }
            try {
                val key = requireNotNull(push.local(user))
                val scope = RoomScope(group, key.publicKey)
                open(
                    StoredRoom(
                        user = user, group = group, title = title, owner = key.publicKey.web64(), owned = true, room = scope.room(key),
                        admin = scope.admin(key), card = scope.card(key), credential = scope.cardCredential(key),
                        generation = OWNER_GENERATION, keys = listOf(RoomKey(0, scope.key(key, 0).web64())),
                        inboxes = listOf(inbox(scope, key, 0)),
                    ),
                ).also { openFailedAt.remove(group) }
            } catch (error: Exception) {
                if (error !is CancellationException) openFailedAt[group] = monotonicClockMs()
                throw error
            }
        }
    }

    /**
     * The relay counts the key changes of a new room from zero, but this one must not start with a key or a standing
     * secret that removed phones know. Changing the key at once also leaves the owner's own grant with the relay.
     */
    private suspend fun reopen(state: StoredRoom) {
        val key = requireNotNull(push.local(state.user))
        val epoch = state.epoch + 1
        open(
            state.copy(
                keys = listOf(RoomKey(epoch, state.scope.key(key, epoch).web64())), isLost = false, needsNewKey = true,
                inboxes = listOf(inbox(state.scope, key, epoch)) + state.inboxes.take(1),
            ),
        )
    }

    private suspend fun open(state: StoredRoom): StoredRoom {
        val key = requireNotNull(push.local(state.user))
        val inbox = state.inboxes.first()
        check(push.registerInbox(state.user, inbox) { true })
        val content = content(state, key)
        val reply = requireNotNull(
            persistentRequest(
                state.user, "open", "room" to state.room.json, "admin" to state.admin.orEmpty().json, "card" to state.card.json,
                "owner" to state.credential.json, "box" to seal(state, content),
            ),
        )
        synchronized(push) {
            check(uid() == state.user)
            save(state.copy(published = content))
            // After a reinstall the room already exists, possibly with a newer key.
            absorb(state.slot, reply)
            wasRead(state.slot)
        }
        return requireNotNull(room(state.slot))
    }

    private fun content(state: StoredRoom, key: AgreementKeyPair) = KnownCard(
        state.epoch, if (state.owned) RoomCard.OWNER else 0, key.publicKey.web64(), state.inboxes.first().route, state.generation,
        push.senderName(state.user),
    )

    private fun seal(state: StoredRoom, content: KnownCard): JsonElement = RoomCard(
        content.epoch, content.flags, Base64.getUrlDecoder().decode(content.peer), content.inbox, content.generation, content.name,
    ).seal(state.card, state.keys.first().bytes).json

    /** Registers the inbox, then writes the card that points to it. True when the card has a new identity key. */
    private suspend fun publish(slot: String): Boolean {
        val state = room(slot) ?: return false
        val key = requireNotNull(push.local(state.user))
        val inbox = state.inboxes.first()
        check(push.registerInbox(state.user, inbox) { room(slot)?.inboxes?.firstOrNull()?.route == inbox.route })
        val content = content(state, key)
        if (content != state.published) {
            val reply = try {
                request(
                    state.user, "write", "room" to state.room.json, "card" to state.card.json, "owner" to state.credential.json,
                    "box" to seal(state, content),
                )
            } catch (rejected: PeerPushRejectedException) {
                // The room is gone or this phone was removed. Reading it settles which.
                if (rejected.statusCode == 404 || rejected.statusCode == 410) sync(slot)
                throw rejected
            }
            update(slot) { it.copy(published = content) }
            reply?.let { absorb(slot, it) }
        }
        for (old in state.inboxes.drop(1)) {
            if (old.revoked) continue
            push.revokeInbox(state.user, old)
            update(slot) { latest ->
                latest.copy(inboxes = latest.inboxes.map { if (it.route == old.route) it.copy(revoked = true) else it })
            }
        }
        return state.published != null && state.published.peer != content.peer
    }

    /** Drops removed phones and gives everybody else a key that those phones do not have. */
    private suspend fun changeKeyIfNeeded(slot: String): Boolean {
        repeat(KEY_CHANGE_TRIES) {
            val state = room(slot) ?: return false
            val key = requireNotNull(push.local(state.user))
            val gone = state.cards.filter { (id, card) -> state.isDropped(id, card) }.keys
            if (!state.needsNewKey && gone.isEmpty()) return false
            // Somebody is in the middle of joining. Wait for a card that can be given the new key.
            if (state.unreadable.values.any { WallClock.elapsed(it, clockMs()) < DAY_MS }) return false
            val epoch = state.epoch + 1
            val grant = RoomGrant(state.room, epoch, state.scope.key(key, epoch))
            val grants = buildMap {
                put(state.card, grant.seal(state.scope.selfKey(key)).json)
                for ((id, card) in state.cards) {
                    if (id !in gone) put(id, push.grantChannel(state, card).sealBytes(grant.encode()).json)
                }
            }
            val drop = JsonArray((gone + state.unreadable.keys).map { it.json })
            try {
                val reply = requireNotNull(
                    request(
                        state.user, "rekey", "room" to state.room.json, "admin" to state.admin.orEmpty().json,
                        "version" to JsonPrimitive(state.version), "drop" to drop, "grants" to JsonObject(grants),
                    ),
                )
                synchronized(push) {
                    update(slot) { latest ->
                        changeKey(latest, grant).copy(
                            needsNewKey = false,
                            cards = latest.cards - gone,
                            dropped = latest.dropped.filter { (id, generation) -> id !in gone || generation != state.dropped[id] },
                        )
                    }
                    absorb(slot, reply)
                }
                return true
            } catch (rejected: PeerPushRejectedException) {
                // Somebody joined or left since the last read.
                if (rejected.statusCode != 409) throw rejected
                if (sync(slot) != Outcome.CURRENT) return false
            }
        }
        return false
    }

    /** Members who got in through the older request, or before this phone had rooms. */
    private fun uninvited(state: StoredRoom): List<PhoneMembership> = push.allRows(state.user).filter { row ->
        row.owned && row.group == state.group && row.state == State.MEMBER &&
            state.cards.values.none { it.peer == row.peer || it.generation == row.generation } &&
            WallClock.isDue(state.offers[row.generation] ?: 0L, clockMs(), DAY_MS)
    }

    private suspend fun issue(slot: String, secret: ByteArray, route: String?): String {
        val state = requireNotNull(room(slot))
        val invitation = RoomInvitation(secret)
        val issued = state.issued[invitation.id]
        // The relay forgets a standing invitation that nobody renews.
        val isCurrent = issued != null && issued.epoch == state.epoch &&
            (route != null || WallClock.elapsed(issued.at, clockMs()) < STANDING_RENEWAL_MS)
        if (isCurrent) return invitation.id
        val grant = RoomGrant(state.room, state.epoch, state.keys.first().bytes)
        val fields = buildList {
            add("room" to state.room.json)
            add("admin" to state.admin.orEmpty().json)
            add("invite" to invitation.id.json)
            add("box" to grant.seal(invitation.grantKey).json)
            if (route != null) add("route" to route.json)
        }
        persistentRequest(state.user, "invite", *fields.toTypedArray())
        update(slot) {
            it.copy(issued = it.issued + (invitation.id to RoomIssue(state.epoch, clockMs(), standing = route == null)))
        }
        return invitation.id
    }

    private suspend fun issueInvitations(slot: String) {
        val state = room(slot) ?: return
        val key = requireNotNull(push.local(state.user))
        val links = push.links(state.user, state.group)
        for (stored in links) {
            if (state.issued[RoomInvitation(stored.link.bytes).id]?.used != true) issue(slot, stored.link.bytes, stored.link.route)
        }
        val standing = if (uninvited(state).isEmpty()) null else issue(slot, state.scope.standing(key, state.epoch), route = null)
        // People who were removed know the previous standing secret, and a used link must not admit a second phone.
        val open = links.mapTo(HashSet()) { RoomInvitation(it.link.bytes).id }
        for ((id, issue) in room(slot)?.issued.orEmpty()) {
            val isOver = issue.used || if (issue.standing) issue.epoch != state.epoch && id != standing else id !in open
            if (!isOver) continue
            if (issue.used || issue.standing) {
                request(state.user, "revoke", "room" to state.room.json, "admin" to state.admin.orEmpty().json, "invite" to id.json)
            }
            update(slot) { it.copy(issued = it.issued - id) }
        }
    }

    private suspend fun offerRoom(slot: String) {
        val state = room(slot) ?: return
        // What they sent is still waiting to be forwarded, which stops as soon as they have a card.
        if (push.media.isForwarding(state.user, state.group)) return
        val secret = state.scope.standing(requireNotNull(push.local(state.user)), state.epoch)
        if (state.issued[RoomInvitation(secret).id]?.epoch != state.epoch) return
        for (row in uninvited(state)) {
            try {
                push.sendSilentControl(state.user, row.peer, RoomOffer(state.group, row.generation, secret, clockMs()).encode(), state.group)
                update(slot) { it.copy(offers = it.offers + (row.generation to clockMs())) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (limited: PeerPushRateLimited) {
                throw limited
            } catch (_: Exception) {
                // Its phone is unreachable. The next refresh offers it again.
            }
        }
    }

    // endregion
    // region Links

    /** Makes a new link usable while this phone is off. Without a room the link still works the older way. */
    suspend fun prepare(user: String, link: PhoneGroupLink) {
        if (transport == null) return
        withTimeoutOrNull(PATIENCE_MS) {
            attempt {
                val state = ensure(user, link.offer.group, link.offer.title)
                if (state.isLost) keepUp(state.slot)
                issue(state.slot, link.bytes, link.route)
            }
            Unit
        } ?: scope.launch(Dispatchers.IO) { refresh(user) }
    }

    /** The older request used this link, so nobody may use it through the room any more. */
    fun linkUsed(user: String, link: PhoneGroupLink): String? = synchronized(push) {
        val state = room(user, link.offer.group, owned = true) ?: return null
        val id = RoomInvitation(link.bytes).id
        update(state.slot) { latest ->
            val issue = latest.issued[id] ?: RoomIssue(latest.epoch, clockMs(), standing = false)
            latest.copy(issued = latest.issued + (id to issue.copy(used = true)))
        }
        state.slot
    }

    // endregion

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val ROOM_LIFETIME_MS = 60 * DAY_MS
        private const val STANDING_RENEWAL_MS = 14 * DAY_MS
        private const val CLOSING_RETRY_MS = 30 * DAY_MS

        /** How long a sender or a new link waits for the room before going on without it. */
        internal const val PATIENCE_MS = 5_000L
        private const val READ_INTERVAL_MS = 30_000L
        private const val FAILURE_PAUSE_MS = 5_000L
        private const val OPEN_PAUSE_MS = 300_000L
        private const val KEY_CHANGE_TRIES = 3
        private const val PARALLEL_SENDS = 8

        /** The owner's card has no edge of its own, but every card carries a valid generation. */
        private const val OWNER_GENERATION = 1L
    }
}
