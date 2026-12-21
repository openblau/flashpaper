package com.joeblau.flashpaper.core.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pack 2 cryptographic invariant tests covering:
 * - F059: BinaryPropertyList OOM, exponential DAG/cycle DoS, and >256 KiB manifest rejection.
 * - F043: Two-phase VideoEnvelope header verification + key unwrapping before ciphertext access,
 *   plus zeroing of symmetric keys on close.
 */
class Pack2CryptoInvariantsTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder()

    private val codec = VideoEnvelopeCodec()

    // -------------------------------------------------------------------------
    // F059: BinaryPropertyList & VideoEnvelope manifest DoS bounds
    // -------------------------------------------------------------------------

    @Test
    fun binaryPlist_rejectsOversizedLengthClaimWithoutAllocating() {
        // Craft a minimal valid-trailer bplist00 whose single root object is a 0x4F byte array
        // claiming length 0x7FFFFFFF (2 GiB) inside a ~50-byte buffer.
        val body = ByteArrayOutputStream()
        body.write("bplist00".toByteArray(Charsets.US_ASCII))
        val objOffset = body.size() // 8
        // 0x4F = Data with extended int length; 0x12 = 4-byte int = 0x7FFFFFFF
        body.write(0x4F)
        body.write(0x12)
        body.write(0x7F)
        body.write(0xFF)
        body.write(0xFF)
        body.write(0xFF)

        val offsetTableOffset = body.size()
        body.write(objOffset) // 1-byte offset to root object

        // 32-byte trailer: 6 unused, offsetIntSize=1, objectRefSize=1, numObjects=1, topObject=0, offsetTableOffset
        val trailer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            position(6)
            put(1) // offsetIntSize
            put(1) // objectRefSize
            putLong(1L) // numObjects
            putLong(0L) // topObject
            putLong(offsetTableOffset.toLong())
        }
        body.write(trailer.array())

        assertThrows(IllegalArgumentException::class.java) {
            BinaryPropertyList.decodeRootDictionary(body.toByteArray())
        }
    }

    @Test
    fun binaryPlist_rejectsCyclicObjectGraphImmediately() {
        // Object 0 is an array [ref 0] -> direct cycle.
        val body = ByteArrayOutputStream()
        body.write("bplist00".toByteArray(Charsets.US_ASCII))
        val obj0Offset = body.size()
        body.write(0xA1) // array of 1 element
        body.write(0x00) // ref 0 -> self

        val offsetTableOffset = body.size()
        body.write(obj0Offset)

        val trailer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            position(6)
            put(1)
            put(1)
            putLong(1L)
            putLong(0L)
            putLong(offsetTableOffset.toLong())
        }
        body.write(trailer.array())

        assertThrows(IllegalArgumentException::class.java) {
            BinaryPropertyList.decodeRootDictionary(body.toByteArray())
        }
    }

    @Test
    fun binaryPlist_rejectsExponentialDuplicateKeyDagBomb() {
        // Build a 22-level DAG where each node i (0..20) is a 2-element array [i+1, i+1]
        // and node 21 is a tiny byte string. Naive traversal visits 2^22 (~4M) nodes;
        // MAX_VISITED_OBJECTS (4096) must reject it in milliseconds.
        val levels = 22
        val body = ByteArrayOutputStream()
        body.write("bplist00".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(levels)
        for (i in 0 until levels - 1) {
            offsets[i] = body.size()
            body.write(0xA2) // array of 2 elements
            body.write(i + 1)
            body.write(i + 1)
        }
        offsets[levels - 1] = body.size()
        body.write(0x51) // ASCII string of 1 byte
        body.write('a'.code)

        val offsetTableOffset = body.size()
        for (off in offsets) {
            body.write(off)
        }

        val trailer = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN).apply {
            position(6)
            put(1) // offsetIntSize
            put(1) // objectRefSize
            putLong(levels.toLong())
            putLong(0L)
            putLong(offsetTableOffset.toLong())
        }
        body.write(trailer.array())

        val startedNanos = System.nanoTime()
        assertThrows(IllegalArgumentException::class.java) {
            BinaryPropertyList.decodeRootDictionary(body.toByteArray())
        }
        val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
        assertTrue("Expected DAG rejection in <1s, took ${elapsedMs}ms", elapsedMs < 1_000L)
    }

    @Test
    fun videoEnvelopeCodec_rejectsManifestLargerThan256KiB() {
        val oversized = ByteArray(VideoEnvelopeCodec.MAX_MANIFEST_BYTES + 1) { 0x41 }
        assertThrows(IllegalArgumentException::class.java) {
            VideoEnvelopeCodec.decodeManifest(oversized)
        }
        val header = VideoEnvelopeHeader(
            envelopeId = VideoEnvelopeCodec.envelopeIdFor(oversized),
            groupId = "g1",
            manifestBytes = oversized,
            manifestSignature = ByteArray(64),
        )
        assertThrows(DecryptionException::class.java) {
            codec.verifyHeader(header)
        }
    }

    // -------------------------------------------------------------------------
    // F043: Verify header & unwrap recipient key BEFORE accessing ciphertext
    // -------------------------------------------------------------------------

    @Test
    fun verifyAndUnwrapHeader_decryptsToFileAndZeroesKeyOnClose() {
        val senderSigning = PublicKeyCryptography.generateSigningKeyPair()
        val bobAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val payload = "authentic-video-bytes".toByteArray(Charsets.UTF_8)

        val sealed = codec.seal(
            videoBytes = payload,
            recipients = mapOf("bob" to bobAgreement.publicKey),
            senderSigningPrivateKey = senderSigning.privateKey,
            groupId = "group-1",
            notification = "",
            bindContext = true,
        )
        val header = VideoEnvelopeHeader(
            envelopeId = sealed.envelopeId,
            groupId = sealed.groupId,
            manifestBytes = sealed.manifestBytes,
            manifestSignature = sealed.manifestSignature,
        )

        val dest = File(tempFolder.newFolder("out"), "clip.mp4")
        val access = codec.verifyAndUnwrapHeader(
            header = header,
            recipientUid = "bob",
            recipientAgreementPrivateKey = bobAgreement.privateKey,
            senderSigningPublicKeys = listOf(senderSigning.publicKey),
        )
        val keyRef = access.keyBytes()
        assertTrue(keyRef.any { it != 0.toByte() })

        val persisted = access.use { verified ->
            codec.openCiphertextToFile(verified, sealed.ciphertext, dest)
        }
        assertEquals(sealed.envelopeId, persisted.envelopeId)
        assertArrayEquals(payload, dest.readBytes())
        // Symmetric key material must be scrubbed when access is closed.
        assertTrue(keyRef.all { it == 0.toByte() })
        assertThrows(IllegalStateException::class.java) {
            access.keyBytes()
        }
    }

    @Test
    fun verifyAndUnwrapHeader_rejectsWrongSignerAndWrongRecipientBeforeCiphertextAccess() {
        val senderSigning = PublicKeyCryptography.generateSigningKeyPair()
        val spoofedSigning = PublicKeyCryptography.generateSigningKeyPair()
        val bobAgreement = PublicKeyCryptography.generateAgreementKeyPair()
        val eveAgreement = PublicKeyCryptography.generateAgreementKeyPair()

        val sealed = codec.seal(
            videoBytes = "secret-video".toByteArray(Charsets.UTF_8),
            recipients = mapOf("bob" to bobAgreement.publicKey),
            senderSigningPrivateKey = senderSigning.privateKey,
            groupId = "group-1",
            notification = "",
            bindContext = true,
        )
        val header = VideoEnvelopeHeader(
            envelopeId = sealed.envelopeId,
            groupId = sealed.groupId,
            manifestBytes = sealed.manifestBytes,
            manifestSignature = sealed.manifestSignature,
        )

        // Wrong expected signer fails before ciphertext is ever needed.
        assertThrows(DecryptionException::class.java) {
            codec.verifyAndUnwrapHeader(
                header = header,
                recipientUid = "bob",
                recipientAgreementPrivateKey = bobAgreement.privateKey,
                senderSigningPublicKeys = listOf(spoofedSigning.publicKey),
            )
        }

        // Wrong recipient key (cannot unwrap Bob's packet) fails before ciphertext is ever needed.
        assertThrows(DecryptionException::class.java) {
            codec.verifyAndUnwrapHeader(
                header = header,
                recipientUid = "bob",
                recipientAgreementPrivateKey = eveAgreement.privateKey,
                senderSigningPublicKeys = listOf(senderSigning.publicKey),
            )
        }
    }
}
