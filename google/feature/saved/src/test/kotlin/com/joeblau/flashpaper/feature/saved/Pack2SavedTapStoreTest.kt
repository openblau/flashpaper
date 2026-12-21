package com.joeblau.flashpaper.feature.saved

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Pack 2 SavedTapStore invariants covering F223:
 * - Best-effort xattr write failure (`EOPNOTSUPP` / OEM filesystem without user xattrs) must never
 *   turn a successfully materialized saved tap into a failed `save()`.
 * - Hard-linked files share the same inode and skip redundant `setxattr` writes.
 */
class Pack2SavedTapStoreTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    @Test
    fun save_succeedsWhenExtendedAttributeWriteThrowsOnCopiedFile() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("xattr-failure")
        val source = File(root, "movie.mp4").apply { writeBytes("video-bytes".toByteArray()) }
        var writeAttempts = 0

        val store = SavedTapStore(
            directory = File(root, "gallery"),
            ioDispatcher = dispatcher,
            // Force a separate-inode copy so copyMovieHint attempts setxattr.
            linkFile = { src, dst -> src.copyTo(dst, overwrite = true) },
            readExtendedAttribute = { _, name ->
                if (name.endsWith(".sender")) "Alice".toByteArray() else "Family".toByteArray()
            },
            writeExtendedAttribute = { _, _, _ ->
                writeAttempts += 1
                throw IOException("Operation not supported (EOPNOTSUPP)")
            },
        )

        val result = store.save(source)
        assertTrue("save() must succeed even when setxattr fails", result.isSuccess)
        val dest = result.getOrThrow()
        assertTrue(dest.exists())
        assertArrayEquals("video-bytes".toByteArray(), dest.readBytes())
        assertEquals(2, writeAttempts)
    }

    @Test
    fun save_skipsExtendedAttributeWriteWhenHardLinkedToSameInode() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val root = tempFolder.newFolder("xattr-hardlink")
        val source = File(root, "hardlinked.mp4").apply { writeBytes("hardlink-bytes".toByteArray()) }
        var writeAttempts = 0

        val store = SavedTapStore(
            directory = File(root, "gallery"),
            ioDispatcher = dispatcher,
            readExtendedAttribute = { _, _ -> "Alice".toByteArray() },
            writeExtendedAttribute = { _, _, _ ->
                writeAttempts += 1
                throw AssertionError("Hard-linked same-inode file should not rewrite xattr")
            },
        )

        val result = store.save(source)
        assertTrue(result.isSuccess)
        assertEquals(0, writeAttempts)
        assertArrayEquals("hardlink-bytes".toByteArray(), result.getOrThrow().readBytes())
    }
}
