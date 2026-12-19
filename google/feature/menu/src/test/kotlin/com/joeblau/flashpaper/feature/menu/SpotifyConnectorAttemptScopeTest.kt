package com.joeblau.flashpaper.feature.menu

import android.content.ContextWrapper
import com.joeblau.flashpaper.core.music.InMemorySpotifyTokenStore
import com.joeblau.flashpaper.core.music.SpotifyAuthAndApiClient
import com.joeblau.flashpaper.core.music.SpotifyError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** #99 C0455: a rejected overlapping connect must not cancel the attempt already in flight. */
class SpotifyConnectorAttemptScopeTest {
    @Test
    fun secondConnectWhileAnAttemptIsPendingLeavesTheFirstAttemptActive() = runBlocking<Unit> {
        val client = SpotifyAuthAndApiClient(
            clientId = "1ddea407fc434d8c9262d50c5aa12cde",
            tokenStore = InMemorySpotifyTokenStore(),
        )
        val connector = SpotifyClientAccountConnector(client, ContextWrapper(null))

        // The first connect's Custom Tab is up.
        client.beginAuthorization()
        assertTrue(client.isConnecting.value)

        val second = connector.connect()
        assertTrue(second.exceptionOrNull() is SpotifyError.SignIn)
        assertTrue("the first attempt must stay pending", client.isConnecting.value)
        try {
            client.beginAuthorization()
            fail("the first attempt must still block overlapping attempts")
        } catch (_: SpotifyError.SignIn) {
        }
    }
}
