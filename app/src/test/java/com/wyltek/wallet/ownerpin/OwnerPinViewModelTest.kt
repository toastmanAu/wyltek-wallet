package com.wyltek.wallet.ownerpin

import com.wyltek.wallet.feedback.KeyValueBlobs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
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
    var failLoads = false
    /** Loads start failing once a durable write has happened (the status read after a save). */
    var failLoadsAfterDurable = false
    var durableWrites = 0
    override fun load(key: String): String? { if (failLoads) throw SecurityException("cannot decrypt"); return m[key] }
    override fun store(key: String, value: String) { m[key] = value }
    override fun storeDurably(key: String, value: String) {
        if (failStores) throw IllegalStateException("disk")
        durableWrites++
        m[key] = value
        if (failLoadsAfterDurable) failLoads = true
    }
    override fun delete(key: String) { m.remove(key) }
}

@OptIn(ExperimentalCoroutinesApi::class)
class OwnerPinViewModelTest {
    private val kv = VmKv()
    private val store = OwnerPinStore(kv) { n -> ByteArray(n) { it.toByte() } }
    private var token: String? = "tok1"
    private var clock = 100L
    private val escaped = mutableListOf<Throwable>()

    private var vmScope: CoroutineScope? = null

    private fun TestScope.vm(): OwnerPinViewModel {
        val d = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(d + SupervisorJob() + CoroutineExceptionHandler { _, e -> escaped += e }).also { vmScope = it }
        return OwnerPinViewModel(store, { token }, d, scope, nowUnix = { clock })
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

    @Test fun rotation_thenSave_stillSavesAndShowsWaiting() = runTest {
        // A rotation disposes the composition but keeps the view model: nothing may be switched off by that.
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Change, PinReveal.Show); advanceUntilIdle()
        v.save("739162", "739162"); advanceUntilIdle()
        assertTrue(v.state.value.saved)
        assertEquals(OwnerPinStatus.Waiting, v.state.value.status)
        assertFalse(v.state.value.editing)
    }

    @Test fun scopeCancelledDuringASave_writesNoStateAndDoesNotCrash() = runTest {
        val v = vm(); advanceUntilIdle()
        v.save("739162", "739162")
        vmScope!!.cancel()
        advanceUntilIdle()
        assertFalse(v.state.value.saved)
        assertTrue(escaped.isEmpty())
    }

    @Test fun save_refusedWithoutAnUnlock_whenAPinExists() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
        assertEquals("482915", store.pin())
        assertEquals(1, kv.durableWrites) // only the setup write above
    }

    @Test fun save_refusedWithoutAnUnlock_whenTheStoredValueIsDamaged() = runTest {
        kv.m["opin_state"] = "garbage"
        val v = vm(); advanceUntilIdle()
        assertEquals(true, v.state.value.hasPin)
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
        assertEquals("garbage", kv.m["opin_state"])
        // after an unlock the owner can repair it
        v.unlocked(UnlockPurpose.Change, PinReveal.Show); advanceUntilIdle()
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("739162", store.pin())
    }

    @Test fun save_refusedBeforeTheFirstReadFinishes() = runTest {
        val v = vm()
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
        assertNull(store.pin())
    }

    @Test fun stop_closesTheChangeEditor_andDropsTheUnlock() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Change, PinReveal.Show); advanceUntilIdle()
        assertTrue(v.state.value.editing)
        v.stopped()
        assertFalse(v.state.value.editing)
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
        assertEquals("482915", store.pin())
    }

    @Test fun stop_leavesTheFirstPinPathWorking() = runTest {
        val v = vm(); advanceUntilIdle()
        v.stopped()
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("739162", store.pin())
    }

    @Test fun hideWhileAShowReadIsInFlight_neverPutsThePinBack() = runTest {
        store.setPin("482915")
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.Show)
        v.hide()
        advanceUntilIdle()
        assertNull(v.state.value.revealed)
    }

    @Test fun statusReadFailingAfterASuccessfulSave_isNotReportedAsAFailedSave() = runTest {
        val v = vm(); advanceUntilIdle()
        kv.failLoadsAfterDurable = true
        v.save("739162", "739162"); advanceUntilIdle()
        assertTrue(v.state.value.saved)
        assertEquals(OPIN_SCREEN_READ_FAILED, v.state.value.error)
        assertTrue(v.state.value.error != OPIN_SCREEN_SAVE_FAILED)
        kv.failLoads = false
        assertEquals("739162", store.pin())
    }

    @Test fun readError_clearsAfterALaterSuccessfulRefresh_butOtherErrorsStay() = runTest {
        store.setPin("482915")
        kv.failLoads = true
        val v = vm(); advanceUntilIdle()
        assertEquals(OPIN_SCREEN_READ_FAILED, v.state.value.error)
        kv.failLoads = false
        v.refreshStatus(); advanceUntilIdle()
        assertNull(v.state.value.error)
        v.unlocked(UnlockPurpose.Show, PinReveal.Refuse("nope"))
        v.refreshStatus(); advanceUntilIdle()
        assertEquals("nope", v.state.value.error)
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

    @Test fun statusRefresh_dropsToWaitingWhenTheTerminalStopsCheckingIn() = runTest { // final review I2
        store.setPin("482915")
        store.terminalReported(store.announced(), "tok1", 100L)
        val v = vm(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.OnTerminal(100L), v.state.value.status)
        clock = 221L
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.Waiting, v.state.value.status)
        store.terminalReported(store.announced(), "tok1", 230L)
        clock = 230L
        v.refreshStatus(); advanceUntilIdle()
        assertEquals(OwnerPinStatus.OnTerminal(100L), v.state.value.status)
    }

    @Test fun show_withADamagedValue_saysSoAndOpensTheEditor() = runTest { // final review M4
        kv.m["opin_state"] = "garbage"
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.Show); advanceUntilIdle()
        assertNull(v.state.value.revealed)
        assertEquals(OPIN_SCREEN_DAMAGED, v.state.value.error)
        assertEquals("The saved PIN cannot be read. Choose a new one.", OPIN_SCREEN_DAMAGED)
        assertTrue(v.state.value.editing)
        // the unlock that just passed lets the owner repair it
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals("739162", store.pin())
    }

    @Test fun show_refusedUnlock_withADamagedValue_opensNothing() = runTest {
        kv.m["opin_state"] = "garbage"
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.Refuse(null)); advanceUntilIdle()
        assertFalse(v.state.value.editing)
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
        assertEquals("garbage", kv.m["opin_state"])
    }

    @Test fun hideBeforeADamagedShowReadFinishes_opensNoEditor() = runTest {
        kv.m["opin_state"] = "garbage"
        val v = vm(); advanceUntilIdle()
        v.unlocked(UnlockPurpose.Show, PinReveal.Show)
        v.stopped()
        advanceUntilIdle()
        assertFalse(v.state.value.editing)
        v.save("739162", "739162"); advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.error)
    }
}
