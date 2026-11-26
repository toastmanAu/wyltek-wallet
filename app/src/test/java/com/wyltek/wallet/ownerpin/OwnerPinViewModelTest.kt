package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.feedback.KeyValueBlobs
import com.wyltek.wallet.onboarding.OPIN_MISMATCH
import com.wyltek.wallet.onboarding.OPIN_NOT_SIX_DIGITS
import com.wyltek.wallet.onboarding.OPIN_TOO_SIMPLE
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class VmKv : KeyValueBlobs {
    val m = mutableMapOf<String, String>()
    var failStores = false
    var durableWrites = 0
    override fun load(key: String) = m[key]
    override fun store(key: String, value: String) { m[key] = value }
    override fun storeDurably(key: String, value: String) {
        if (failStores) throw IllegalStateException("disk")
        durableWrites++
        m[key] = value
    }
    override fun delete(key: String) { m.remove(key) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OwnerPinViewModelTest {
    private val kv = VmKv()
    private val store = OwnerPinStore(kv) { n -> ByteArray(n) { it.toByte() } }
    private var token: String? = "tok1"
    private val escaped = mutableListOf<Throwable>()

    private fun TestScope.vm(): OwnerPinViewModel {
        val d = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(d + SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped += e })
        return OwnerPinViewModel(store, { token }, d, scope)
    }

    @Test fun noPinYet_statusNotSet_andNothingToReveal() = runTest {
        val v = vm(); advanceUntilIdle()
        assertEquals(false, v.state.value.hasPin)
        assertEquals(OwnerPinStatus.NotSet, v.state.value.status)
        v.unlocked(UnlockPurpose.Show, PinReveal.Show); advanceUntilIdle()
        assertNull(v.state.value.revealed)
    }

    @Test fun show_requiresASuccessfulUnlock() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        assertNull(v.state.value.revealed)
        v.unlocked(UnlockPurpose.Show, PinReveal.Refuse("nope")); advanceUntilIdle()
        assertNull(v.state.value.revealed)
        assertEquals("nope", v.state.value.error)
        v.unlocked(UnlockPurpose.Show, PinReveal.Show); advanceUntilIdle()
        assertEquals("482915", v.state.value.revealed)
        assertFalse(v.state.value.noLockWarning)
    }

    @Test fun noScreenLock_showsWithWarning() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.ShowWithWarning); advanceUntilIdle()
        assertEquals("482915", v.state.value.revealed)
        assertTrue(v.state.value.noLockWarning)
    }

    @Test fun hide_clearsTheShownPin_andTheStateNeverPrintsIt() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.Show); advanceUntilIdle()
        assertFalse(v.state.value.toString().contains("482915"))
        v.hide()
        assertNull(v.state.value.revealed)
        assertFalse(v.state.value.noLockWarning)
    }

    @Test fun change_requiresUnlock_thenSaves_andStatusReadsWaiting() = runTest {
        store.setPin("482915")
        store.terminalReported(store.announced(), "tok1", 100L)
        val v = vm(); advanceUntilIdle()
        assertTrue(v.state.value.status is OwnerPinStatus.OnTerminal)
        v.unlocked(UnlockPurpose.Change, PinReveal.Refuse(null)); advanceUntilIdle()
        assertFalse(v.state.value.editing)
        v.unlocked(UnlockPurpose.Change, PinReveal.Show); advanceUntilIdle()
        assertTrue(v.state.value.editing)
        assertNull(v.state.value.revealed)
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("739162", store.pin())
        assertEquals(OwnerPinStatus.Waiting, v.state.value.status)
        assertFalse(v.state.value.editing)
        assertTrue(v.state.value.saved)
        assertNull(v.state.value.error)
    }

    @Test fun firstPin_needsNoUnlock() = runTest {
        val v = vm(); advanceUntilIdle()
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("739162", store.pin())
        assertEquals(true, v.state.value.hasPin)
        assertEquals(OwnerPinStatus.Waiting, v.state.value.status)
    }

    @Test fun save_usesTheWizardsRules() = runTest {
        val v = vm(); advanceUntilIdle()
        v.save("12", "12"); advanceUntilIdle()
        assertEquals(OPIN_NOT_SIX_DIGITS, v.state.value.error)
        v.save("111111", "111111"); advanceUntilIdle()
        assertEquals(OPIN_TOO_SIMPLE, v.state.value.error)
        v.save("739162", "739163"); advanceUntilIdle()
        assertEquals(OPIN_MISMATCH, v.state.value.error)
        assertNull(store.pin())
        assertEquals(0, kv.durableWrites)
    }

    @Test fun storeFailure_showsTheMessage_keepsTheOldPin_andDoesNotCrash() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Change, PinReveal.Show); advanceUntilIdle()
        kv.failStores = true
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("Could not save the PIN. Try again.", v.state.value.error)
        assertEquals("482915", store.pin())
        assertTrue(v.state.value.editing)
        assertFalse(v.state.value.saving)
        assertFalse(v.state.value.saved)
        assertTrue(escaped.isEmpty())
        // the store keeps throwing: a retry reports it again rather than "saved"
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("Could not save the PIN. Try again.", v.state.value.error)
    }

    @Test fun saveWhileASaveIsRunning_runsSetPinOnce() = runTest {
        val v = vm(); advanceUntilIdle()
        v.save("739162", "739162")
        v.save("739162", "739162")
        v.save("584730", "584730")
        advanceUntilIdle()
        assertEquals(1, kv.durableWrites)
        assertEquals("739162", store.pin())
    }

    @Test fun leavingDuringASave_doesNotSignalCompletion() = runTest {
        val v = vm(); advanceUntilIdle()
        v.save("739162", "739162")
        v.leave()
        advanceUntilIdle()
        assertFalse(v.state.value.saved)
        assertTrue(escaped.isEmpty())
    }

    @Test fun statusRefresh_followsTheTerminalsReport() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.Waiting, v.state.value.status)
        store.terminalReported(store.announced(), "tok1", 100L)
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.OnTerminal(100L), v.state.value.status)
        token = null
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.NotOnTerminal, v.state.value.status)
    }

    @Test fun unreadableStore_doesNotCrash_andShowsAnError() = runTest {
        val bad = object : KeyValueBlobs {
            override fun load(key: String): String? = throw SecurityException("cannot decrypt")
            override fun store(key: String, value: String) {}
            override fun delete(key: String) {}
        }
        val d = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(d + SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped += e })
        val v = OwnerPinViewModel(OwnerPinStore(bad) { ByteArray(it) }, { token }, d, scope)
        advanceUntilIdle()
        assertTrue(v.state.value.error != null)
        assertTrue(escaped.isEmpty())
    }
}
