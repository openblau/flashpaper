package com.joeblau.flashpaper.feature.saved

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

/** C0396: a saved photo exported to Photos must have device metadata removed from the published bytes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SavedTapMediaExporterRobolectricTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()

    class FakeMediaProvider : ContentProvider() {
        val inserted = mutableListOf<Uri>()

        override fun onCreate(): Boolean = true

        override fun insert(uri: Uri, values: ContentValues?): Uri =
            Uri.withAppendedPath(uri, "${inserted.size + 1}").also { inserted += it }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                writtenFile(requireNotNull(context), uri),
                ParcelFileDescriptor.MODE_READ_WRITE or
                    ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE,
            )

        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 1

        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 1

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            args: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String? = null

        companion object {
            fun writtenFile(context: Context, uri: Uri): File =
                File(context.cacheDir, "saved-media-${uri.lastPathSegment}")
        }
    }

    @Test
    fun photoExportPublishesBytesWithDeviceMetadataRemoved() = runBlocking {
        val provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create("media").get()
        val exporter = AndroidMediaStoreExporter(context, ioDispatcher = Dispatchers.Unconfined)
        val photo = tempFolder.newFile("saved_tap.jpg").apply { writeBytes(minimalJpeg()) }
        ExifInterface(photo).apply {
            setAttribute(ExifInterface.TAG_MAKE, "Google")
            setAttribute(ExifInterface.TAG_MODEL, "Pixel 9 Pro")
            setAttribute(ExifInterface.TAG_LENS_MODEL, "Pixel 9 Pro back camera")
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2026:12:01 10:00:00")
            saveAttributes()
        }

        val result = exporter.exportToPhotos(photo)

        assertTrue(result.toString(), result.isSuccess)
        val written = FakeMediaProvider.writtenFile(context, provider.inserted.single()).readBytes()
        val exif = ExifInterface(ByteArrayInputStream(written))
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(exif.getAttribute(ExifInterface.TAG_MODEL))
        assertNull(exif.getAttribute(ExifInterface.TAG_LENS_MODEL))
        assertEquals("2026:12:01 10:00:00", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertFalse(String(written, Charsets.ISO_8859_1).contains("Pixel 9 Pro"))
        // The saved tap itself is left untouched.
        assertEquals("Pixel 9 Pro", ExifInterface(photo).getAttribute(ExifInterface.TAG_MODEL))
    }

    /** 1x1 grayscale baseline JPEG that ExifInterface can add an APP1 segment to. */
    private fun minimalJpeg(): ByteArray {
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
        val huffman = bytes(0x01, *IntArray(16))
        return bytes(0xFF, 0xD8) +
            bytes(0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00) +
            bytes(0xFF, 0xDB, 0x00, 0x43, 0x00) + ByteArray(64) { 1 } +
            bytes(0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00) +
            bytes(0xFF, 0xC4, 0x00, 0x14, 0x00) + huffman +
            bytes(0xFF, 0xC4, 0x00, 0x14, 0x10) + huffman +
            bytes(0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x3F, 0xFF, 0xD9)
    }
}
