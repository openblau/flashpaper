package com.joeblau.flashpaper.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pack 3 model invariant regressions:
 * - F073: PhoneMembership.settled normalizes UUID group IDs to canonical lowercase.
 * - F204: Overflow-safe PhoneMembership.expired and MAX_GENERATION bound.
 * - F205: PhonePairingIdentity.isValidPublicKey rejects all 14 RFC 7748 Curve25519 low-order points.
 */
class Pack3ModelInvariantsTest {

    @Test
    fun `F073 settled normalizes uppercase UUID group ids to canonical lowercase`() {
        val upper = "12345678-ABCD-4000-8000-000000000002"
        val row = PhoneMembership(
            group = upper,
            title = "Crew",
            peer = "peer1",
            owned = true,
            generation = 1_000L,
            state = PhoneMembership.State.INVITED,
        )
        val settled = row.settled(now = 2_000L)
        assertEquals(upper.lowercase(), settled.group)
        assertEquals(1_000L, settled.firstSeen)
        assertFalse(settled.lapsed)
    }

    @Test
    fun `F204 closed expiry check does not overflow near Long MAX_VALUE`() {
        val hugeClosed = PhoneMembership(
            group = "12345678-abcd-4000-8000-000000000002",
            title = "Crew",
            peer = "peer1",
            owned = false,
            generation = Long.MAX_VALUE,
            state = PhoneMembership.State.CLOSED,
        )
        // Before F204 fix, generation + PENDING_WINDOW_MS wrapped negative and reported expired = true.
        assertFalse(hugeClosed.expired(now = 1_800_000_000_000L))
        assertFalse(hugeClosed.expired(now = Long.MAX_VALUE))

        val maxBounded = hugeClosed.copy(generation = PhoneMembership.MAX_GENERATION)
        assertFalse(maxBounded.expired(now = 1_800_000_000_000L))
        assertTrue(
            hugeClosed.copy(generation = 1_000L).expired(now = 1_000L + PhoneMembership.PENDING_WINDOW_MS + 1L),
        )
        assertFalse(
            hugeClosed.copy(generation = 1_000L).expired(now = 1_000L + PhoneMembership.PENDING_WINDOW_MS),
        )
    }

    @Test
    fun `F205 isValidPublicKey rejects all RFC 7748 Curve25519 low-order points with bit 255 clear or set`() {
        val lowOrderMasked = listOf(
            // 0
            ByteArray(32),
            // 1
            ByteArray(32).also { it[0] = 1 },
            // 325606250916557431795983626356110631294008115727848805560023387167927233504
            hexToBytes("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"),
            // 39382357235489614581723060781553021112529911719440698176882885853963445705823
            hexToBytes("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
            // p - 1
            hexToBytes("ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
            // p
            hexToBytes("edffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
            // p + 1
            hexToBytes("eeffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f"),
        )
        for (point in lowOrderMasked) {
            assertFalse("Expected masked low-order point rejected", PhonePairingIdentity.isValidPublicKey(point))
            val highBitSet = point.copyOf().also { it[31] = (it[31].toInt() or 0x80).toByte() }
            assertFalse("Expected bit-255-set low-order point rejected", PhonePairingIdentity.isValidPublicKey(highBitSet))
        }
        val valid = ByteArray(32) { (it + 1).toByte() }
        assertTrue(PhonePairingIdentity.isValidPublicKey(valid))
    }

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
