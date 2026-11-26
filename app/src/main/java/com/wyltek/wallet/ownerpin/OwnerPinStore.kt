package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.feedback.KeyValueBlobs

sealed interface OwnerPinStatus {
    data object NotSet : OwnerPinStatus
    data object Waiting : OwnerPinStatus
    data class OnTerminal(val sinceUnix: Long) : OwnerPinStatus
    data object NotOnTerminal : OwnerPinStatus
}

/** What is stored, told apart: nothing at all is not the same as something present but unusable. */
enum class PinPresence { Absent, Present, Damaged }

/** PIN and record as ONE value, "<6 digits>|<120 hex>", so a single write changes both or neither. */
private const val KEY_STATE = "opin_state"
/** "<since>|<held id>|<token id>" as one value, for the same reason. */
private const val KEY_REPORT = "opin_report"
private val ID_RE = Regex("[0-9a-f]{16}")
/** "On the terminal" lasts this long after the last matching check-in (the terminal checks in about once a minute). */
const val OPIN_ON_TERMINAL_FRESH_SECONDS = 120L

/**
 * The owner PIN and its terminal record. [kv] must be the encrypted store: the digits live only there, and are
 * never logged. Storage failures throw, so a failed write is never reported as "set".
 */
class OwnerPinStore(private val kv: KeyValueBlobs, private val random: (Int) -> ByteArray) {

    /**
     * When the terminal last checked in holding the stored report's id under its token (every matching check-in makes
     * the report that id and token, and any other report clears it). Memory only, no disk write per check-in, so after
     * a restart the status reads Waiting until the next matching check-in.
     */
    private var lastMatchUnix: Long? = null

    /** True only when the stored state is whole (valid PIN, 60-byte record). */
    @Synchronized
    fun hasPin(): Boolean = state() != null

    /** [PinPresence.Damaged]: a value is stored but is not a whole PIN and record. Never treat that as "no PIN". */
    @Synchronized
    fun presence(): PinPresence = when {
        kv.load(KEY_STATE) == null -> PinPresence.Absent
        state() != null -> PinPresence.Present
        else -> PinPresence.Damaged
    }

    /** For display behind the unlock prompt. */
    @Synchronized
    fun pin(): String? = state()?.first

    /** Id of the announced record (derived from the record), or null (no header is sent then). */
    @Synchronized
    fun announced(): String? = state()?.second?.let { OwnerPinRecord.idOf(it) }

    @Synchronized
    fun record(): ByteArray? = state()?.second

    /** False when [pin] breaks the rules (nothing written). Fresh salt every time, so the id changes too. */
    @Synchronized
    fun setPin(pin: String): Boolean {
        if (checkOwnerPin(pin) != PinRule.Ok) return false
        val record = OwnerPinRecord.encode(pin, random(16))
        // Report first: if the state write then fails the old PIN stays, and a lost report only reads as Waiting.
        clearReport()
        kv.storeDurably(KEY_STATE, "$pin|${hex(record)}")
        return true
    }

    /** A terminal's check-in said it holds [held] (null = no header) under pairing token [tokenId]. */
    @Synchronized
    fun terminalReported(held: String?, tokenId: String, nowUnix: Long) {
        if (held == null) return
        val announced = announced() ?: return
        if (!ID_RE.matches(held) || held != announced) { clearReport(); return }
        // Same id under the same token again: the first time it became true stays.
        val current = report()
        if (current == null || current.second != held || current.third != tokenId) kv.store(KEY_REPORT, "$nowUnix|$held|$tokenId")
        lastMatchUnix = nowUnix
    }

    /**
     * OnTerminal only while the terminal keeps checking in with the announced id under [currentTokenId]: the last
     * matching check-in must be at most [OPIN_ON_TERMINAL_FRESH_SECONDS] before [nowUnix]. Its "since" is the first
     * time that became true for this id and token.
     */
    @Synchronized
    fun status(currentTokenId: String?, nowUnix: Long): OwnerPinStatus {
        val announced = announced() ?: return OwnerPinStatus.NotSet
        if (currentTokenId == null) return OwnerPinStatus.NotOnTerminal
        val (since, held, token) = report() ?: return OwnerPinStatus.Waiting
        if (held != announced || token != currentTokenId) return OwnerPinStatus.Waiting
        // A terminal that stopped checking in (token forgotten, reflashed, reset) no longer counts as holding it.
        val seen = lastMatchUnix ?: return OwnerPinStatus.Waiting
        if (nowUnix - seen !in 0..OPIN_ON_TERMINAL_FRESH_SECONDS) return OwnerPinStatus.Waiting
        return OwnerPinStatus.OnTerminal(since)
    }

    /** The PIN and its record, only when the stored value is whole. */
    private fun state(): Pair<String, ByteArray>? {
        val v = kv.load(KEY_STATE) ?: return null
        val parts = v.split('|')
        if (parts.size != 2 || checkOwnerPin(parts[0]) != PinRule.Ok) return null
        val h = parts[1]
        if (h.length != OwnerPinRecord.BYTES * 2 || !h.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val rec = ByteArray(OwnerPinRecord.BYTES) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return parts[0] to rec
    }

    private fun report(): Triple<Long, String, String>? {
        val parts = (kv.load(KEY_REPORT) ?: return null).split('|', limit = 3)
        if (parts.size != 3) return null
        return Triple(parts[0].toLongOrNull() ?: return null, parts[1], parts[2])
    }

    private fun clearReport() { kv.delete(KEY_REPORT) }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
}
