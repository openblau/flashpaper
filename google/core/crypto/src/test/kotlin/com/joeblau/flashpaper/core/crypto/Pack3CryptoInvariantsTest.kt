package com.joeblau.flashpaper.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Pack 3 regression tests for F052: AgreementKeyPair / SigningKeyPair construction and
 * SecretKeyStore reads always guarantee mathematical derivation of publicKey from privateKey.
 */
class Pack3CryptoInvariantsTest {

    @Test
    fun `F052 AgreementKeyPair rejects mismatched public key`() {
        val kp1 = PublicKeyCryptography.generateAgreementKeyPair()
        val kp2 = PublicKeyCryptography.generateAgreementKeyPair()
        assertThrows(IllegalArgumentException::class.java) {
            AgreementKeyPair(kp1.privateKey, kp2.publicKey)
        }
    }

    @Test
    fun `F052 SigningKeyPair rejects mismatched public key`() {
        val kp1 = PublicKeyCryptography.generateSigningKeyPair()
        val kp2 = PublicKeyCryptography.generateSigningKeyPair()
        assertThrows(IllegalArgumentException::class.java) {
            SigningKeyPair(kp1.privateKey, kp2.publicKey)
        }
    }

    @Test
    fun `F052 readAgreementKeyPair and readSigningKeyPair derive public key from private key even when stored public key is stale`() {
        val store = InMemorySecretKeyStore()
        val realAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val staleAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        store.storeAgreementKeyPair(realAgreement)
        // Simulate a torn crash where PUBLIC_ENCRYPTION_KEY holds a stale/mismatched blob.
        store.storeKey(KeyStoreAliases.PUBLIC_ENCRYPTION_KEY, staleAgreement.publicKey)

        val readAgreement = store.readAgreementKeyPair()
        assertNotNull(readAgreement)
        assertArrayEquals(realAgreement.privateKey, readAgreement!!.privateKey)
        assertArrayEquals(realAgreement.publicKey, readAgreement.publicKey)

        val realSigning = PublicKeyCryptography.generateSigningKeyPair()
        val staleSigning = PublicKeyCryptography.generateSigningKeyPair()
        store.storeSigningKeyPair(realSigning)
        store.storeKey(KeyStoreAliases.PUBLIC_SIGNING_KEY, staleSigning.publicKey)

        val readSigning = store.readSigningKeyPair()
        assertNotNull(readSigning)
        assertArrayEquals(realSigning.privateKey, readSigning!!.privateKey)
        assertArrayEquals(realSigning.publicKey, readSigning.publicKey)
    }
}
