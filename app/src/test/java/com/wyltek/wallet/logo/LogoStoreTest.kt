package com.wyltek.wallet.logo

import com.wyltek.wallet.feedback.KeyValueBlobs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private class MemKv : KeyValueBlobs {
    val m = mutableMapOf<String, String>()
    override fun load(key: String) = m[key]
    override fun store(key: String, value: String) { m[key] = value }
    override fun delete(key: String) { m.remove(key) }
}

private class CountingKv : KeyValueBlobs {
    val m = mutableMapOf<String, String>()
    var writes = 0
    override fun load(key: String) = m[key]
    override fun store(key: String, value: String) { writes++; m[key] = value }
    override fun delete(key: String) { writes++; m.remove(key) }
}

private class MemFiles : LogoFiles {
    val m = mutableMapOf<String, ByteArray>()
    var failWrites = false
    override fun read(name: String) = m[name]
    override fun write(name: String, bytes: ByteArray): Boolean {
        if (failWrites) return false
        m[name] = bytes.copyOf(); return true
    }
    override fun delete(name: String) { m.remove(name) }
    override fun list() = m.keys.toList()
}

private class FailingStoreKv(val inner: MemKv) : KeyValueBlobs {
    var failStores = false
    override fun load(key: String) = inner.load(key)
    override fun store(key: String, value: String) { if (failStores) throw IllegalStateException("disk"); inner.store(key, value) }
    override fun delete(key: String) = inner.delete(key)
}

class LogoStoreTest {
    private val files = MemFiles()
    private val kv = MemKv()
    private fun store() = LogoStore(files, kv)

    private fun blob(first: Int = 0x80): ByteArray = LogoBlob.assemble(
        ByteArray(34560).also { it[0] = 0x00; it[1] = 0xF8.toByte() },
        ByteArray(48 * 8).also { it[0] = first.toByte() }
    )
    private val vectorId = "31db27e4366f8d40"

    @Test fun `fresh store is NotSent and announces none`() {
        val s = store()
        assertEquals(LogoStatus.NotSent, s.status("t1"))
        assertEquals("none", s.announced())
        assertNull(s.publishedBlob())
    }

    @Test fun `publish announces the id and keeps the blob`() {
        val s = store()
        assertEquals(true, s.publish(blob()))
        assertEquals(vectorId, s.announced())
        assertArrayEquals(blob(), s.publishedBlob())
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `report of another id keeps Waiting`() {
        val s = store(); s.publish(blob())
        s.terminalReported("0123456789abcdef", "t1", 100)
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `report of the announced id is OnTerminal and the first time is kept`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
        s.terminalReported(vectorId, "t1", 200)
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
    }

    @Test fun `status under another token id is Waiting`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        assertEquals(LogoStatus.Waiting, s.status("t2"))
        assertEquals(LogoStatus.Waiting, s.status(null))
    }

