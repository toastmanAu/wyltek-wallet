package com.wyltek.wallet.logo

import android.content.Context
import com.wyltek.wallet.feedback.KeyValueBlobs
import java.io.File
import java.io.FileOutputStream

sealed interface LogoStatus {
    object NotSent : LogoStatus
    object Waiting : LogoStatus
    data class OnTerminal(val sinceUnix: Long) : LogoStatus
}

/** Named blob files; the production class keeps them in app-private storage. */
interface LogoFiles {
    fun read(name: String): ByteArray?
    /** False when the bytes could not be stored completely; a failed write leaves no file under [name]. */
    fun write(name: String, bytes: ByteArray): Boolean
    fun delete(name: String)
}

/** Writes to a temp file, syncs, then renames, so a kill mid-write cannot leave a half blob under the real name. */
class DirLogoFiles(private val dir: File) : LogoFiles {
    constructor(context: Context) : this(File(context.filesDir, "logo"))

    override fun read(name: String): ByteArray? =
        try { File(dir, name).takeIf { it.isFile }?.readBytes() } catch (_: java.io.IOException) { null }

    override fun write(name: String, bytes: ByteArray): Boolean {
        val tmp = File(dir, "$name.tmp")
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (tmp.renameTo(File(dir, name))) true else { tmp.delete(); false }
        } catch (_: java.io.IOException) {
            tmp.delete(); false
        }
    }

    override fun delete(name: String) { File(dir, name).delete() }
}

private const val NONE = "none"
private const val KEY_ANNOUNCED = "logo_announced"
private const val KEY_HELD = "logo_held"
private const val KEY_HELD_TOKEN = "logo_held_token"
private const val KEY_SINCE = "logo_since"
private const val KEY_SINCE_FOR = "logo_since_for"
private val ID_RE = Regex("[0-9a-f]{16}")

/** The logo published to the terminal and what the terminal has said it holds. */
class LogoStore(private val files: LogoFiles, private val kv: KeyValueBlobs) {
    private fun fileFor(id: String) = "logo_$id.bin"

    /** 16 hex after [publish], "none" after [publishNone] and when nothing was ever published. */
    @Synchronized
    fun announced(): String = kv.load(KEY_ANNOUNCED) ?: NONE

    @Synchronized
    fun publish(blob: ByteArray): Boolean {
        if (!LogoBlob.isValid(blob)) return false
        val id = LogoBlob.id(blob)
        val previous = kv.load(KEY_ANNOUNCED)
        if (!files.write(fileFor(id), blob)) return false
        if (previous == id) return true // same logo again: the status stays as it is
        kv.store(KEY_ANNOUNCED, id)
        clearReport()
        if (previous != null && previous != NONE) files.delete(fileFor(previous))
        return true
    }

    @Synchronized
    fun publishNone() {
        val previous = kv.load(KEY_ANNOUNCED)
        if (previous == NONE) return
        kv.store(KEY_ANNOUNCED, NONE)
        clearReport()
        if (previous != null) files.delete(fileFor(previous))
    }

    /** The announced blob, only if it still hashes to the announced id. */
    @Synchronized
    fun publishedBlob(): ByteArray? {
        val id = announced()
        if (id == NONE) return null
        val bytes = files.read(fileFor(id)) ?: return null
        return bytes.takeIf { LogoBlob.id(it) == id }
    }

    /** A terminal's check-in said it holds [held], under pairing token [tokenId]. */
    @Synchronized
    fun terminalReported(held: String?, tokenId: String, nowUnix: Long) {
        if (held == null || (held != NONE && !ID_RE.matches(held))) return
        // The terminal reports every poll; write only what differs, so an unchanged report touches no storage.
        if (kv.load(KEY_HELD) != held) kv.store(KEY_HELD, held)
        if (kv.load(KEY_HELD_TOKEN) != tokenId) kv.store(KEY_HELD_TOKEN, tokenId)
        if (held != announced()) {
            if (kv.load(KEY_SINCE) != null) kv.delete(KEY_SINCE)
            if (kv.load(KEY_SINCE_FOR) != null) kv.delete(KEY_SINCE_FOR)
            return
        }
        val key = "$held|$tokenId"
        if (kv.load(KEY_SINCE_FOR) == key && kv.load(KEY_SINCE) != null) return
        kv.store(KEY_SINCE, nowUnix.toString())
        kv.store(KEY_SINCE_FOR, key)
    }

    @Synchronized
    fun status(currentTokenId: String?): LogoStatus {
        val announced = kv.load(KEY_ANNOUNCED) ?: return LogoStatus.NotSent
        if (currentTokenId == null) return LogoStatus.Waiting
        if (kv.load(KEY_HELD) != announced || kv.load(KEY_HELD_TOKEN) != currentTokenId) return LogoStatus.Waiting
        // The since time must belong to exactly this announcement and token (a torn write could leave another's).
        if (kv.load(KEY_SINCE_FOR) != "$announced|$currentTokenId") return LogoStatus.Waiting
        val since = kv.load(KEY_SINCE)?.toLongOrNull() ?: return LogoStatus.Waiting
        return LogoStatus.OnTerminal(since)
    }

    private fun clearReport() {
        for (k in listOf(KEY_HELD, KEY_HELD_TOKEN, KEY_SINCE, KEY_SINCE_FOR)) kv.delete(k)
    }
}
