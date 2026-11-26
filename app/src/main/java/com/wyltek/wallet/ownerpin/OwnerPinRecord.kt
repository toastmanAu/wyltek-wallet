package com.wyltek.wallet.ownerpin

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

sealed interface PinRule {
    data object Ok : PinRule
    data object NotSixDigits : PinRule
    data object TooSimple : PinRule
}

private val WEAK = setOf("123456", "654321")

/** Six ASCII digits, and not six equal digits or a plain run. ASCII only: the terminal keypad has no other digits. */
fun checkOwnerPin(pin: String): PinRule {
    if (pin.length != 6 || !pin.all { it in '0'..'9' }) return PinRule.NotSixDigits
    if (pin.all { it == pin[0] } || pin in WEAK) return PinRule.TooSimple
    return PinRule.Ok
}

/**
 * The 60-byte record the terminal stores instead of the PIN (little-endian):
 * "BBPN", version 1, 3 reserved zero bytes, iters u32, salt 16, PBKDF2-HMAC-SHA256 hash 32.
 */
object OwnerPinRecord {
    const val BYTES = 60
    const val ITERS = 1000
    private const val SALT_BYTES = 16
    private const val HASH_BYTES = 32

    fun encode(pin: String, salt: ByteArray, iters: Int = ITERS): ByteArray {
        require(checkOwnerPin(pin) == PinRule.Ok) { "invalid PIN" }
        require(salt.size == SALT_BYTES) { "salt must be 16 bytes" }
        require(iters in 1000..10000) { "iters out of range" }
        val hash = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(pin.toCharArray(), salt, iters, HASH_BYTES * 8)).encoded
        val out = ByteArray(BYTES)
        "BBPN".forEachIndexed { i, c -> out[i] = c.code.toByte() }
        out[4] = 1
        le32(out, 8, iters)
        salt.copyInto(out, 12)
        hash.copyInto(out, 12 + SALT_BYTES)
        return out
    }

    /** First 16 lower-case hex of SHA-256("bbpin1" || salt || iters LE || hash). */
    fun idOf(record: ByteArray): String {
        require(record.size == BYTES) { "record must be 60 bytes" }
        val md = MessageDigest.getInstance("SHA-256")
        md.update("bbpin1".toByteArray(Charsets.US_ASCII))
        md.update(record, 12, SALT_BYTES)
        md.update(record, 8, 4)
        md.update(record, 12 + SALT_BYTES, HASH_BYTES)
        return md.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    private fun le32(b: ByteArray, at: Int, v: Int) {
        for (i in 0 until 4) b[at + i] = (v ushr (8 * i)).toByte()
    }
}
