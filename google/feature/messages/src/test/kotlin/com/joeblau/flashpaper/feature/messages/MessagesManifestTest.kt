package com.joeblau.flashpaper.feature.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class MessagesManifestTest {
    private fun sourceFile(relativePath: String): File = listOf(
        File(relativePath),
        File("feature/messages/$relativePath"),
    ).first { it.exists() }

    private fun manifestActivity(): Element {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(sourceFile("src/main/AndroidManifest.xml"))
        val activity = document.getElementsByTagName("activity").item(0) as Element
        assertEquals(".FlashMessagesActivity", activity.getAttribute("android:name"))
        return activity
    }

    @Test
    fun messagesCameraIsLockedToPortrait() {
        assertEquals("portrait", manifestActivity().getAttribute("android:screenOrientation"))
    }

    @Test
    fun verifiedLinkFiltersMatchSupportedFlashRoutes() {
        val activity = manifestActivity()
        val filters = activity.getElementsByTagName("intent-filter")
        val dataElements = (0 until filters.length).flatMap { filterIndex ->
            val filter = filters.item(filterIndex) as Element
            val data = filter.getElementsByTagName("data")
            (0 until data.length).map { dataIndex ->
                filter to (data.item(dataIndex) as Element)
            }
        }

        val canonical = dataElements.single { (_, data) ->
            data.getAttribute("android:host") == "flashpaper.joeblau.com" &&
                data.getAttribute("android:scheme") == "https"
        }
        assertEquals("true", (canonical.first as Element).getAttribute("android:autoVerify"))
        assertEquals("/flash/v1/", canonical.second.getAttribute("android:pathPrefix"))

        // F125: Never declare a root `android:path="/"` autoVerify filter on flashpaper.joeblau.com,
        // because Android IntentFilters cannot match URL fragments and would hijack the homepage.
        assertFalse(
            dataElements.any { (_, data) ->
                data.getAttribute("android:host") == "flashpaper.joeblau.com" &&
                    data.getAttribute("android:path") == "/"
            },
        )
        assertFalse(
            dataElements.any { (_, data) ->
                data.getAttribute("android:host") == "flashpaper.joeblau.com" &&
                    data.getAttribute("android:pathPrefix") == "/flash/"
            },
        )
    }

    @Test
    fun draftProviderIsPrivateAndScopedToMessagesCache() {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(sourceFile("src/main/AndroidManifest.xml"))
        val provider = document.getElementsByTagName("provider").item(0) as Element
        assertEquals("false", provider.getAttribute("android:exported"))
        assertEquals("true", provider.getAttribute("android:grantUriPermissions"))

        val paths = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(sourceFile("src/main/res/xml/flash_messages_file_paths.xml"))
        val cachePaths = paths.getElementsByTagName("cache-path")
        assertEquals(1, cachePaths.length)
        val cachePath = cachePaths.item(0) as Element
        assertEquals("flashpaper_messages_drafts", cachePath.getAttribute("name"))
        assertEquals("FlashpaperDrafts/", cachePath.getAttribute("path"))
        assertNotNull(cachePath)
        assertTrue(paths.getElementsByTagName("files-path").length == 0)
        assertTrue(paths.getElementsByTagName("external-path").length == 0)
    }
}
