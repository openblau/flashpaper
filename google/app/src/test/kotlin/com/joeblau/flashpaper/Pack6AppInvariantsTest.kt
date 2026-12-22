package com.joeblau.flashpaper

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import com.joeblau.flashpaper.core.design.FlashpaperTheme
import com.joeblau.flashpaper.core.model.FlashGroup
import com.joeblau.flashpaper.core.model.GroupIconMark
import com.joeblau.flashpaper.core.model.GroupIconSpec
import com.joeblau.flashpaper.core.model.GroupIconTint
import com.joeblau.flashpaper.core.model.GroupRepository
import com.joeblau.flashpaper.core.model.groupIconCacheKey
import com.joeblau.flashpaper.feature.groups.GroupAvatarTile
import com.joeblau.flashpaper.feature.groups.GroupEditorScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pack 6 App & Compose invariants covering F182, F214, and F260.
 */
@OptIn(coil3.annotation.DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Pack6AppInvariantsTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun resetCoil() {
        SingletonImageLoader.reset()
    }

    // F182: Proximity pairing uses an immutable NavHost route argument instead of mutable outer remember state.
    @Test
    fun f182_proximityPairingRouteEncodesOptionalGroupIdImmutably() {
        assertEquals(AppRoutes.PROXIMITY_PAIRING, AppRoutes.proximityPairingRoute(null))
        assertEquals(AppRoutes.PROXIMITY_PAIRING, AppRoutes.proximityPairingRoute(""))
        assertEquals(AppRoutes.PROXIMITY_PAIRING, AppRoutes.proximityPairingRoute("   "))
        assertEquals("proximity_pairing/group_123", AppRoutes.proximityPairingRoute("group_123"))
        assertEquals("proximity_pairing/g%2B1%20id", AppRoutes.proximityPairingRoute("g+1 id"))
        assertTrue(AppRoutes.PROXIMITY_PAIRING_ARG.startsWith("${AppRoutes.PROXIMITY_PAIRING}/"))
    }

    // F214: GroupAvatarTile requests Coil with revisioned groupIconCacheKey so replacing a custom photo
    // at the identical file:// URI invalidates memory and disk caches immediately.
    @Test
    fun f214_groupAvatarTileUsesRevisionedCacheKeyForReplacedCustomPhoto() {
        val requestedMemoryKeys = CopyOnWriteArrayList<String?>()
        val requestedDiskKeys = CopyOnWriteArrayList<String?>()
        val context = RuntimeEnvironment.getApplication()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context)
                .components {
                    add(
                        Interceptor { chain ->
                            requestedMemoryKeys += chain.request.memoryCacheKey
                            requestedDiskKeys += chain.request.diskCacheKey
                            ErrorResult(null, chain.request, IllegalStateException("test")) as ImageResult
                        },
                    )
                }
                .build(),
        )

        val iconFile = tempFolder.newFile("g1.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val original = FlashGroup(
            id = "g1",
            name = "Crew",
            ownerUid = "me",
            isOwned = true,
            iconUrl = iconFile.toURI().toString(),
            iconSpec = GroupIconSpec(GroupIconMark.CustomPhoto, GroupIconTint.BLUE),
            updatedAtEpochMs = 1_000L,
        )
        var group by mutableStateOf(original)

        compose.setContent {
            FlashpaperTheme {
                GroupAvatarTile(
                    group = group,
                    currentUserUid = "me",
                    modifier = Modifier.size(64.dp),
                )
            }
        }
        compose.waitForIdle()
        compose.waitUntil(5_000) { groupIconCacheKey(original) in requestedMemoryKeys }

        iconFile.writeBytes(byteArrayOf(4, 5, 6))
        val replaced = original.copy(updatedAtEpochMs = 2_000L)
        compose.runOnIdle { group = replaced }
        compose.waitForIdle()
        compose.waitUntil(5_000) { groupIconCacheKey(replaced) in requestedMemoryKeys }

        assertNotEquals(groupIconCacheKey(original), groupIconCacheKey(replaced))
        assertEquals(groupIconCacheKey(replaced), requestedMemoryKeys.last())
        assertEquals(groupIconCacheKey(replaced), requestedDiskKeys.last())
    }

    // F260: Reopening edit-mode GroupEditorScreen for the same group inside a retained ViewModelStoreOwner
    // starts with fresh unsaved input state rather than resurrecting abandoned prior edits.
    @Test
    fun f260_reopeningEditModeGroupEditorInSameStoreStartsClean() {
        val group = FlashGroup(
            id = "g1",
            name = "Original Crew",
            ownerUid = "me",
            isOwned = true,
        )
        val repo = SimpleGroupRepository(group)
        var setVisible: ((Boolean) -> Unit)? = null

        compose.setContent {
            FlashpaperTheme {
                var visible by remember { mutableStateOf(true) }
                setVisible = { visible = it }
                if (visible) {
                    GroupEditorScreen(
                        groupRepository = repo,
                        existingGroup = group,
                        currentUserUid = "me",
                        onDismiss = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Edit Group").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput(" Abandoned")
        compose.waitForIdle()

        // Close and reopen inside the SAME Activity ViewModelStoreOwner.
        compose.runOnIdle { setVisible?.invoke(false) }
        compose.waitForIdle()
        compose.runOnIdle { setVisible?.invoke(true) }
        compose.waitForIdle()

        compose.onNodeWithText("Edit Group").assertIsDisplayed()
        assertTrue(
            "Reopened edit-mode editor must not resurrect abandoned edits",
            compose.onAllNodesWithText("Original Crew Abandoned").fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "Reopened edit-mode editor must show the clean group name in preview and input",
            compose.onAllNodesWithText("Original Crew").fetchSemanticsNodes().size >= 2,
        )
    }

    private class SimpleGroupRepository(initial: FlashGroup) : GroupRepository {
        override val groups = MutableStateFlow(listOf(initial))
        override val groupOrderIds = MutableStateFlow(emptyList<String>())
        override val orderedPages = groups.map { listOf(it) }
        override suspend fun fetchAllGroups() = Result.success(groups.value)
        override suspend fun createGroup(name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            error("unused")
        override suspend fun updateGroup(groupId: String, name: String, iconSpec: GroupIconSpec, iconPngBytes: ByteArray?) =
            Result.success(groups.value.first().copy(name = name, iconSpec = iconSpec))
        override suspend fun deleteGroup(groupId: String) = Result.success(Unit)
        override suspend fun leaveGroup(groupId: String) = Result.success(Unit)
        override suspend fun removeMember(groupId: String, memberUid: String) = Result.success(Unit)
        override suspend fun saveGroupOrder(orderIds: List<String>) = Unit
        override suspend fun ensureShareUrl(groupId: String) = Result.success("https://flashpaper.joeblau.com/invite/$groupId")
        override suspend fun acceptInvitation(inviteUrl: String) = error("unused")
        override suspend fun enqueuePendingInvite(inviteUrl: String) = Unit
        override suspend fun processPendingInvites() = 0
    }
}
