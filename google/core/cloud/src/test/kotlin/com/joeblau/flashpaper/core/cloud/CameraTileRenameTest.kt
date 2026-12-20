package com.joeblau.flashpaper.core.cloud

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.crypto.AgreementKeyPair
import com.joeblau.flashpaper.core.crypto.InMemorySecretKeyStore
import com.joeblau.flashpaper.core.crypto.PublicKeyCryptography
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.PhoneMembership
import com.joeblau.flashpaper.core.model.PhoneMembership.State
import com.joeblau.flashpaper.core.model.SensorSetting
import com.joeblau.flashpaper.core.sensors.GroupCapturePreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Base64
import java.util.UUID

/** #85 C0123: saved camera state follows a phone tile when the remote peer's key rotates. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraTileRenameTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.getSharedPreferences("peer_push_v1", 0)
    private val pairs get() = app.getSharedPreferences("paired_phones", 0)

    @Before @After
    fun clearState() {
        pairs.edit().clear().commit()
        prefs.edit().clear().commit()
    }

    private class Fixture(
        val scope: CoroutineScope,
        val local: AgreementKeyPair,
        val push: PeerPush,
        val groups: CloudGroupRepository,
        val sensors: GroupCapturePreferencesStore,
        val uid: String,
    )

    private suspend fun fixture(): Fixture {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val auth = GoogleAuthRepository(dataStore = dataStore(scope), scope = scope)
        val uid = auth.signInDemoOffline().getOrThrow().uid
        val local = PublicKeyCryptography.generateAgreementKeyPair()
        val keys = InMemorySecretKeyStore().apply {
            storeAgreementKeyPair(local)
            storeKey("pairing.$uid", local.publicKey)
        }
        val push = PeerPush(
            MutableStateFlow(AuthState.SignedOut), app, keys, NotificationHelper(app, isAppInForeground = { true }),
            CoroutineScope(SupervisorJob()).apply { cancel() }, ownedGroup = { null }, onInbox = {}, uid = { uid },
            postForResponseOverride = { _, _ -> 204 to "" },
        )
        val groups = CloudGroupRepository(
            dataStore = dataStore(scope), rootDir = tempFolder.newFolder(), authRepository = auth,
            peerPush = push, scope = scope,
        )
        val sensors = GroupCapturePreferencesStore(dataStore(scope))
        wireCameraTileRenames(push, sensors, groups)
        return Fixture(scope, local, push, groups, sensors, uid)
    }

    private fun dataStore(scope: CoroutineScope) = PreferenceDataStoreFactory.create(scope = scope) {
        File(tempFolder.root, "prefs_${UUID.randomUUID()}.preferences_pb")
    }

    private fun pairAndStore(local: AgreementKeyPair, peer: ByteArray, vararg rows: PhoneMembership) {
        val enc = Base64.getEncoder()
        pairs.edit().putBoolean(enc.encodeToString(local.publicKey) + "." + enc.encodeToString(peer), true).commit()
        prefs.edit().putString("groups." + local.publicKey.web64(), phoneMembershipJson.encodeToString(rows.toList()))
            .commit()
    }

    private fun member(group: String, peer: ByteArray, title: String = "Crew") =
        PhoneMembership(group, title, peer.web64(), false, System.currentTimeMillis(), State.MEMBER)

    private suspend fun Fixture.phoneTile(group: String): FlashGroup? =
        groups.cameraGroups.first().singleOrNull { it.id.endsWith(".$group") }

    @Test fun phoneTileIdIsTheSensorPreferenceKeyAndTheRenameKey() = runBlocking {
        val f = fixture()
        try {
            val oldPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
            val newPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
            val row = member(UUID.randomUUID().toString(), oldPeer)
            pairAndStore(f.local, oldPeer, row)

            val tile = requireNotNull(f.phoneTile(row.group))
            // The camera grid writes sensor choices under the tile id, so it must be the row's cameraId.
            assertEquals(row.cameraId, tile.id)
            val renames = phoneTileRenames(listOf(row), oldPeer.web64(), newPeer.web64())
            assertEquals(mapOf(tile.id to row.copy(peer = newPeer.web64()).cameraId), renames)
            // Owned rows use the bare group id, which no peer rotation changes.
            val owned = row.copy(owned = true)
            assertEquals(owned.group, owned.cameraId)
            assertTrue(phoneTileRenames(listOf(owned), oldPeer.web64(), newPeer.web64()).isEmpty())
        } finally {
            f.scope.cancel()
        }
    }

    @Test fun remotePeerRotationMovesSensorChoicesAndGroupOrderToTheNewTileId() = runBlocking {
        val f = fixture()
        try {
            val oldPair = PublicKeyCryptography.generateAgreementKeyPair()
            val newPair = PublicKeyCryptography.generateAgreementKeyPair()
            val oldPeer = oldPair.publicKey
            val newPeer = newPair.publicKey
            val crew = member(UUID.randomUUID().toString(), oldPeer, "Crew")
            val club = member(UUID.randomUUID().toString(), oldPeer, "Club")
            pairAndStore(f.local, oldPeer, crew, club)
            val oldCrew = requireNotNull(f.phoneTile(crew.group)).id
            val oldClub = requireNotNull(f.phoneTile(club.group)).id
            val newClub = club.copy(peer = newPeer.web64()).cameraId
            f.sensors.setEnabled(f.uid, oldCrew, SensorSetting.MOTION, true)
            f.sensors.setEnabled(f.uid, oldCrew, SensorSetting.LOCK, true)
            f.sensors.setEnabled(f.uid, oldClub, SensorSetting.LOCATION, true)
            // A choice already saved under the new id must not be overwritten.
            f.sensors.setEnabled(f.uid, newClub, SensorSetting.WEATHER, true)
            f.groups.saveGroupOrder(listOf("owned-a", oldCrew, "owned-b", oldClub, newClub))

            // The remote peer announces its rotation over FPK1; the receive path and its follow-ups move the state.
            val sender = PeerChannel(oldPair, f.local.publicKey)
            val box = sender.sealBytes(PeerKeyRotate.create(oldPair, newPair, f.local.publicKey, id = UUID.randomUUID()))
            val received = f.push.receive(mapOf("route" to sender.destination, "box" to box))
            assertTrue(received.handled)
            received.followUps.forEach { it() }

            val newCrew = requireNotNull(f.phoneTile(crew.group)).id
            assertNotEquals(oldCrew, newCrew)
            assertEquals(newClub, requireNotNull(f.phoneTile(club.group)).id)
            val saved = f.sensors.read(f.uid)
            assertEquals(SensorSetting.MOTION.bitMask or SensorSetting.LOCK.bitMask, saved.bitmaskFor(newCrew))
            assertEquals(SensorSetting.WEATHER.bitMask, saved.bitmaskFor(newClub))
            assertFalse(oldCrew in saved.groupBitmasks || oldClub in saved.groupBitmasks)
            val expectedOrder = listOf("owned-a", newCrew, "owned-b", newClub)
            assertEquals(expectedOrder, f.groups.groupOrderIds.value)
            assertFalse(prefs.contains("tiles.renamed.${f.uid}"))

            // Idempotent: a repeated pass (or a refresh retry) changes nothing.
            f.push.migrateRemotePeer(oldPeer, newPeer, f.local)
            f.push.applyPendingCameraTileRenames()
            assertEquals(saved.groupBitmasks, f.sensors.read(f.uid).groupBitmasks)
            assertEquals(expectedOrder, f.groups.groupOrderIds.value)
        } finally {
            f.scope.cancel()
        }
    }

    @Test fun failedRenameStaysJournaledUntilALaterPassApplies() = runBlocking {
        val f = fixture()
        try {
            val oldPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
            val newPeer = PublicKeyCryptography.generateAgreementKeyPair().publicKey
            val row = member(UUID.randomUUID().toString(), oldPeer)
            pairAndStore(f.local, oldPeer, row)
            val oldId = row.cameraId
            val newId = row.copy(peer = newPeer.web64()).cameraId
            f.sensors.setEnabled(f.uid, oldId, SensorSetting.MOTION, true)
            var failing = true
            f.push.addCameraTileRenameListener { _, _ -> if (failing) error("disk full") }

            f.push.migrateRemotePeer(oldPeer, newPeer, f.local)
            assertTrue(runCatching { f.push.applyPendingCameraTileRenames() }.isFailure)
            assertTrue(prefs.contains("tiles.renamed.${f.uid}"))

            failing = false
            f.push.refresh()
            assertEquals(SensorSetting.MOTION.bitMask, f.sensors.read(f.uid).bitmaskFor(newId))
            assertEquals(0, f.sensors.read(f.uid).bitmaskFor(oldId))
            assertFalse(prefs.contains("tiles.renamed.${f.uid}"))
        } finally {
            f.scope.cancel()
        }
    }

    @Test fun pendingRenamesCollapseChainedRotations() {
        assertEquals(
            mapOf("phone.a.g" to "phone.c.g", "phone.b.g" to "phone.c.g"),
            mergeTileRenames(mapOf("phone.a.g" to "phone.b.g"), mapOf("phone.b.g" to "phone.c.g")),
        )
        assertEquals(listOf("x", "phone.c.g"), renameGroupOrder(listOf("x", "phone.a.g", "phone.b.g"),
            mapOf("phone.a.g" to "phone.c.g", "phone.b.g" to "phone.c.g")))
    }
}
