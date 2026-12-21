package com.joeblau.flashpaper.core.cloud

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** C0566: restoring a different private avatar to the same path must publish a new profile revision. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileAvatarRevisionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun restoredAvatarWithNewBytes_bumpsTheProfileRevision() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val clock = AtomicLong(10_000L)
            val auth = GoogleAuthRepository(
                PreferenceDataStoreFactory.create(
                    scope = scope,
                    produceFile = { File(tempFolder.root, "prefs.preferences_pb") },
                ),
                clockMs = { clock.get() },
                scope = scope,
            )
            auth.signInWithGoogle("alice-token", "Alice", "alice@example.com", null).getOrThrow()
            val users = CloudUserRepository(
                auth,
                tempFolder.newFolder("profile"),
                clockMs = { clock.get() },
                scope = scope,
            )

            users.applyRestoredPrivateAvatar(auth.currentUserOrNull()!!, byteArrayOf(1, 2, 3))
            val first = auth.currentUserOrNull()!!
            assertNotNull(first.localAvatarPath)
            val path = first.localAvatarPath!!

            // Same bytes again: nothing changed, so the revision (and cache key) stays put.
            clock.set(20_000L)
            users.applyRestoredPrivateAvatar(first, byteArrayOf(1, 2, 3))
            assertEquals(first, auth.currentUserOrNull())

            // Different bytes write to a new revisioned content-addressed path and remove the superseded file.
            clock.set(30_000L)
            users.applyRestoredPrivateAvatar(first, byteArrayOf(4, 5, 6))
            val second = auth.currentUserOrNull()!!

            assertNotNull(second.localAvatarPath)
            assertNotEquals(path, second.localAvatarPath)
            assertEquals(false, File(path).exists())
            assertEquals(null, second.avatarUrl)
            assertArrayEquals(byteArrayOf(4, 5, 6), File(second.localAvatarPath!!).readBytes())
            assertEquals(30_000L, second.updatedAtEpochMs)
            assertNotEquals(profileAvatarCacheKey(first), profileAvatarCacheKey(second))
        } finally {
            scope.cancel()
        }
    }
}
