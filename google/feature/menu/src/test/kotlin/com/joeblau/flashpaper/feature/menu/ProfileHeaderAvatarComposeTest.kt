package com.joeblau.flashpaper.feature.menu

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.joeblau.flashpaper.core.model.FlashUser
import com.joeblau.flashpaper.core.model.profileAvatarCacheKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** C0566: the menu header must load the avatar with the profile-revision cache key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileHeaderAvatarComposeTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val requestedCacheKeys = CopyOnWriteArrayList<String?>()

    @Before
    fun installRecordingImageLoader() {
        val context = RuntimeEnvironment.getApplication()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .components {
                    add(
                        Interceptor { chain ->
                            requestedCacheKeys += chain.request.memoryCacheKey
                            ErrorResult(null, chain.request, IllegalStateException("test"))
                                as ImageResult
                        },
                    )
                }
                .build(),
        )
    }

    @After
    fun resetImageLoader() {
        SingletonImageLoader.reset()
    }

    @Test
    fun replacedPhotoAtTheSamePath_isRequestedWithTheNewRevisionKey() {
        val avatar = tempFolder.newFile("alice.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val original = FlashUser(
            uid = "alice",
            displayName = "Alice",
            localAvatarPath = avatar.absolutePath,
            updatedAtEpochMs = 1_000L,
        )
        var user by mutableStateOf(original)

        compose.setContent {
            ProfileHeaderRow(user = user, displayName = "Alice", onRowClick = {}, onAvatarClick = {})
        }
        compose.waitForIdle()
        compose.waitUntil(5_000) { profileAvatarCacheKey(original) in requestedCacheKeys }

        avatar.writeBytes(byteArrayOf(4, 5, 6))
        val replaced = original.copy(updatedAtEpochMs = 2_000L)
        compose.runOnIdle { user = replaced }
        compose.waitForIdle()
        compose.waitUntil(5_000) { profileAvatarCacheKey(replaced) in requestedCacheKeys }

        assertNotEquals(profileAvatarCacheKey(original), profileAvatarCacheKey(replaced))
        assertEquals(profileAvatarCacheKey(replaced), requestedCacheKeys.last())
    }
}
