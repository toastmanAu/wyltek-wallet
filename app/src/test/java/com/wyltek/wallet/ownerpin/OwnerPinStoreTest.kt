package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.feedback.KeyValueBlobs
import java.security.SecureRandom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private class MemKv : KeyValueBlobs {
    val m = mutableMapOf<String, String>()
    var failDurable = false
    /** Writes (any kind) allowed before every further write throws; -1 = unlimited. */
    var writesLeft = -1
    override fun load(key: String) = m[key]
    private fun spend() { if (writesLeft == 0) throw IllegalStateException("disk"); if (writesLeft > 0) writesLeft-- }
    override fun store(key: String, value: String) { spend(); m[key] = value }
    override fun storeDurably(key: String, value: String) {
        if (failDurable) throw IllegalStateException("disk")
        store(key, value)
    }
    override fun delete(key: String) { m.remove(key) }
}

class OwnerPinStoreTest {
    private val kv = MemKv()
    private val rnd = SecureRandom()
    private fun store(random: (Int) -> ByteArray = { n -> ByteArray(n).also(rnd::nextBytes) }) = OwnerPinStore(kv, random)
    private val fixedSalt = { n: Int -> ByteArray(n) { it.toByte() } }

    @Test fun emptyStore() {
        val s = store()
        assertFalse(s.hasPin()); assertNull(s.pin()); assertNull(s.announced()); assertNull(s.record())
        assertEquals(OwnerPinStatus.NotSet, s.status("tok", 0))
        assertEquals(OwnerPinStatus.NotSet, s.status(null, 0))
    }

    @Test fun setPinWritesPinRecordAndId() {
        val s = store(fixedSalt)
        assertTrue(s.setPin("482915"))
        assertTrue(s.hasPin()); assertEquals("482915", s.pin())
        assertEquals("4eb62e1a696d8fb8", s.announced())
        assertEquals(OwnerPinRecord.BYTES, s.record()!!.size)
        assertEquals(s.announced(), OwnerPinRecord.idOf(s.record()!!))
    }

    @Test fun setPinRefusesBadPinsAndWritesNothing() {
        val s = store()
        for (p in listOf("48291", "4829150", "48291a", "", "000000", "123456", "654321", "777777")) {
            assertFalse(p, s.setPin(p))
        }
        assertTrue(kv.m.isEmpty())
        assertFalse(s.hasPin())
    }

    @Test fun refusedPinKeepsTheOldOne() {
        val s = store(); s.setPin("482915"); val id = s.announced()
        assertFalse(s.setPin("111111"))
        assertEquals("482915", s.pin()); assertEquals(id, s.announced())
    }

    @Test fun samePinTwiceGivesDifferentSaltsAndIds() {
        val s = store()
        s.setPin("482915"); val r1 = s.record()!!; val id1 = s.announced()
        s.setPin("482915"); val r2 = s.record()!!; val id2 = s.announced()
        assertNotEquals(r1.copyOfRange(12, 28).toList(), r2.copyOfRange(12, 28).toList())
        assertNotEquals(id1, id2)
    }

    @Test fun failedDurableWriteThrowsAndNeverReportsSet() {
        val s = store()
        kv.failDurable = true // a plain store() would not fail: setPin must use the durable write
        try { s.setPin("482915"); fail("should throw") } catch (_: IllegalStateException) {}
        kv.failDurable = false
        assertFalse(s.hasPin()); assertNull(s.announced())
    }

    @Test fun failedChangeLeavesOldPinRecordAndIdAgreeing() {
        for (left in 0..3) {
            kv.m.clear(); kv.writesLeft = -1
            val s = store(); s.setPin("482915")
            s.terminalReported(s.announced(), "tok", 5)
            val pin = s.pin(); val rec = s.record()!!.toList(); val id = s.announced()
            kv.writesLeft = left
            try { s.setPin("593721") } catch (_: IllegalStateException) {}
            kv.writesLeft = -1
            val newState = s.pin() == "593721"
            if (newState) { // the write landed: all three read the new PIN together
                assertEquals(OwnerPinRecord.idOf(s.record()!!), s.announced())
                assertNotEquals(id, s.announced())
            } else {
                assertEquals("left=$left", pin, s.pin()); assertEquals(rec, s.record()!!.toList()); assertEquals(id, s.announced())
            }
        }
    }

    @Test fun tornOrCorruptStateReadsAsNoPin() {
        val s = store(); s.setPin("482915")
        val good = kv.m["opin_state"]!!
        for (bad in listOf(good.dropLast(2), good + "00", good.replace("|", ""), "482915", "111111|" + good.substringAfter('|'),
                good.substring(0, 20) + "zz" + good.substring(22))) {
            kv.m["opin_state"] = bad
            assertFalse(bad, s.hasPin()); assertNull(s.pin()); assertNull(s.record()); assertNull(s.announced())
            assertEquals(OwnerPinStatus.NotSet, s.status("tok", 0))
        }
    }

    @Test fun noTokenIsNotOnTerminal() {
        val s = store(); s.setPin("482915")
        assertEquals(OwnerPinStatus.NotOnTerminal, s.status(null, 0))
    }

