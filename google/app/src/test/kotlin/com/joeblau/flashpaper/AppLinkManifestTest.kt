package com.joeblau.flashpaper

import com.joeblau.flashpaper.core.cloud.InviteLinkParser
import com.joeblau.flashpaper.core.model.Constants
import com.joeblau.flashpaper.core.pairing.PairingQrCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** One `<intent-filter>` of a source manifest, with its `<data>` attributes merged as Android merges them. */
internal data class ManifestIntentFilter(
    val autoVerify: Boolean,
    val actions: Set<String>,
    val categories: Set<String>,
    val schemes: Set<String>,
    val hosts: Set<String>,
    val pathPrefixes: Set<String>,
)

internal object SourceManifests {
    private val googleRoot: File by lazy {
        val root = listOf(File("."), File(".."), File("google")).firstOrNull { File(it, "cloud/firebase.json").exists() }
        assertNotNull("Could not locate the Google project from ${File(".").absolutePath}", root)
        requireNotNull(root)
    }

    fun file(relativePath: String): File = File(googleRoot, relativePath)

    /** Parses every intent filter element on its own, so attributes never leak across filter boundaries. */
    fun intentFilters(relativePath: String): List<ManifestIntentFilter> = intentFilters(file(relativePath))

    fun intentFilters(manifest: File): List<ManifestIntentFilter> {
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val nodes = document.getElementsByTagName("intent-filter")
        return (0 until nodes.length).map { index ->
            val filter = nodes.item(index) as Element
            fun attributes(tag: String, name: String): Set<String> {
                val children = filter.getElementsByTagName(tag)
                return (0 until children.length)
                    .map { (children.item(it) as Element).getAttribute(name) }
                    .filter { it.isNotEmpty() }
                    .toSet()
            }
            ManifestIntentFilter(
                autoVerify = filter.getAttribute("android:autoVerify") == "true",
                actions = attributes("action", "android:name"),
                categories = attributes("category", "android:name"),
                schemes = attributes("data", "android:scheme"),
                hosts = attributes("data", "android:host"),
                pathPrefixes = attributes("data", "android:pathPrefix"),
            )
        }
    }

    fun hasVerifiedFilter(relativePath: String, host: String, pathPrefix: String): Boolean =
        hasVerifiedFilter(file(relativePath), host, pathPrefix)

    fun hasVerifiedFilter(manifest: File, host: String, pathPrefix: String): Boolean =
        intentFilters(manifest).any { filter ->
            host in filter.hosts && pathPrefix in filter.pathPrefixes && filter.autoVerify
        }
}

class AppLinkManifestTest {
    private val appManifest = "app/src/main/AndroidManifest.xml"

    @Test
    fun onlyTheOwnedInviteHostHasAVerifiedHttpsAppLinkFilter() {
        val inviteFilters = SourceManifests.intentFilters(appManifest)
            .filter { Constants.INVITE_PATH_PREFIX in it.pathPrefixes }
        assertTrue("The app must declare invite App Link filters", inviteFilters.isNotEmpty())
        for (filter in inviteFilters) {
            assertTrue("Invite filter for ${filter.hosts} must be auto-verified", filter.autoVerify)
            assertEquals(setOf("https"), filter.schemes)
            assertEquals(setOf(Constants.INVITE_PATH_PREFIX), filter.pathPrefixes)
            assertEquals(1, filter.hosts.size)
            assertTrue("android.intent.action.VIEW" in filter.actions)
            assertTrue(
                filter.categories.containsAll(
                    setOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"),
                ),
            )
        }
        val manifestHosts = inviteFilters.flatMap { it.hosts }
        assertEquals("Each invite host needs one filter", manifestHosts.toSet().size, manifestHosts.size)
        // Android 11 and earlier open no link directly when any claimed host fails verification, so a domain
        // Flashpaper doesn't own must never come back here.
        assertEquals(setOf(Constants.INVITE_HOST), manifestHosts.toSet())

        // Links that build 33 generated still parse when scanned or pasted inside the app.
        assertEquals(setOf(Constants.INVITE_HOST, Constants.LEGACY_INVITE_HOST), Constants.ACCEPTED_INVITE_HOSTS)
        for (host in Constants.ACCEPTED_INVITE_HOSTS) {
            val link = "https://$host/invite/Default123"
            assertEquals("Default123", InviteLinkParser.parseInviteToken(link))
            assertEquals("Default123", PairingQrCodec.extractInviteToken(link))
        }
        val unlisted = "https://flashpaper-app.web.app/invite/Default123"
        assertEquals(null, InviteLinkParser.parseInviteToken(unlisted))
        assertEquals(null, PairingQrCodec.extractInviteToken(unlisted))
    }

    @Test
    fun verifiedFilterCheckDoesNotMatchAcrossFilterBoundaries() {
        // The pre-fix layout: a verified joeblau.com invite filter followed by an UNVERIFIED one for another host.
        val manifest = File.createTempFile("manifest", ".xml").apply {
            deleteOnExit()
            writeText(
                """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><activity>
                  <intent-filter android:autoVerify="true">
                    <action android:name="android.intent.action.VIEW" />
                    <data android:host="flashpaper.joeblau.com" android:pathPrefix="/invite/" android:scheme="https" />
                  </intent-filter>
                  <intent-filter>
                    <action android:name="android.intent.action.VIEW" />
                    <data android:host="unverified.example" android:pathPrefix="/invite/" android:scheme="https" />
                  </intent-filter>
                </activity></application></manifest>
                """.trimIndent(),
            )
        }
        assertFalse(SourceManifests.hasVerifiedFilter(manifest, "unverified.example", "/invite/"))
        assertTrue(SourceManifests.hasVerifiedFilter(manifest, "flashpaper.joeblau.com", "/invite/"))
    }
}
