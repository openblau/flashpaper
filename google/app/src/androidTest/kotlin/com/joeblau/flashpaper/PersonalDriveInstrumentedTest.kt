package com.joeblau.flashpaper

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.model.AuthState
import com.joeblau.flashpaper.core.model.GroupIconSpec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Explicit opt-in. Creates a fresh, unshared group and removes only that group in finally. */
@RunWith(AndroidJUnit4::class)
class PersonalDriveInstrumentedTest {
    @Test fun privateGroupRoundTrip() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("driveRoundTrip") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FlashpaperApplication
        val cloud = app.container.cloud
        val auth = cloud.authRepository
        val state = withTimeout(20_000) { auth.authState.first { it !is AuthState.Loading } }
        check(state is AuthState.SignedIn && !auth.isDemoSession()) { "Sign in to a Google account first." }
        val uid = state.user.uid
        check(auth.driveAccess.consent(uid) == null) { "Complete Drive consent on the phone first." }
        cloud.pkiRepository.ensureKeysBootstrapped().getOrThrow()
        assertEquals(32, cloud.pkiRepository.pairingPublicKey()?.size)
        val groups = cloud.groupRepository
        val label = "Drive verification ${UUID.randomUUID()}"
        val group = groups.createGroup(label, GroupIconSpec(), null).getOrThrow()
        try {
            assertNull(group.shareUrl)
            val fetched = groups.fetchAllGroups().getOrThrow().single { it.id == group.id }
            assertEquals(label, fetched.name)
            assertEquals(uid, fetched.ownerUid)
            assertTrue(fetched.isOwned)
            assertNull(fetched.shareUrl)
            assertTrue(requireNotNull(fetched.iconUrl).startsWith("file:"))
            val updated = groups.updateGroup(group.id, "$label edited", GroupIconSpec(), null).getOrThrow()
            assertEquals(updated.name, groups.fetchAllGroups().getOrThrow().single { it.id == group.id }.name)
            if (InstrumentationRegistry.getArguments().getString("testUnsentInvite") == "true") {
                val link = groups.ensureShareUrl(group.id).getOrThrow()
                assertEquals(link, groups.fetchAllGroups().getOrThrow().single { it.id == group.id }.shareUrl)
                assertEquals(group.id, groups.acceptInvitation(link).getOrThrow().id)
            }
        } finally {
            groups.deleteGroup(group.id).getOrThrow()
        }
        assertFalse(groups.fetchAllGroups().getOrThrow().any { it.id == group.id })
    }
}