    @Test fun waitingUntilTerminalReportsAnnouncedId() {
        val s = store(); s.setPin("482915")
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 99))
        s.terminalReported("0000000000000000", "tok", 100)
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 100))
        s.terminalReported("none", "tok", 101)
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 101))
        s.terminalReported(s.announced(), "tok", 102)
        assertEquals(OwnerPinStatus.OnTerminal(102), s.status("tok", 102))
    }

    @Test fun sinceDoesNotMoveOnLaterCheckIns() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 102)
        s.terminalReported(s.announced(), "tok", 500)
        assertEquals(OwnerPinStatus.OnTerminal(102), s.status("tok", 500))
    }

    @Test fun tokenChangedDropsToWaiting() { // Review Focus 5
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tokA", 102)
        assertEquals(OwnerPinStatus.OnTerminal(102), s.status("tokA", 102))
        assertEquals(OwnerPinStatus.Waiting, s.status("tokB", 102))
        // The new token reporting starts a fresh since, and the old token's report is gone.
        s.terminalReported(s.announced(), "tokB", 900)
        assertEquals(OwnerPinStatus.OnTerminal(900), s.status("tokB", 900))
        assertEquals(OwnerPinStatus.Waiting, s.status("tokA", 900))
    }

    @Test fun reportUnderDifferentTokenClearsTheOldReport() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tokA", 102)
        s.terminalReported("0000000000000000", "tokB", 200)
        assertEquals(OwnerPinStatus.Waiting, s.status("tokA", 200))
        assertEquals(OwnerPinStatus.Waiting, s.status("tokB", 200))
    }

    @Test fun noneOrMalformedHeldClearsTheReport() {
        val s = store(); s.setPin("482915")
        for (bad in listOf("none", "XYZ", "ABCDEF0123456789", "4eb62e1a696d8fb")) {
            s.terminalReported(s.announced(), "tok", 102)
            assertEquals(OwnerPinStatus.OnTerminal(102), s.status("tok", 102))
            s.terminalReported(bad, "tok", 103)
            assertEquals(bad, OwnerPinStatus.Waiting, s.status("tok", 103))
        }
    }

    @Test fun absentHeaderDoesNothing() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 102)
        s.terminalReported(null, "tok", 200)
        assertEquals(OwnerPinStatus.OnTerminal(102), s.status("tok", 200))
    }

    @Test fun reportWithoutPinRecordsNothing() {
        val s = store()
        s.terminalReported("4eb62e1a696d8fb8", "tok", 1)
        assertTrue(kv.m.isEmpty())
    }

    @Test fun setPinClearsTheReport() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 102)
        s.setPin("482915")
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 102))
        // Even if the terminal re-reports the OLD id, it is not the new announced id.
        s.terminalReported("4eb62e1a696d8fb8", "tok", 300)
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 300))
    }

    @Test fun setPinClearsTheReportEvenWhenTheIdComesBackTheSame() {
        val s = store(fixedSalt); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 102)
        s.setPin("482915") // same salt: same record and id, but the terminal has not fetched it
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 102))
    }

    @Test fun presence_tellsAbsentFromDamagedFromPresent() {
        val s = store()
        assertEquals(PinPresence.Absent, s.presence())
        kv.m["opin_state"] = "garbage"
        assertEquals(PinPresence.Damaged, s.presence())
        assertFalse(s.hasPin())
        s.setPin("482915")
        assertEquals(PinPresence.Present, s.presence())
    }

    // ── The report expires (final review I2) ─────────────────────────────────

    @Test fun freshReportIsOnTerminal() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 1000)
        assertEquals(OwnerPinStatus.OnTerminal(1000), s.status("tok", 1000))
        assertEquals(OwnerPinStatus.OnTerminal(1000), s.status("tok", 1120))
    }

    @Test fun noMatchingCheckInFor121SecondsReadsWaiting() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 1000)
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 1121))
    }

    @Test fun aLaterMatchingCheckInIsOnTerminalAgainWithTheOriginalSince() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 1000)
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 1500))
        s.terminalReported(s.announced(), "tok", 1600)
        assertEquals(OwnerPinStatus.OnTerminal(1000), s.status("tok", 1600))
        assertEquals(OwnerPinStatus.OnTerminal(1000), s.status("tok", 1720))
        assertEquals(OwnerPinStatus.Waiting, s.status("tok", 1721))
    }

    @Test fun aTokenChangeReadsWaitingEvenWhileTheCheckInIsFresh() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tokA", 1000)
        assertEquals(OwnerPinStatus.Waiting, s.status("tokB", 1001))
    }

    @Test fun aCheckInUnderAnotherTokenDoesNotKeepTheOldOneFresh() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tokA", 1000)
        s.terminalReported(s.announced(), "tokB", 1100)
        assertEquals(OwnerPinStatus.Waiting, s.status("tokA", 1100))
        assertEquals(OwnerPinStatus.OnTerminal(1100), s.status("tokB", 1100))
    }

    @Test fun afterARestartTheStoredReportReadsWaitingUntilTheFirstMatchingCheckIn() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 1000)
        val restarted = OwnerPinStore(kv) { n -> ByteArray(n) } // same disk, fresh process
        assertEquals(OwnerPinStatus.Waiting, restarted.status("tok", 1001))
        restarted.terminalReported(restarted.announced(), "tok", 1030)
        assertEquals(OwnerPinStatus.OnTerminal(1000), restarted.status("tok", 1030))
    }

    @Test fun matchingCheckInsDoNotWriteToDisk() {
        val s = store(); s.setPin("482915")
        s.terminalReported(s.announced(), "tok", 1000)
        kv.writesLeft = 0 // any further write would throw
        s.terminalReported(s.announced(), "tok", 1060)
        s.terminalReported(s.announced(), "tok", 1120)
        assertEquals(OwnerPinStatus.OnTerminal(1000), s.status("tok", 1200))
    }
}
