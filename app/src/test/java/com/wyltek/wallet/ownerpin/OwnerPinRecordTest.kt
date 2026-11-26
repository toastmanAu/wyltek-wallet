package com.wyltek.wallet.ownerpin

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OwnerPinRecordTest {
    private val salt = ByteArray(16) { it.toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun sharedVectorRecordAndId() {
        val rec = OwnerPinRecord.encode("482915", salt, 1000)
        assertEquals(
            "4242504e01000000e8030000000102030405060708090a0b0c0d0e0f457849cec2fbbef4ff72b363da5f883a0384c67cd642c67f74ca85fc3cc48a83",
            hex(rec)
        )
        assertEquals(OwnerPinRecord.BYTES, rec.size)
        assertEquals("4eb62e1a696d8fb8", OwnerPinRecord.idOf(rec))
    }

    @Test fun defaultItersIsOneThousand() {
        assertArrayEquals(OwnerPinRecord.encode("482915", salt, 1000), OwnerPinRecord.encode("482915", salt))
    }

    @Test fun rejectsBadPinAndSalt() {
        for (pin in listOf("48291", "4829150", "48291a", "")) {
            try { OwnerPinRecord.encode(pin, salt); fail("accepted $pin") } catch (_: IllegalArgumentException) {}
        }
        try { OwnerPinRecord.encode("482915", ByteArray(15)); fail("short salt") } catch (_: IllegalArgumentException) {}
    }

    @Test fun checkRuleTable() {
        assertEquals(PinRule.Ok, checkOwnerPin("482915"))
        for (p in listOf("48291", "4829150", "48291a", "")) assertEquals(p, PinRule.NotSixDigits, checkOwnerPin(p))
        for (p in listOf("000000", "777777", "123456", "654321")) assertEquals(p, PinRule.TooSimple, checkOwnerPin(p))
        // Arabic-Indic digits are digits to Unicode but not to the terminal's keypad.
        assertEquals(PinRule.NotSixDigits, checkOwnerPin("٤٨٢٩١٥"))
        assertTrue(hex(OwnerPinRecord.encode("482915", salt)).isNotEmpty())
    }
}