    @Test fun `a re-pairing report under a new token restarts the since time`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        s.terminalReported(vectorId, "t2", 300)
        assertEquals(LogoStatus.OnTerminal(300), s.status("t2"))
    }

    @Test fun `publishNone then a none report is OnTerminal`() {
        val s = store(); s.publish(blob()); s.publishNone()
        assertEquals("none", s.announced())
        assertNull(s.publishedBlob())
        assertEquals(LogoStatus.Waiting, s.status("t1"))
        s.terminalReported("none", "t1", 50)
        assertEquals(LogoStatus.OnTerminal(50), s.status("t1"))
    }

    @Test fun `publishNone alone is Waiting not NotSent`() {
        val s = store(); s.publishNone()
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `a new publish clears the since time`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        assertEquals(true, s.publish(blob(0x40)))
        assertEquals(LogoStatus.Waiting, s.status("t1"))
        s.terminalReported(vectorId, "t1", 200)
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `publishing the identical blob again keeps the status`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        assertEquals(true, s.publish(blob()))
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
    }

    @Test fun `a malformed held value is ignored`() {
        val s = store(); s.publish(blob())
        for (bad in listOf(null, "", "NONE", "31DB27E4366F8D40", "31db27e4366f8d4", "31db27e4366f8d40a", "zzzzzzzzzzzzzzzz")) {
            s.terminalReported(bad, "t1", 100)
            assertEquals("held=$bad", LogoStatus.Waiting, s.status("t1"))
        }
    }

    @Test fun `a malformed report does not disturb a recorded good one`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        for (bad in listOf(null, "", "NONE", "zzzzzzzzzzzzzzzz", vectorId.uppercase(), vectorId.dropLast(1), vectorId + "0")) s.terminalReported(bad, "t1", 150)
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
    }

    @Test fun `a report of another id then the announced id again restarts the since time`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        s.terminalReported("0123456789abcdef", "t1", 150)
        assertEquals(LogoStatus.Waiting, s.status("t1"))
        s.terminalReported(vectorId, "t1", 200)
        assertEquals(LogoStatus.OnTerminal(200), s.status("t1"))
    }

    @Test fun `republishing an earlier logo does not resurrect its old report`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        s.publish(blob(0x40))
        s.publish(blob())
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `publishNone then republishing the earlier logo does not resurrect its old report`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        s.publishNone()
        s.publish(blob())
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }


    @Test fun `a none report from before any announcement does not count once none is announced`() {
        val s = store()
        s.terminalReported("none", "t1", 5)
        assertEquals(LogoStatus.NotSent, s.status("t1"))
        s.publishNone()
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `a since time that belongs to another token is not reported`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        kv.m["logo_held_token"] = "t2" // torn write: the held record moved on, the since record did not
        assertEquals(LogoStatus.Waiting, s.status("t2"))
    }

    @Test fun `a since time that belongs to another announcement is not reported`() {
        val s = store(); s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        kv.m["logo_since_for"] = "0123456789abcdef|t1"
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }

    @Test fun `publish of a 10 byte array returns false and changes nothing`() {
        val s = store(); s.publish(blob())
        assertEquals(false, s.publish(ByteArray(10)))
        assertEquals(vectorId, s.announced())
        assertArrayEquals(blob(), s.publishedBlob())
    }

    @Test fun `a failed write returns false and leaves the previous logo announced`() {
        val s = store(); s.publish(blob())
        files.failWrites = true
        assertEquals(false, s.publish(blob(0x40)))
        assertEquals(vectorId, s.announced())
        assertArrayEquals(blob(), s.publishedBlob())
    }

    @Test fun `publishedBlob is null when the file no longer hashes to the id`() {
        val s = store(); s.publish(blob())
        val name = files.m.keys.single()
        files.m[name] = blob(0x40)
        assertNull(s.publishedBlob())
    }

    @Test fun `publishing a new logo removes the old file`() {
        val s = store(); s.publish(blob()); s.publish(blob(0x40))
        assertEquals(1, files.m.size)
    }

    @Test fun `publishNone announces none and serves no blob`() {
        val s = store(); s.publish(blob()); s.publishNone()
        assertEquals("none", s.announced())
        assertNull(s.publishedBlob())
    }

    @Test fun `publish A then B leaves only B's file`() {
        val s = store(); s.publish(blob()); s.publish(blob(0x40))
        assertEquals(setOf("logo_${LogoBlob.id(blob(0x40))}.bin"), files.m.keys)
    }

    @Test fun `a publish removes an orphan logo file`() {
        files.m["logo_deadbeefdeadbeef.bin"] = ByteArray(3)
        val s = store(); s.publish(blob())
        assertEquals(setOf("logo_$vectorId.bin"), files.m.keys)
    }

    @Test fun `publishing the same logo again also sweeps orphans`() {
        val s = store(); s.publish(blob())
        files.m["logo_deadbeefdeadbeef.bin"] = ByteArray(3)
        s.publish(blob())
        assertEquals(setOf("logo_$vectorId.bin"), files.m.keys)
    }

    @Test fun `nothing is deleted when the id record was not written`() {
        val fkv = FailingStoreKv(kv)
        val s = LogoStore(files, fkv); s.publish(blob())
        fkv.failStores = true
        try { s.publish(blob(0x40)) } catch (_: IllegalStateException) {}
        assertEquals(vectorId, s.announced())
        assertEquals(true, files.m.containsKey("logo_$vectorId.bin"))
    }

    @Test fun `hasAnnouncedLogo is false for none and for nothing, true after publish`() {
        val s = store()
        assertEquals(false, s.hasAnnouncedLogo())
        s.publish(blob()); assertEquals(true, s.hasAnnouncedLogo())
        s.publishNone(); assertEquals(false, s.hasAnnouncedLogo())
    }

    @Test fun `announced keeps throwing when storage cannot be read, never answering none`() {
        val s = LogoStore(files, object : KeyValueBlobs {
            override fun load(key: String): String? = throw SecurityException("cannot decrypt")
            override fun store(key: String, value: String) {}
            override fun delete(key: String) {}
        })
        assertEquals("threw", try { s.announced() } catch (_: SecurityException) { "threw" })
    }

    @Test fun `state survives a new store over the same storage`() {
        store().apply { publish(blob()); terminalReported(vectorId, "t1", 100) }
        val s = store()
        assertEquals(vectorId, s.announced())
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
    }

    @Test fun `an identical consecutive report writes nothing`() {
        val ckv = CountingKv()
        val s = LogoStore(files, ckv)
        s.publish(blob())
        s.terminalReported(vectorId, "t1", 100)
        val after = ckv.writes
        s.terminalReported(vectorId, "t1", 130)
        assertEquals(after, ckv.writes)
        assertEquals(LogoStatus.OnTerminal(100), s.status("t1"))
    }

    @Test fun `an identical report of a stale id writes nothing`() {
        val ckv = CountingKv()
        val s = LogoStore(files, ckv)
        s.publish(blob())
        s.terminalReported("0000000000000000", "t1", 100)
        val after = ckv.writes
        s.terminalReported("0000000000000000", "t1", 130)
        assertEquals(after, ckv.writes)
        assertEquals(LogoStatus.Waiting, s.status("t1"))
    }
}
