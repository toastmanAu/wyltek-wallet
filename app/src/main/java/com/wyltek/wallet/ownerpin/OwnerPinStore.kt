package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.feedback.KeyValueBlobs

sealed interface OwnerPinStatus {
    data object NotSet : OwnerPinStatus
    data object Waiting : OwnerPinStatus
    data class OnTerminal(val sinceUnix: Long) : OwnerPinStatus
    data object NotOnTerminal : OwnerPinStatus
}

private const val KEY_PIN = "opin_pin"
private const val KEY_RECORD = "opin_record"
private const val KEY_ANNOUNCED = "opin_announced"
private const val KEY_SINCE = "opin_since"
private const val KEY_SINCE_FOR = "opin_since_for"
private val ID_RE = Regex("[0-9a-f]{16}")

/**
 * The owner PIN and its terminal record. [kv] must be the encrypted store: the digits live only there, and are
 * never logged. Storage failures throw, so a failed write is never reported as "set".
 */
class OwnerPinStore(private val kv: KeyValueBlobs, private val random: (Int) -> ByteArray) {

    /** True only when the PIN, its record and its id are all present (a torn write reads as no PIN). */
    @Synchronized
    fun hasPin(): Boolean = pinOrNull() != null

    /** For display behind the unlock prompt. */
    @Synchronized
    fun pin(): String? = pinOrNull()

    /** Id of the announced record, or null (no header is sent then). */
    @Synchronized
    fun announced(): String? = if (pinOrNull() != null) kv.load(KEY_ANNOUNCED) else null

    @Synchronized
    fun record(): ByteArray? = if (pinOrNull() != null) recordOrNull() else null

    /** False when [pin] breaks the rules (nothing written). Fresh salt every time, so the id changes too. */
    @Synchronized
    fun setPin(pin: String): Boolean {
        if (checkOwnerPin(pin) != PinRule.Ok) return false
        val record = OwnerPinRecord.encode(pin, random(16))
        // The id goes last: until it lands, hasPin() stays false for a first PIN and the old id for a change.
        kv.store(KEY_RECORD, hex(record))
        kv.store(KEY_PIN, pin)
        kv.store(KEY_ANNOUNCED, OwnerPinRecord.idOf(record))
        clearReport()
        return true
    }

    /** A terminal's check-in said it holds [held] (null = no header) under pairing token [tokenId]. */
    @Synchronized
    fun terminalReported(held: String?, tokenId: String, nowUnix: Long) {
        if (held == null) return
        val announced = announced()
        if (announced == null) return
        if (!ID_RE.matches(held) || held != announced) { clearReport(); return }
        val key = "$held|$tokenId"
        // Same id under the same token again: the first time it became true stays.
        if (kv.load(KEY_SINCE_FOR) == key && kv.load(KEY_SINCE) != null) return
        clearReport()
        kv.store(KEY_SINCE, nowUnix.toString())
        kv.store(KEY_SINCE_FOR, key)
    }

    @Synchronized
    fun status(currentTokenId: String?): OwnerPinStatus {
        val announced = announced() ?: return OwnerPinStatus.NotSet
        if (currentTokenId == null) return OwnerPinStatus.NotOnTerminal
        if (kv.load(KEY_SINCE_FOR) != "$announced|$currentTokenId") return OwnerPinStatus.Waiting
        val since = kv.load(KEY_SINCE)?.toLongOrNull() ?: return OwnerPinStatus.Waiting
        return OwnerPinStatus.OnTerminal(since)
    }

    private fun pinOrNull(): String? {
        val pin = kv.load(KEY_PIN) ?: return null
        if (kv.load(KEY_ANNOUNCED) == null || recordOrNull() == null) return null
        return pin
    }

    private fun recordOrNull(): ByteArray? {
        val h = kv.load(KEY_RECORD) ?: return null
        if (h.length != OwnerPinRecord.BYTES * 2) return null
        return try { ByteArray(OwnerPinRecord.BYTES) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
        catch (_: NumberFormatException) { null }
    }

    private fun clearReport() {
        for (k in listOf(KEY_SINCE, KEY_SINCE_FOR)) kv.delete(k)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
