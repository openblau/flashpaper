package com.joeblau.flashpaper.core.cloud

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.joeblau.flashpaper.core.model.FlashUser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * Identity data (profiles, aliases and public keys) must come from a fresh server read. The Firestore
 * SDK's default source silently answers from its offline cache, which would present stale identity
 * data as fresh; a failed server read must instead fall back to the explicit local cache.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IdentityServerReadsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun user(uid: String, name: String, updatedAt: Long) =
        FlashUser(uid = uid, displayName = name, email = null, avatarUrl = null, updatedAtEpochMs = updatedAt)

    @Test
    fun aliasesPreferTheServerAndFallBackToTheLocalCacheWhenTheServerReadFails() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val auth = GoogleAuthRepository(
                PreferenceDataStoreFactory.create(scope = scope) { File(tempFolder.root, "prefs.preferences_pb") },
                scope = scope,
            )
            var serverAvailable = true
            val requested = mutableListOf<List<String>>()
            val users = CloudUserRepository(
                auth,
                tempFolder.newFolder("profile"),
                scope = scope,
                serverAliasFetcher = { chunk ->
                    requested += chunk
                    if (!serverAvailable) throw IOException("Synthetic offline server read")
                    chunk.filter { it != "carol" }.map { user(it, "Fresh ${it.replaceFirstChar(Char::uppercase)}", 2L) }
                },
            )
            users.cacheLocalAlias(user("alice", "Cached Alice", 1L))
            users.cacheLocalAlias(user("carol", "Cached Carol", 1L))

            val fresh = users.fetchUserAliases(setOf("alice", "bob", "carol", "bad/id"))
            assertEquals(listOf(listOf("alice", "bob", "carol")), requested)
            assertEquals("Fresh Alice", fresh.getValue("alice").displayName)
            assertEquals("Fresh Bob", fresh.getValue("bob").displayName)
            // A uid the server did not return keeps its cached alias rather than disappearing.
            assertEquals("Cached Carol", fresh.getValue("carol").displayName)

            serverAvailable = false
            val offline = users.fetchUserAliases(setOf("alice", "bob", "dave"))
            assertEquals("Fresh Alice", offline.getValue("alice").displayName)
            assertEquals("Fresh Bob", offline.getValue("bob").displayName)
            assertEquals(setOf("alice", "bob"), offline.keys)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun identityFirestoreReadsAlwaysRequestTheServerSource() {
        val sources = File("src/main/kotlin/com/joeblau/flashpaper/core/cloud")
        // file -> (declaration that scopes the search, identity read functions inside it)
        val reads = mapOf(
            // GoogleAuthRepository reads users/{uid} through its FirebaseIdentityBackend seam; the SDK
            // implementation of that seam is where the server-only read must happen.
            "GoogleAuthRepository.kt" to ("object FirebaseSdkIdentityBackend" to listOf("fetchUserProfile")),
            "CloudUserRepository.kt" to ("class CloudUserRepository" to listOf("fetchServerAliases")),
            "CloudPkiRepository.kt" to ("class FirestoreRemotePkiStoreBackend" to listOf("fetchPublicKey", "fetchPublicKeys")),
        )
        val getCall = Regex("""\.get\(([^)]*)\)""")
        for ((file, scoped) in reads) {
            val (scope, functions) = scoped
            val text = File(sources, file).readText()
            val scopeStart = text.indexOf(scope)
            assertTrue("$file must declare $scope", scopeStart >= 0)
            for (function in functions) {
                val start = text.indexOf("fun $function(", scopeStart)
                assertTrue("$file must declare $function", start >= 0)
                val end = Regex("""\n\n {4}\S""").find(text, start)?.range?.first ?: text.length
                val calls = getCall.findAll(text.substring(start, end)).map { it.groupValues[1] }.toList()
                assertTrue("$file:$function must read Firestore", calls.isNotEmpty())
                assertEquals("$file:$function must read only from the server", calls.map { "Source.SERVER" }, calls)
            }
        }

        // Sign-in provisioning must load the profile only through that server-only seam, never by
        // opening its own Firestore read.
        val auth = File(sources, "GoogleAuthRepository.kt").readText()
        val provisionStart = auth.indexOf("fun provisionOrLoadFirestoreUser(", auth.indexOf("class GoogleAuthRepository"))
        assertTrue("GoogleAuthRepository.kt must declare provisionOrLoadFirestoreUser", provisionStart >= 0)
        val provisionEnd = Regex("""\n\n {4}\S""").find(auth, provisionStart)?.range?.first ?: auth.length
        val provision = auth.substring(provisionStart, provisionEnd)
        assertTrue(
            "provisionOrLoadFirestoreUser must read the profile through firebase.fetchUserProfile",
            provision.contains("firebase.fetchUserProfile(uid)"),
        )
        assertTrue(
            "provisionOrLoadFirestoreUser must not issue its own Firestore read",
            !provision.contains("FirebaseFirestore") && getCall.findAll(provision).none(),
        )
    }
}
