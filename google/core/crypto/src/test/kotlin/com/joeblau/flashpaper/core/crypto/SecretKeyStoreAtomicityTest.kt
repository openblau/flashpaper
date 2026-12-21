package com.joeblau.flashpaper.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SecretKeyStoreAtomicityTest {

    // F012 / F051: commitMutations applies inserts, overwrites, and deletions in one atomic batch.
    @Test
    fun commitMutationsUpdatesAndDeletesMultipleAliasesAtomically() {
        val store = InMemorySecretKeyStore()
        val a1 = PublicKeyCryptography.generateAgreementKeyPair()
        val s1 = PublicKeyCryptography.generateSigningKeyPair()
        store.storeAgreementKeyPair(a1)
        store.storeSigningKeyPair(s1)
        store.storeKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY, byteArrayOf(7, 8, 9))
        store.storeString("identity.active", "alice")

        val a2 = PublicKeyCryptography.generateAgreementKeyPair()
        val s2 = PublicKeyCryptography.generateSigningKeyPair()
        store.commitMutations(
            mapOf(
                KeyStoreAliases.PRIVATE_ENCRYPTION_KEY to a2.privateKey,
                KeyStoreAliases.PUBLIC_ENCRYPTION_KEY to a2.publicKey,
                KeyStoreAliases.PRIVATE_SIGNING_KEY to s2.privateKey,
                KeyStoreAliases.PUBLIC_SIGNING_KEY to s2.publicKey,
                KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY to null,
                KeyStoreAliases.PKI_KEY_METADATA to "v2:1234".toByteArray(Charsets.UTF_8),
                "identity.active" to "bob".toByteArray(Charsets.UTF_8),
            ),
        )

        assertEquals(a2, store.readAgreementKeyPair())
        assertEquals(s2, store.readSigningKeyPair())
        assertNull(store.readKey(KeyStoreAliases.LEGACY_PRIVATE_ENCRYPTION_KEY))
        assertEquals("v2:1234", store.readString(KeyStoreAliases.PKI_KEY_METADATA))
        assertEquals("bob", store.readString("identity.active"))
        assertArrayEquals(a2.publicKey, store.readKey(KeyStoreAliases.PUBLIC_ENCRYPTION_KEY))
    }
}
