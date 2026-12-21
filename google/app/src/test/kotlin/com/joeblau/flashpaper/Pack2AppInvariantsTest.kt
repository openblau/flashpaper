package com.joeblau.flashpaper

import com.joeblau.flashpaper.core.model.AvatarUrlSecurity
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Pack 2 App-level invariants covering F226:
 * - Application-wide Coil OkHttp client disables redirects and blocks all untrusted remote image
 *   hosts before any DNS lookup or socket connection occurs.
 */
class Pack2AppInvariantsTest {

    @Test
    fun avatarImageHttpClient_disablesRedirectsAndBlocksUntrustedHostsBeforeNetwork() {
        val client = FlashpaperApplication.avatarImageHttpClient()
        assertFalse("Redirects must be disabled on avatar HTTP client", client.followRedirects)
        assertFalse("SSL redirects must be disabled on avatar HTTP client", client.followSslRedirects)

        val blockedUrls = listOf(
            "https://attacker.example/tracker.png",
            "http://lh3.googleusercontent.com/a/downgrade",
            "https://lh3.googleusercontent.com.evil.example/a/spoof",
            "https://user:pass@lh3.googleusercontent.com/a/userinfo",
            "https://lh3.googleusercontent.com:8443/a/port",
            "https://169.254.169.254/latest/meta-data/",
        )
        for (url in blockedUrls) {
            assertFalse("Expected untrusted URL to be rejected: $url", AvatarUrlSecurity.isTrustedRemoteAvatarUrl(url))
            assertNull(AvatarUrlSecurity.sanitizeRemoteAvatarUrl(url))
            val request = Request.Builder().url(url).build()
            assertThrows(IOException::class.java) {
                client.newCall(request).execute()
            }
        }

        // Trusted hosts pass validation.
        assertTrue(AvatarUrlSecurity.isTrustedRemoteAvatarUrl("https://lh3.googleusercontent.com/a/ACg8ocK123"))
        assertTrue(
            AvatarUrlSecurity.isTrustedRemoteAvatarUrl(
                "https://firebasestorage.googleapis.com/v0/b/flashpaper-app.appspot.com/o/avatar.jpg?alt=media",
            ),
        )
    }
}
