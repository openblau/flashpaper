package com.joeblau.flashpaper

import android.content.Context
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.joeblau.flashpaper.core.model.AuthState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/** Opt in with the full SHA-256 fingerprint of the paired test device. Never pick the first contact. */
@RunWith(AndroidJUnit4::class)
class PeerPushInstrumentedTest {
    @Test fun notifyVerifiedTestPhone() = runBlocking {
        val expected = InstrumentationRegistry.getArguments().getString("peerPushTestPhone").orEmpty()
        assumeTrue(expected.matches(Regex("[0-9a-f]{64}")))
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as FlashpaperApplication
        val cloud = app.container.cloud
        val state = withTimeout(20000) { cloud.authRepository.authState.first { it !is AuthState.Loading } }
        check(state is AuthState.SignedIn && !cloud.authRepository.isDemoSession())
        val own = requireNotNull(cloud.pkiRepository.pairingPublicKey())
        val prefix = Base64.encodeToString(own, Base64.NO_WRAP) + "."
        val peer = app.getSharedPreferences("paired_phones", Context.MODE_PRIVATE).all
            .filter { (k, v) -> k.startsWith(prefix) && v == true }.keys
            .map { Base64.decode(it.removePrefix(prefix), Base64.NO_WRAP) }
            .single { key ->
                MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) } == expected
            }
        cloud.peerPush.sendTap(peer)
    }
}
