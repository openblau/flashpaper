package com.joeblau.flashpaper.feature.messages

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * #104 (C0501): the read-grant flag is only meaningful for URIs the platform checked, which are
 * `Intent.data` and `Intent.clipData`. A media URI carried only in an extra, or one that points
 * into Flashpaper's own private draft provider, must never pass the authorization check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessagesMediaAccessRobolectricTest {

    private lateinit var context: Context
    private lateinit var privateDraftUri: Uri
    private lateinit var externalUri: Uri

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val ownAuthority = FlashMessagesFileProvider.authority(context)
        registerReadableProvider(ownAuthority)
        registerReadableProvider(EXTERNAL_AUTHORITY)
        privateDraftUri = Uri.parse(
            "content://$ownAuthority/flashpaper_messages_drafts/${UUID.randomUUID()}/capture.jpg",
        )
        externalUri = Uri.parse("content://$EXTERNAL_AUTHORITY/received/${UUID.randomUUID()}.jpg")
    }

    @Test
    fun forgedGrantFlagWithExtraOnlyUriIsRejected() {
        val forged = Intent(Intent.ACTION_VIEW, Uri.parse(FlashMessageLink.encodeAppLink())).apply {
            putExtra(FlashMessageLink.EXTRA_MEDIA_URI, privateDraftUri.toString())
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val route = FlashIncomingIntentRouter.resolve(forged, "attacker.example")
        assertTrue(route is FlashIncomingRoute.OpenReceivedFlash)
        val mediaUri = (route as FlashIncomingRoute.OpenReceivedFlash).mediaUriString

        assertFalse(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, forged, mediaUri))

        // Same forgery against a readable non-Flashpaper provider: still not platform-granted.
        val forgedExternal = Intent(Intent.ACTION_VIEW, Uri.parse(FlashMessageLink.encodeAppLink())).apply {
            putExtra(FlashMessageLink.EXTRA_MEDIA_URI, externalUri.toString())
            clipData = ClipData.newRawUri("decoy", Uri.parse("content://$EXTERNAL_AUTHORITY/other.jpg"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertFalse(
            FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, forgedExternal, externalUri.toString()),
        )
    }

    @Test
    fun privateDraftProviderIsRejectedFromExternalLaunchesEvenWhenPlatformGranted() {
        val granted = Intent(Intent.ACTION_VIEW, privateDraftUri).apply {
            putExtra(FlashMessageLink.EXTRA_MEDIA_URI, privateDraftUri.toString())
            clipData = ClipData.newRawUri("draft", privateDraftUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertFalse(
            FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, granted, privateDraftUri.toString()),
        )
        assertTrue(
            FlashReceivedMediaAccess.hasAuthorizedReadAccess(
                context,
                granted,
                privateDraftUri.toString(),
                trustedInternalLaunch = true,
            ),
        )
    }

    @Test
    fun platformGrantedExternalUriInDataOrClipDataIsAccepted() {
        val viaClip = Intent(Intent.ACTION_VIEW, Uri.parse(FlashMessageLink.encodeAppLink())).apply {
            putExtra(FlashMessageLink.EXTRA_MEDIA_URI, externalUri.toString())
            clipData = ClipData.newRawUri("received", externalUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertTrue(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, viaClip, externalUri.toString()))

        val viaData = Intent(Intent.ACTION_VIEW, externalUri).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        assertTrue(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, viaData, externalUri.toString()))

        val noFlag = Intent(Intent.ACTION_VIEW, externalUri)
        assertFalse(FlashReceivedMediaAccess.hasAuthorizedReadAccess(context, noFlag, externalUri.toString()))
    }

    private fun registerReadableProvider(authority: String) {
        val info = ProviderInfo().apply {
            this.authority = authority
            exported = false
            grantUriPermissions = true
        }
        Robolectric.buildContentProvider(ReadableFileProvider::class.java).create(info)
    }

    /** Serves a small synthetic file for any URI, like a provider the app can always read. */
    class ReadableFileProvider : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val file = File.createTempFile("synthetic-media", ".bin").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                deleteOnExit()
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? = null

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }

    private companion object {
        const val EXTERNAL_AUTHORITY = "synthetic.host.media"
    }
}
