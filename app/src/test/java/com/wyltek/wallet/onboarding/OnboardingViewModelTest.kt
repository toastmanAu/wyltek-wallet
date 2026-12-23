package com.wyltek.wallet.onboarding

import com.wyltek.wallet.agent.MintedToken
import com.wyltek.wallet.agent.PrepaidGatewayMapping
import com.wyltek.wallet.agent.provisioning.WifiCreds
import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.AddressFormatVersion
import com.wyltek.wallet.core.model.CkbAddress
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.TokenSpec
import com.wyltek.wallet.feedback.FeedbackStore
import com.wyltek.wallet.feedback.KeyValueBlobs
import com.wyltek.wallet.feedback.MerchantProfile
import com.wyltek.wallet.feedback.TerminalLink
import com.wyltek.wallet.feedback.WizardTokenRef
import com.wyltek.wallet.ownerpin.OPIN_CHANGE_IN_SETTINGS
import com.wyltek.wallet.ownerpin.OPIN_NEEDS_UNLOCK
import com.wyltek.wallet.ownerpin.OPIN_SAVE_FAILED
import com.wyltek.wallet.ownerpin.OPIN_UNLOCK_FAILED
import com.wyltek.wallet.ownerpin.OwnerPinStore
import com.wyltek.wallet.ownerpin.PinReveal
import com.wyltek.wallet.ownerpin.ownerPinProblem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PIN = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
private const val ADDR = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
private const val OTHER_ADDR = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqfzyg3zyg3zyg3zyg3zyg3zyg3zyg3zygssd2hqn"
private const val SECRET_PASS = "s3cret-shop-pass"
private const val SECRET_TOKEN = "En0KE2JpcmQtc2VjcmV0LXRva2VuLXZhbHVl"

private class MemBlobs : KeyValueBlobs {
    val map: MutableMap<String, String> = mutableMapOf()
    var failStoreOf: String? = null
    var failLoadOf: String? = null
    val storeCount: MutableMap<String, Int> = mutableMapOf()
    /** Runs inside store(), before the value lands: lets a test act while a write is in flight. */
    var duringStore: ((String) -> Unit)? = null
    override fun load(key: String): String? {
        if (key == failLoadOf) throw IllegalStateException("cannot decrypt")
        return map[key]
    }
    override fun store(key: String, value: String) {
        if (key == failStoreOf) throw IllegalStateException("keystore unavailable")
        storeCount[key] = (storeCount[key] ?: 0) + 1
        duringStore?.invoke(key)
        map[key] = value
    }
    override fun delete(key: String) { map.remove(key) }
}

private class FakePorts : OnboardingPorts {
    val minted: MutableList<TokenSpec> = mutableListOf()
    var tokenId: String = "tid-1"
    var token: String = SECRET_TOKEN
    var gatewayStarts: Int = 0
    var gatewayOk: Boolean = true
    var tip: Long? = 18_500_000L
    var tipReads: Int = 0
    val flow = MutableSharedFlow<TerminalLink>(replay = 1)
    override val hellos: SharedFlow<TerminalLink> = flow
    override suspend fun ensureGatewayRunning(): Boolean { gatewayStarts++; return gatewayOk }
    override suspend fun deviceId(): String = "dev-123"
    override suspend fun tlsPinHex(): String = PIN
    var mintGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null
    var duringMint: (suspend () -> Unit)? = null
    override suspend fun mint(spec: TokenSpec): MintedToken {
        minted.add(spec)
        duringMint?.invoke()
        mintGate?.await()
        return MintedToken(token, tokenId)
    }
    override suspend fun mainnetTip(): Long? { tipReads++; return tip }
    val revoked: MutableList<String> = mutableListOf()
    var revokeFails: Boolean = false
    override suspend fun revoke(tokenId: String) {
        if (revokeFails) throw IllegalStateException("db closed")
        revoked.add(tokenId)
    }
}

private class FakeFlags : WizardFlags {
    var dismissedFlag = false
    var inProgressFlag = false
    override fun dismissed(): Boolean = dismissedFlag
    override fun setDismissed() { dismissedFlag = true }
    override fun setupInProgress(): Boolean = inProgressFlag
    override fun setSetupInProgress(on: Boolean) { inProgressFlag = on }
}

private fun merchantAccount(id: String = "acct-m", address: String = ADDR) = WalletAccount(
    id = id, name = "Shop", type = AccountType.CLASSIC, network = NetworkType.MAINNET,
    addresses = listOf(
        CkbAddress(address, LockScript(PrepaidGatewayMapping.SECP256K1_BLAKE160_CODE_HASH, "type", "0x" + "11".repeat(20)),
            NetworkType.MAINNET, AddressFormatVersion.CKB2021)
    ),
    createdAt = 0L
)

private fun testnetAccount() = merchantAccount(id = "acct-t").copy(network = NetworkType.TESTNET, name = "Play")

@OptIn(ExperimentalCoroutinesApi::class)
class OnboardingViewModelTest {
    private val blobs = MemBlobs()
    private val store = FeedbackStore(blobs)
    private val ports = FakePorts()
    private val flags = FakeFlags()
    private val opinBlobs = MemBlobs()
    private val ownerPin = OwnerPinStore(opinBlobs) { n -> ByteArray(n) { it.toByte() } }
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", ADDR)
    private var clockSeconds = 1_795_000_000L
    private val logs = mutableListOf<String>()

    // A sibling scope on the test scheduler: advanceUntilIdle skips backgroundScope work, so it is not used here.
    private fun TestScope.vm(): OnboardingViewModel {
        val d = StandardTestDispatcher(testScheduler)
        return OnboardingViewModel(store, ports, flags, ownerPin, scope = TestScope(d), io = d, nowUnixSeconds = { clockSeconds }, log = { logs += it })
    }

    /** A pre-existing eligible wallet with saved details, driven to the Wi-Fi step from Settings. */
    private fun TestScope.atWifiWithExistingWallet(): OnboardingViewModel {
        store.saveProfile(profile)
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.WIFI, v.state.value.step)
        return v
    }

    /** A wallet created in this run: auto-start, create, verify, account appears, details saved. */
    private fun TestScope.atWifiWithNewWallet(): OnboardingViewModel {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        v.beginSetup()
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        v.showVerify()
        v.phraseVerified(existingAccountIds = emptySet())
        v.onWalletState(listOf(merchantAccount()), creating = false, error = null)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        v.editDetails("Njeri", "Mama Njeri's Shop", "Nairobi")
        v.saveDetails()
        assertEquals(WizardStep.WIFI, v.state.value.step)
        return v
    }

    private fun TestScope.pair(v: OnboardingViewModel, pass: String = SECRET_PASS) {
        v.editWifi("Shop WiFi", pass)
        v.submitWifi()
        if (v.state.value.step == WizardStep.OWNER_PIN) {
            if (!ownerPin.hasPin()) assertTrue(ownerPin.setPin("482915"))
            v.keepOwnerPin()
        }
        advanceUntilIdle()
    }

    // ── Retiring wizard keys ─────────────────────────────────────────────────

    @Test fun aRerunRetiresTheEarlierWizardKeyAndNothingElse() = runTest {
        // Run 1 pairs and is then abandoned without cleanup (the app was killed): its key stays recorded.
        val first = atWifiWithExistingWallet()
        pair(first)
        first.back() // stops its hello listener, as a dead process would; the key stays recorded
        assertTrue(ports.revoked.isEmpty())
        // Run 2: a new key. "hand-minted" was never recorded by any wizard run.
        ports.tokenId = "tid-2"
        clockSeconds += 60
        val second = atWifiWithExistingWallet()
        pair(second)
        ports.flow.emit(TerminalLink("Counter 1", "fb-secret", "1.0.7"))
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, second.state.value.step)
        assertEquals(listOf("tid-1"), ports.revoked)
        assertFalse("hand-minted" in ports.revoked)
        assertFalse("tid-2" in ports.revoked)
        assertEquals(listOf("tid-2"), store.wizardTokens().map { it.tokenId })
    }

    @Test fun anotherAccountsWizardKeyIsLeftAlone() = runTest {
        store.recordWizardToken(WizardTokenRef(OTHER_ADDR, "other-acct-key"))
        val v = atWifiWithExistingWallet()
        pair(v)
        ports.flow.emit(TerminalLink("Counter 1", "fb-secret", "1.0.7"))
        advanceUntilIdle()
        assertTrue(ports.revoked.isEmpty())
    }

    @Test fun leavingBeforeHelloRetiresTheRunsKey() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        v.finish()
        advanceUntilIdle()
        assertEquals(listOf("tid-1"), ports.revoked)
        assertTrue(store.wizardTokens().isEmpty())
    }

    @Test fun leavingAfterHelloKeepsTheRunsKey() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        ports.flow.emit(TerminalLink("Counter 1", "fb-secret", "1.0.7"))
        advanceUntilIdle()
        v.finish()
        advanceUntilIdle()
        assertTrue(ports.revoked.isEmpty())
    }

    @Test fun aFailingRevokeDoesNotStopTheWizardAndIsRetriedNextRun() = runTest {
        val first = atWifiWithExistingWallet()
        pair(first)
        first.back()
        ports.tokenId = "tid-2"
        clockSeconds += 60
        ports.revokeFails = true
        val second = atWifiWithExistingWallet()
        pair(second)
        ports.flow.emit(TerminalLink("Counter 1", "fb-secret", "1.0.7"))
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, second.state.value.step)
        assertTrue(ports.revoked.isEmpty())
        // The failed key is still recorded, so it is not reported as retired and a later run tries again.
        assertEquals(setOf("tid-1", "tid-2"), store.wizardTokens().map { it.tokenId }.toSet())
    }

    @Test fun leavingWhileTheMintIsInFlightRevokesTheKeyWhenItArrives() = runTest {
        val v = atWifiWithExistingWallet()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        ports.mintGate = gate
        pair(v)
        assertEquals(1, ports.minted.size)
        v.finish()
        advanceUntilIdle()
        assertTrue(ports.revoked.isEmpty())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("tid-1"), ports.revoked)
        assertTrue(store.wizardTokens().isEmpty())
        assertNull(store.pairingTokenId())
    }

    @Test fun abandoningARerunBeforeHelloRestoresTheEarlierPairingId() = runTest {
        store.savePairingTokenId("tid-A")
        store.recordWizardToken(WizardTokenRef(ADDR, "tid-A"))
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-B", store.pairingTokenId())
        v.finish()
        advanceUntilIdle()
        assertEquals(listOf("tid-B"), ports.revoked)
        assertEquals("tid-A", store.pairingTokenId())
    }

    // Bench 2026-12-15: one Back from the code screen hid the code but left the unused key as the only one served,
    // so the paired terminal was refused (401) for 13 minutes, until the wizard was fully closed.
    @Test fun backFromTheCodeScreenRestoresTheEarlierPairingIdAtOnce() = runTest {
        store.savePairingTokenId("tid-A")
        store.recordWizardToken(WizardTokenRef(ADDR, "tid-A"))
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-B", store.pairingTokenId())
        assertTrue(v.back())
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(emptyList<String>(), ports.revoked)   // the run's key is kept for a return to the code
    }

    @Test fun returningToTheCodeAfterBackServesTheRunsKeyAgain_andLeavingStillRestores() = runTest {
        store.savePairingTokenId("tid-A")
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        pair(v)
        v.back()
        pair(v)
        assertEquals("tid-B", store.pairingTokenId())
        v.finish()
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(listOf("tid-B"), ports.revoked)
    }

    @Test fun backFromTheCodeScreenOnAFirstRunClearsThePairingId() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-1", store.pairingTokenId())
        v.back()
        assertNull(store.pairingTokenId())
    }

    // Security review 2026-12-15: a Back landing while the id save is in flight must still restore.
    @Test fun backWhileThePairingIdSwapIsInFlightStillRestoresIt() = runTest {
        store.savePairingTokenId("tid-A")
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        blobs.duringStore = { key -> if (key == "feedback.pairing_token_id" && blobs.map[key] == "tid-A") { blobs.duringStore = null; v.back() } }
        pair(v)
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(emptyList<String>(), ports.revoked)
        v.finish()
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(listOf("tid-B"), ports.revoked)
    }

    // Security review 2026-12-15: a restore that fails on Back must be tried again when the wizard is left.
    @Test fun aFailedRestoreOnBackIsRetriedWhenTheWizardIsLeft() = runTest {
        store.savePairingTokenId("tid-A")
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        pair(v)
        blobs.failStoreOf = "feedback.pairing_token_id"
        v.back()
        assertEquals("tid-B", store.pairingTokenId())
        blobs.failStoreOf = null
        v.finish()
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
    }

    // Second review 2026-12-15 (race R): after a failed restore on Back, a Back that lands during the re-entry's save
    // restored the earlier id and dropped the record; the save then landed and cleared the id altogether.
    @Test fun backDuringAReentrySaveAfterAFailedRestoreKeepsTheEarlierId() = runTest {
        store.savePairingTokenId("tid-A")
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        pair(v)
        blobs.failStoreOf = "feedback.pairing_token_id"
        v.back()
        blobs.failStoreOf = null
        assertEquals("tid-B", store.pairingTokenId())
        blobs.duringStore = { key -> if (key == "feedback.pairing_token_id") { blobs.duringStore = null; v.back() } }
        pair(v)
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        v.finish()
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(listOf("tid-B"), ports.revoked)
    }

    @Test fun aLateRestoreNeverOverwritesANewerRunsPairingId() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-1", store.pairingTokenId())
        v.finish() // the restore is queued on the retire scope but has not run yet
        store.savePairingTokenId("tid-B2") // a quick re-entry: run 2 saves its own key's id first
        advanceUntilIdle()
        assertEquals("tid-B2", store.pairingTokenId())
        assertEquals(listOf("tid-1"), ports.revoked)
    }

    @Test fun leavingWhileThePairingIdSwapIsInFlightStillRestoresIt() = runTest {
        store.savePairingTokenId("tid-A")
        ports.tokenId = "tid-B"
        val v = atWifiWithExistingWallet()
        blobs.duringStore = { key -> if (key == "feedback.pairing_token_id" && blobs.map[key] == "tid-A") { blobs.duringStore = null; v.finish() } }
        pair(v)
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(listOf("tid-B"), ports.revoked)
    }

    @Test fun abandoningAFirstRunClearsThePairingId() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-1", store.pairingTokenId())
        v.finish()
        advanceUntilIdle()
        assertNull(store.pairingTokenId())
    }

    @Test fun aFailingRevokeOnLeaveClosesCleanlyAndKeepsTheRecord() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        ports.revokeFails = true
        v.finish()
        advanceUntilIdle()
        assertTrue(ports.revoked.isEmpty())
        assertEquals(listOf("tid-1"), store.wizardTokens().map { it.tokenId })
        assertFalse(v.holdsPairingKey)
    }

    // ── Pair: token ──────────────────────────────────────────────────────────

    @Test fun reachingPairMintsExactlyOneWizardToken() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertEquals(listOf(wizardTokenSpec(ADDR, clockSeconds)), ports.minted)
        assertNotNull(v.state.value.qr)
    }

    @Test fun mintedTokenIdIsSavedAsThePairingToken() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals("tid-1", store.pairingTokenId())
    }

    @Test fun emptyTokenIdFailsTheStepVisibly() = runTest {
        ports.tokenId = ""
        val v = atWifiWithExistingWallet()
        pair(v)
        assertNull(v.state.value.qr)
        assertNotNull(v.state.value.error)
        assertNull(store.pairingTokenId())
    }

    @Test fun reEnteringPairMintsNone() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertTrue(v.back())
        assertEquals(WizardStep.WIFI, v.state.value.step)
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertEquals(1, ports.minted.size)
    }

    @Test fun doubleSubmitMintsOnce() = runTest {
        val v = atWifiWithExistingWallet()
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        v.submitWifi()
        ownerPin.setPin("482915")
        v.keepOwnerPin()
        v.keepOwnerPin()
        advanceUntilIdle()
        assertEquals(1, ports.minted.size)
    }

    @Test fun gatewayThatCannotStartShowsAnErrorAndMintsNothing() = runTest {
        ports.gatewayOk = false
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals(1, ports.gatewayStarts)
        assertTrue(ports.minted.isEmpty())
        assertNull(v.state.value.qr)
        assertNotNull(v.state.value.error)
    }

    // ── Pair: bundle ─────────────────────────────────────────────────────────

    @Test fun bundleCarriesWifiFields() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        val qr = v.state.value.qr!!
        assertTrue(qr.combined.contains(""""wifi_ssid":"U2hvcCBXaUZp""""))
        assertTrue(qr.combined.contains(""""wifi_pass":""""))
        assertTrue(qr.combined.contains(""""token":"$SECRET_TOKEN""""))
        assertFalse(qr.combined.contains("k_debit"))
        assertFalse(qr.combined.contains("merchant_id"))
    }

    @Test fun splitModeHasAWifiOnlyCodeAndAPairingCodeWithoutWifi() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        val qr = v.state.value.qr!!
        assertTrue(qr.wifiOnly.startsWith("""{"wifi_ssid":"U2hvcCBXaUZp","wifi_pass":""""))
        assertFalse(qr.wifiOnly.contains("token"))
        assertFalse(qr.pairingOnly.contains("wifi_"))
        assertTrue(qr.pairingOnly.contains(""""token":"$SECRET_TOKEN""""))
        v.showSplitQr()
        assertTrue(v.state.value.splitQr)
        assertEquals(0, v.state.value.splitPage)
        v.nextSplitQr()
        assertEquals(1, v.state.value.splitPage)
        v.showCombinedQr()
        assertFalse(v.state.value.splitQr)
    }

    @Test fun startBlockPresentForAWalletCreatedInThisRun() = runTest {
        val v = atWifiWithNewWallet()
        pair(v)
        val qr = v.state.value.qr!!
        assertTrue(qr.combined.endsWith(""","start_block":18499900}"""))
        assertTrue(qr.pairingOnly.endsWith(""","start_block":18499900}"""))
    }

    @Test fun startBlockAbsentForAPreExistingWallet() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertFalse(v.state.value.qr!!.combined.contains("start_block"))
        assertEquals(0, ports.tipReads)
    }

    @Test fun unreadableTipOmitsStartBlockAndContinues() = runTest {
        ports.tip = null
        val v = atWifiWithNewWallet()
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertFalse(v.state.value.qr!!.combined.contains("start_block"))
        assertNull(v.state.value.error)
    }

    @Test fun walletThatExistedBeforeVerifyIsNotCreatedInThisRun() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, testnetAccount(), listOf(testnetAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        v.showVerify()
        v.phraseVerified(existingAccountIds = setOf("acct-t", "acct-m"))
        // Only accounts that were already there: not a new wallet, keep waiting.
        v.onWalletState(listOf(testnetAccount(), merchantAccount()), creating = false, error = null)
        assertEquals(WizardStep.VERIFY_PHRASE, v.state.value.step)
    }

    // ── Done ─────────────────────────────────────────────────────────────────

    @Test fun helloMovesToDoneAndClearsWifiAndToken() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        ports.flow.emit(TerminalLink("Counter 1", "fb-secret", "1.0.7"))
        advanceUntilIdle()
        val s = v.state.value
        assertEquals(WizardStep.DONE, s.step)
        assertEquals("Counter 1", s.terminalLabel)
        assertEquals("1.0.7", s.terminalFw)
        assertEquals("", s.wifi.ssid)
        assertEquals("", s.wifi.password)
        assertNull(s.qr)
    }

    @Test fun aReplayedHelloFromBeforePairIsIgnored() = runTest {
        ports.flow.emit(TerminalLink("Old till", "fb", "0.9"))
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        ports.flow.emit(TerminalLink("Old till", "fb", "0.9")) // equal by value, but a new hello
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, v.state.value.step)
    }

    @Test fun aHelloWhileNotOnPairIsPickedUpOnReturn() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        v.back()
        ports.flow.emit(TerminalLink("Counter 1", "fb", "1.0"))
        advanceUntilIdle()
        assertEquals(WizardStep.WIFI, v.state.value.step)
        pair(v)
        assertEquals(WizardStep.DONE, v.state.value.step)
    }

    @Test fun finishClearsSecrets() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        v.finish()
        assertNull(v.state.value.qr)
        assertEquals("", v.state.value.wifi.password)
    }

    @Test fun stateNeverPrintsSecrets() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        val printed = v.state.value.toString()
        assertFalse(printed.contains(SECRET_PASS))
        assertFalse(printed.contains(SECRET_TOKEN))
        assertFalse(printed.contains("cGEic3"))
        assertFalse(v.state.value.qr.toString().contains(SECRET_TOKEN))
    }

    // ── Details ──────────────────────────────────────────────────────────────

    @Test fun detailsWithAnInvalidCharacterDoNotSave() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        v.editDetails("Njeri", "Café Njeri", "Nairobi")
        v.saveDetails()
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertNull(store.profile())
        assertTrue(v.state.value.detailsErrors[FIELD_BUSINESS_NAME]!!.contains("é"))
    }

    @Test fun validDetailsSaveTrimmedWithTheEligibleAddress() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        v.editDetails("  Njeri ", "Mama Njeri's Shop", "Nairobi ")
        v.saveDetails()
        assertEquals(WizardStep.WIFI, v.state.value.step)
        assertEquals(profile, store.profile())
    }

    @Test fun savedProfileForAnotherAddressIsAskedAgain() = runTest {
        store.saveProfile(profile.copy(ckb_address = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqfzyg3zyg3zyg3zyg3zyg3zyg3zyg3zygssd2hqn"))
        assertTrue(com.wyltek.wallet.feedback.profileValid(store.profile()!!)) // valid, just not this wallet's
        store.saveLink(TerminalLink("Counter", "fb", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertEquals("Mama Njeri's Shop", v.state.value.details.businessName) // prefilled
        assertEquals(ADDR, v.state.value.address)
    }

    @Test fun invalidWifiDoesNotReachPair() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v, pass = "short")
        assertEquals(WizardStep.WIFI, v.state.value.step)
        assertNotNull(v.state.value.wifiError)
        assertTrue(ports.minted.isEmpty())
    }

    // ── Entry and resume ─────────────────────────────────────────────────────

    @Test fun autoEntryStartsAtWelcomeAndJustTheWalletPersistsDismissal() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        assertEquals(WizardStep.WELCOME, v.state.value.step)
        v.justTheWallet()
        assertTrue(flags.dismissedFlag)
    }

    @Test fun completedSetupFromSettingsOpensAtWifi() = runTest {
        ownerPin.setPin("482915")
        store.saveProfile(profile)
        store.saveLink(TerminalLink("Counter", "fb", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.WIFI, v.state.value.step)
    }

    @Test fun ineligibleActiveAccountExplainsAndOffersCreation() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, testnetAccount(), listOf(testnetAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        assertNotNull(v.state.value.accountNote)
        assertNull(v.state.value.address)
    }

    @Test fun pendingMerchantPhraseResumesAtVerify() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, null, emptyList(), merchantPhrasePending = true)
        assertEquals(WizardStep.VERIFY_PHRASE, v.state.value.step)
    }

    @Test fun failedCreationReturnsToCreate() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        v.beginSetup()
        v.showVerify()
        v.phraseVerified(emptySet())
        v.onWalletState(emptyList(), creating = true, error = null)
        assertEquals(WizardStep.VERIFY_PHRASE, v.state.value.step)
        v.onWalletState(emptyList(), creating = false, error = "disk full")
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
    }

    @Test fun noBackFromDetailsIntoWalletCreation() = runTest {
        val v = atWifiWithNewWallet()
        assertTrue(v.back())
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertFalse(v.back()) // leaves the wizard; never returns to create/verify
        assertEquals(WizardStep.DETAILS, v.state.value.step)
    }

    @Test fun startIsIdempotent() = runTest {
        val v = atWifiWithExistingWallet()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        assertEquals(WizardStep.WIFI, v.state.value.step)
    }

    // ── Pure helpers ─────────────────────────────────────────────────────────

    @Test fun fieldProblemNamesTheCharacter() {
        assertNull(profileFieldProblem("Name", "Njeri"))
        assertTrue(profileFieldProblem("Name", "  ")!!.contains("Name"))
        assertTrue(profileFieldProblem("Name", "a".repeat(65))!!.contains("64"))
        assertTrue(profileFieldProblem("Name", "Say \"hi\"")!!.contains("\""))
        assertTrue(profileFieldProblem("Name", "a\\b")!!.contains("\\"))
        assertTrue(profileFieldProblem("Name", "Café")!!.contains("é"))
        assertTrue(profileFieldProblem("Name", "Shop 😀")!!.contains("😀"))
        assertNotNull(profileFieldProblem("Name", "a\tb"))
        assertNull(profileFieldProblem("Name", "a".repeat(64)))
    }

    @Test fun wifiProblemExplains() {
        assertNull(wifiProblem(WifiCreds("Shop", "")))
        assertNull(wifiProblem(WifiCreds("Shop", "12345678")))
        assertNotNull(wifiProblem(WifiCreds("", "")))
        assertNotNull(wifiProblem(WifiCreds("a".repeat(33), "")))
        assertNotNull(wifiProblem(WifiCreds("Shop", "1234567")))
        assertNotNull(wifiProblem(WifiCreds("Shop", "a".repeat(64))))
        assertFalse(wifiProblem(WifiCreds("Shop", "abc"))!!.contains("abc"))
    }

    @Test fun addressGroupsOfFour() {
        assertEquals("ckb1 qzda 0cr", groupsOfFour("ckb1qzda0cr"))
    }

    @Test fun tipCountsOnlyFromTheMainnetNode() {
        val mainnet = com.wyltek.wallet.core.chain.NetworkConfig.forNetwork(NetworkType.MAINNET).rpcName
        val testnet = com.wyltek.wallet.core.chain.NetworkConfig.forNetwork(NetworkType.TESTNET).rpcName
        assertEquals(18_500_000L, mainnetTipFrom(mainnet, mainnet, 18_500_000L))
        assertNull(mainnetTipFrom(testnet, testnet, 22_000_000L))
        assertNull(mainnetTipFrom(mainnet, testnet, 22_000_000L)) // failover mid-read
        assertNull(mainnetTipFrom(testnet, mainnet, 22_000_000L))
        assertNull(mainnetTipFrom(mainnet, mainnet, null))
        assertNull(mainnetTipFrom(null, null, 1L))
    }

    // ── Fix round 1 ──────────────────────────────────────────────────────────

    private val personal = merchantAccount(id = "acct-p", address = OTHER_ADDR).copy(name = "Personal")

    @Test fun startHeightComesFromCreationTimeWithAMargin() = runTest {
        ports.tip = 1_000L
        val v = atWifiWithNewWallet()
        advanceUntilIdle() // creation-time read happens now
        ports.tip = 5_000L
        pair(v)
        assertTrue(v.state.value.qr!!.combined.endsWith(""","start_block":900}"""))
        assertEquals(1, ports.tipReads)
    }

    @Test fun pairTimeFallbackAppliesTheSameMargin() = runTest {
        ports.tip = null
        val v = atWifiWithNewWallet()
        advanceUntilIdle()
        ports.tip = 5_000L
        pair(v)
        assertTrue(v.state.value.qr!!.combined.endsWith(""","start_block":4900}"""))
        assertEquals(2, ports.tipReads)
    }

    @Test fun marginClampsAtZero() {
        assertEquals(0L, startBlockFromTip(50L))
        assertEquals(0L, startBlockFromTip(100L))
        assertEquals(1L, startBlockFromTip(101L))
        assertNull(startBlockFromTip(null))
        assertNull(startBlockFromTip(-1L))
    }

    @Test fun savedProfileAccountWinsOverAPersonalActiveAccountListedFirst() = runTest {
        ownerPin.setPin("482915")
        store.saveProfile(profile)
        store.saveLink(TerminalLink("Counter", "fb", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, personal, listOf(personal, merchantAccount()), merchantPhrasePending = false)
        assertEquals(ADDR, v.state.value.address)
        assertEquals(WizardStep.WIFI, v.state.value.step)
        assertNull(v.state.value.addressChangeNote)
    }

    @Test fun withoutAMatchingProfileTheEligibleActiveAccountIsUsedAndTheChangeIsFlagged() = runTest {
        store.saveProfile(profile) // saved for ADDR, but that account is gone
        val v = vm()
        v.start(WizardEntry.SETTINGS, personal, listOf(personal), merchantPhrasePending = false)
        assertEquals(OTHER_ADDR, v.state.value.address)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertEquals("This will change the address your terminal receives payments to.", v.state.value.addressChangeNote)
    }

    @Test fun noSavedProfileUsesTheEligibleActiveAccountWithoutANote() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, personal, listOf(merchantAccount(), personal), merchantPhrasePending = false)
        assertEquals(OTHER_ADDR, v.state.value.address)
        assertNull(v.state.value.addressChangeNote)
    }

    @Test fun ineligibleActiveAndNoMatchingProfileCreatesAWallet() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, testnetAccount(), listOf(testnetAccount(), merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        assertNull(v.state.value.address)
    }

    @Test fun newWalletReplacingASavedProfileIsFlagged() = runTest {
        store.saveProfile(profile.copy(ckb_address = OTHER_ADDR))
        val v = vm()
        v.start(WizardEntry.SETTINGS, testnetAccount(), listOf(testnetAccount()), merchantPhrasePending = false)
        v.showVerify()
        v.phraseVerified(setOf("acct-t"))
        v.onWalletState(listOf(testnetAccount(), merchantAccount()), creating = false, error = null)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertNotNull(v.state.value.addressChangeNote)
    }

    @Test fun aHelloDuringTheMintWindowIsNotTheNewTerminal() = runTest {
        val v = atWifiWithExistingWallet()
        ports.duringMint = { ports.flow.emit(TerminalLink("Old till", "fb", "0.9")) }
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertNotNull(v.state.value.qr)
    }

    @Test fun backDuringTheMintKeepsTheTokenSoReEntryDoesNotMintAgain() = runTest {
        val v = atWifiWithExistingWallet()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        ports.mintGate = gate
        pair(v)
        assertEquals(1, ports.minted.size)
        v.back()
        gate.complete(Unit)
        advanceUntilIdle()
        ports.mintGate = null
        pair(v)
        assertEquals(1, ports.minted.size)
        assertNotNull(v.state.value.qr)
    }

    @Test fun mintRunsOnTheInjectedWorkerDispatcher() = runTest {
        val worker = StandardTestDispatcher(testScheduler, name = "wizard-io")
        store.saveProfile(profile)
        val v = OnboardingViewModel(store, ports, flags, ownerPin, scope = TestScope(StandardTestDispatcher(testScheduler)), io = worker)
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        pair(v)
        assertNotNull(v.state.value.qr)
        assertEquals(1, ports.minted.size)
    }

    @Test fun creationThatNeverStartsReturnsToCreateWithAnError() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        v.beginSetup()
        v.showVerify()
        v.phraseVerified(emptySet())
        v.creationNotStarted()
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        assertFalse(v.state.value.creating)
        assertNotNull(v.state.value.error)
    }

    @Test fun aStalledCreationOffersAWayBackButStillAcceptsTheLateWallet() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        v.beginSetup()
        v.showVerify()
        v.phraseVerified(emptySet())
        assertTrue(v.back()) // ignored while creating
        assertEquals(WizardStep.VERIFY_PHRASE, v.state.value.step)
        advanceTimeBy(CREATION_STALL_MS + 1)
        assertTrue(v.state.value.creationStalled)
        assertNotNull(v.state.value.error)
        assertTrue(v.back())
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        v.onWalletState(listOf(merchantAccount()), creating = false, error = null)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
    }

    @Test fun failedPairingIdSaveShowsNoCode() = runTest {
        val v = atWifiWithExistingWallet()
        blobs.failStoreOf = "feedback.pairing_token_id"
        pair(v)
        assertNull(v.state.value.qr)
        assertNotNull(v.state.value.error)
    }

    @Test fun heldTokenIsClearedOnDone() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertTrue(v.holdsPairingKey)
        ports.flow.emit(TerminalLink("Counter 1", "fb", "1.0"))
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, v.state.value.step)
        assertFalse(v.holdsPairingKey)
    }

    @Test fun aSecondWizardRunSavesANewPairingId() = runTest {
        val first = atWifiWithExistingWallet()
        pair(first)
        assertEquals("tid-1", store.pairingTokenId())
        first.finish()
        ports.tokenId = "tid-2"
        val second = vm()
        second.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        pair(second)
        assertEquals(2, ports.minted.size)
        assertEquals("tid-2", store.pairingTokenId())
    }

    @Test fun aLaterWizardRunMintsADifferentSpecSoItsTokenIdDiffers() = runTest {
        // The real token id hashes the spec, so two identical specs collide in the registry (final review item 1).
        val first = atWifiWithExistingWallet()
        pair(first)
        first.finish()
        clockSeconds += 60
        val second = vm()
        second.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        pair(second)
        assertEquals(2, ports.minted.size)
        assertEquals(wizardTokenSpec(ADDR, clockSeconds - 60), ports.minted[0])
        assertEquals(wizardTokenSpec(ADDR, clockSeconds), ports.minted[1])
        assertTrue(ports.minted[0] != ports.minted[1])
    }

    // ── Final fix wave: QR length ────────────────────────────────────────────

    @Test fun combinedCodeIsOfferedUpTo1000Characters() {
        assertTrue(combinedCodeOffered("a".repeat(999)))
        assertTrue(combinedCodeOffered("a".repeat(1000)))
        assertFalse(combinedCodeOffered("a".repeat(1001)))
    }

    @Test fun aShortBundleOpensOnTheCombinedCode() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertTrue(v.state.value.qr!!.combined.length <= 1000)
        assertTrue(v.state.value.combinedOffered)
        assertFalse(v.state.value.splitQr)
    }

    @Test fun aBundleOver1000CharactersOpensInSplitModeAndNeverOffersTheCombinedCode() = runTest {
        ports.token = "A".repeat(900) // a real token is ~750 characters
        val v = atWifiWithExistingWallet()
        pair(v)
        val s = v.state.value
        assertTrue(s.qr!!.combined.length > 1000)
        assertFalse(s.combinedOffered)
        assertTrue(s.splitQr)
        assertEquals(0, s.splitPage)
        v.nextSplitQr()
        v.showCombinedQr() // ignored: the terminal's scanner would truncate it
        assertTrue(v.state.value.splitQr)
        assertEquals(1, v.state.value.splitPage)
        // Leaving and coming back decides again, still split.
        v.back()
        pair(v)
        assertTrue(v.state.value.splitQr)
        assertFalse(v.state.value.combinedOffered)
        assertEquals(0, v.state.value.splitPage)
    }

    // ── Final fix wave: setup in progress ────────────────────────────────────

    @Test fun creatingTheShopWalletMarksSetupInProgressUntilDone() = runTest {
        val v = atWifiWithNewWallet()
        assertTrue(flags.inProgressFlag)
        pair(v)
        assertTrue(flags.inProgressFlag)
        ports.flow.emit(TerminalLink("Counter 1", "fb", "1.0"))
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, v.state.value.step)
        assertFalse(flags.inProgressFlag)
    }

    @Test fun justTheWalletClearsSetupInProgress() = runTest {
        flags.inProgressFlag = true
        val v = vm()
        v.start(WizardEntry.AUTO, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        v.justTheWallet()
        assertFalse(flags.inProgressFlag)
        assertTrue(flags.dismissedFlag)
    }

    @Test fun anExistingWalletDoesNotMarkSetupInProgress() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertFalse(flags.inProgressFlag)
    }

    @Test fun anIneligibleNewWalletDoesNotMarkSetupInProgress() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, emptyList(), merchantPhrasePending = false)
        v.beginSetup()
        v.showVerify()
        v.phraseVerified(emptySet())
        v.onWalletState(listOf(testnetAccount()), creating = false, error = null)
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        assertFalse(flags.inProgressFlag)
    }

    @Test fun mintedTokenToStringIsRedacted() {
        assertFalse(MintedToken(SECRET_TOKEN, "tid").toString().contains(SECRET_TOKEN))
    }

    @Test fun reEnteringWhileTheCancelledMintIsStillRunningWaitsForItInsteadOfMintingAgain() = runTest {
        val v = atWifiWithExistingWallet()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        ports.mintGate = gate
        pair(v)
        v.back()
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi() // the first mint is still waiting on the gate
        v.keepOwnerPin()
        advanceUntilIdle()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, ports.minted.size)
        assertNotNull(v.state.value.qr)
    }

    // ── Owner PIN step ───────────────────────────────────────────────────────

    private fun TestScope.atOwnerPin(): OnboardingViewModel {
        val v = atWifiWithExistingWallet()
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        return v
    }

    @Test fun wifiLeadsToThePinStepNotStraightToTheCode() = runTest {
        val v = atOwnerPin()
        advanceUntilIdle()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertNull(v.state.value.qr)
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun cannotAdvanceWithoutAPin() = runTest {
        val v = atOwnerPin()
        v.keepOwnerPin() // there is nothing to keep
        advanceUntilIdle()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertNull(v.state.value.qr)
        assertTrue(ports.minted.isEmpty())
        assertFalse(ownerPin.hasPin())
    }

    @Test fun pinsThatDoNotMatchStay() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482916")
        advanceUntilIdle()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertEquals("The two PINs do not match", v.state.value.ownerPinError)
        assertFalse(ownerPin.hasPin())
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun aWeakPinStays() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("111111", "111111")
        advanceUntilIdle()
        assertEquals("Choose a PIN that is harder to guess", v.state.value.ownerPinError)
        assertFalse(ownerPin.hasPin())
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
    }

    @Test fun aShortPinStays() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("4829", "4829")
        advanceUntilIdle()
        assertEquals("Use 6 digits", v.state.value.ownerPinError)
        assertFalse(ownerPin.hasPin())
    }

    @Test fun formProblemWording() {
        assertEquals("Use 6 digits", ownerPinProblem("12a456", "12a456"))
        assertEquals("Choose a PIN that is harder to guess", ownerPinProblem("123456", "123456"))
        assertEquals("The two PINs do not match", ownerPinProblem("482915", ""))
        assertNull(ownerPinProblem("482915", "482915"))
    }

    @Test fun aGoodPinIsSavedBeforeTheCodeExists() = runTest {
        val v = atOwnerPin()
        var heldWhenMinting: Boolean? = null
        ports.duringMint = { heldWhenMinting = ownerPin.hasPin() }
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(true, heldWhenMinting)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertNotNull(v.state.value.qr)
    }

    @Test fun theTypedDigitsAreNotKeptInTheWizardState() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertFalse(v.state.value.toString().contains("482915"))
    }

    @Test fun anExistingPinCanBeKept() = runTest {
        ownerPin.setPin("482915")
        val before = ownerPin.announced()
        val v = atOwnerPin()
        assertTrue(v.state.value.ownerPinExists)
        v.keepOwnerPin()
        advanceUntilIdle()
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertEquals(before, ownerPin.announced())
    }

    @Test fun aStoreFailureStaysOnTheStepWithAnError() = runTest {
        val v = atOwnerPin()
        opinBlobs.failStoreOf = "opin_state"
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertEquals("The PIN could not be saved on this phone. Try again.", v.state.value.ownerPinError)
        assertFalse(v.state.value.busy)
        assertNull(v.state.value.qr)
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun theCodeIsRefusedWhenThePinIsGone() = runTest {
        val v = atOwnerPin()
        ownerPin.setPin("482915")
        v.keepOwnerPin()
        opinBlobs.map.remove("opin_state") // lost between the step and the code
        advanceUntilIdle()
        // keepOwnerPin saw the PIN, preparePair then sees it gone and returns to the PIN step
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertNull(v.state.value.qr)
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun backFromThePinStepGoesToWifi() = runTest {
        val v = atOwnerPin()
        assertTrue(v.back())
        assertEquals(WizardStep.WIFI, v.state.value.step)
    }

    @Test fun aResumedWizardWithoutAPinReturnsToThePinStep() = runTest {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("T", "tok", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
    }

    // ── Replacing a PIN needs the unlock (final review I1) ──────────────────

    @Test fun aFirstPinNeedsNoUnlock() = runTest {
        val v = atOwnerPin()
        assertFalse(v.state.value.ownerPinLocked)
    }

    @Test fun replacingAPinIsRefusedWithoutAnUnlock() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        assertTrue(v.state.value.ownerPinLocked)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.ownerPinError)
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun replacingAPinWorksAfterAnUnlock() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        assertFalse(v.state.value.ownerPinLocked)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
        assertEquals(WizardStep.PAIR, v.state.value.step)
    }

    @Test fun aPhoneWithNoScreenLockMayReplaceIt() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.ShowWithWarning)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
    }

    @Test fun aFailedUnlockLeavesItLockedAndSaysWhy() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Refuse(OPIN_UNLOCK_FAILED))
        assertFalse(v.holdsOwnerPinGrant)
        assertTrue(v.state.value.ownerPinLocked)
        assertEquals(OPIN_UNLOCK_FAILED, v.state.value.ownerPinError)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun aGrantedReplaceWhoseStoreFailsKeepsTheOldPin() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        opinBlobs.failStoreOf = "opin_state"
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals(OPIN_SAVE_FAILED, v.state.value.ownerPinError)
        opinBlobs.failStoreOf = null
        assertEquals("482915", ownerPin.pin())
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
    }

    @Test fun aDamagedValueIsRefusedWithoutAnUnlock() = runTest {
        opinBlobs.map["opin_state"] = "garbage"
        val v = atOwnerPin()
        assertFalse(v.state.value.ownerPinExists) // nothing to keep
        assertTrue(v.state.value.ownerPinLocked)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.ownerPinError)
        assertEquals("garbage", opinBlobs.map["opin_state"])
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
    }

    @Test fun anUnreadableStoreIsRefusedWithoutAnUnlockAndLogged() = runTest {
        ownerPin.setPin("482915")
        opinBlobs.failLoadOf = "opin_state"
        val v = atOwnerPin()
        assertTrue(v.state.value.ownerPinLocked)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.ownerPinError)
        opinBlobs.failLoadOf = null
        assertEquals("482915", ownerPin.pin())
        assertTrue(logs.toString(), logs.any { it.contains("IllegalStateException") })
        assertFalse(logs.any { it.contains("cannot decrypt") })
    }

    @Test fun aDoubleTapWhileSavingRunsSetPinOnce() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482915")
        v.submitOwnerPin("482915", "482915")
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals(1, opinBlobs.storeCount["opin_state"])
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun theGrantIsDroppedAfterASave() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertFalse(v.holdsOwnerPinGrant)
        v.back()
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertTrue(v.state.value.ownerPinLocked)
        v.submitOwnerPin("584730", "584730")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
        assertEquals(OPIN_NEEDS_UNLOCK, v.state.value.ownerPinError)
    }

    @Test fun theGrantIsDroppedWhenTheStepIsLeft() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        assertTrue(v.holdsOwnerPinGrant)
        assertTrue(v.back())
        assertFalse(v.holdsOwnerPinGrant)
        v.submitWifi()
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun theGrantIsDroppedByKeepIt() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        v.keepOwnerPin()
        assertFalse(v.holdsOwnerPinGrant)
        advanceUntilIdle()
        v.back(); v.editWifi("Shop WiFi", SECRET_PASS); v.submitWifi()
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun anUnlockOutsideThePinStepGrantsNothing() = runTest {
        ownerPin.setPin("482915")
        val v = atWifiWithExistingWallet()
        v.ownerPinUnlocked(PinReveal.Show)
        assertFalse(v.holdsOwnerPinGrant)
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
    }

    // ── Ending the step (final review M1, M2) ────────────────────────────────

    @Test fun aResumedPairedShopEndsDoneAfterSavingThePin() = runTest {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("T", "tok", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals(WizardStep.DONE, v.state.value.step)
        assertEquals("PIN saved. The terminal will pick it up within a minute.", v.state.value.doneNote)
        assertTrue(ports.minted.isEmpty())
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun aResumedPairedShopThatGoesThroughWifiStillGetsACode() = runTest {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("T", "tok", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), listOf(merchantAccount()), merchantPhrasePending = false)
        assertTrue(v.back())
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertNotNull(v.state.value.qr)
        assertNull(v.state.value.doneNote)
    }

    @Test fun aFreshSetupNeverShowsTheDoneNote() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertNull(v.state.value.doneNote)
    }

    @Test fun theGrantIsDroppedWhenTheWizardCloses() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        v.ownerPinUnlocked(PinReveal.Show)
        v.finish()
        assertFalse(v.holdsOwnerPinGrant)
    }

    // ── A terminal already paired keeps the PIN it knows (cross-repo review I2) ──

    /** A re-run for a shop whose terminal already holds the pairing key "tid-A" and the PIN 482915. */
    private fun TestScope.atOwnerPinForAPairedTerminalWithAPin(): OnboardingViewModel {
        store.savePairingTokenId("tid-A")
        assertTrue(ownerPin.setPin("482915"))
        ports.tokenId = "tid-B"
        return atOwnerPin()
    }

    @Test fun aPairedTerminalWithAPinIsOfferedOnlyKeepIt() = runTest {
        val v = atOwnerPinForAPairedTerminalWithAPin()
        assertTrue(v.state.value.ownerPinExists)
        assertTrue(v.state.value.ownerPinChangeInSettings)
    }

    @Test fun aPairedTerminalsPinIsNotReplacedWithoutAnUnlock() = runTest {
        val v = atOwnerPinForAPairedTerminalWithAPin()
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(OPIN_CHANGE_IN_SETTINGS, v.state.value.ownerPinError)
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertTrue(ports.minted.isEmpty())
    }

    @Test fun aPairedTerminalsPinIsNotReplacedEvenAfterAnUnlock() = runTest {
        val v = atOwnerPinForAPairedTerminalWithAPin()
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(OPIN_CHANGE_IN_SETTINGS, v.state.value.ownerPinError)
        assertTrue(v.state.value.ownerPinLocked)
        assertEquals(WizardStep.OWNER_PIN, v.state.value.step)
        assertTrue(ports.minted.isEmpty())
        assertEquals("tid-A", store.pairingTokenId())
    }

    @Test fun aTerminalLinkAloneCountsAsPaired() = runTest {
        store.saveLink(TerminalLink("T", "tok", "1.0"))
        assertTrue(ownerPin.setPin("482915"))
        val v = atOwnerPin()
        assertTrue(v.state.value.ownerPinChangeInSettings)
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(OPIN_CHANGE_IN_SETTINGS, v.state.value.ownerPinError)
    }

    @Test fun aPairedTerminalCanKeepItsPinAndGetTheCode() = runTest {
        val v = atOwnerPinForAPairedTerminalWithAPin()
        v.keepOwnerPin()
        advanceUntilIdle()
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertNotNull(v.state.value.qr)
        assertEquals("tid-B", store.pairingTokenId())
        assertEquals("482915", ownerPin.pin())
    }

    @Test fun withoutAPairedTerminalAPinCanStillBeChangedAfterTheUnlock() = runTest {
        ownerPin.setPin("482915")
        val v = atOwnerPin()
        assertFalse(v.state.value.ownerPinChangeInSettings)
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
        assertEquals(WizardStep.PAIR, v.state.value.step)
    }

    @Test fun thisRunsOwnCodeDoesNotCountAsAPairedTerminal() = runTest {
        // A first set-up reaches the code (its own key is now saved), then goes back: no terminal holds that key yet.
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals("tid-1", store.pairingTokenId())
        v.back()
        v.editWifi("Shop WiFi", SECRET_PASS)
        v.submitWifi()
        assertFalse(v.state.value.ownerPinChangeInSettings)
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
    }

    @Test fun aPairedTerminalWithoutAPinStillSetsOneThroughWifi() = runTest {
        store.savePairingTokenId("tid-A")
        val v = atOwnerPin()
        assertFalse(v.state.value.ownerPinChangeInSettings)
        v.submitOwnerPin("482915", "482915")
        advanceUntilIdle()
        assertEquals("482915", ownerPin.pin())
        assertEquals(WizardStep.PAIR, v.state.value.step)
    }

    @Test fun aDamagedValueOfAPairedTerminalIsRepairedAndEndsDoneWithoutACode() = runTest {
        store.savePairingTokenId("tid-A")
        opinBlobs.map["opin_state"] = "garbage"
        val v = atOwnerPin()
        assertFalse(v.state.value.ownerPinChangeInSettings)
        v.ownerPinUnlocked(PinReveal.Show)
        v.submitOwnerPin("739162", "739162")
        advanceUntilIdle()
        assertEquals("739162", ownerPin.pin())
        assertEquals(WizardStep.DONE, v.state.value.step)
        assertEquals("PIN saved. The terminal will pick it up within a minute.", v.state.value.doneNote)
        assertTrue(ports.minted.isEmpty())
        assertEquals("tid-A", store.pairingTokenId())
    }

    @Test fun abandoningARerunAfterTheCodeWasShownRestoresTheTerminalsKey() = runTest {
        // The code was shown (the saved id swapped to this run's key), then the owner went back and left.
        val v = atOwnerPinForAPairedTerminalWithAPin()
        v.keepOwnerPin()
        advanceUntilIdle()
        assertEquals("tid-B", store.pairingTokenId())
        assertTrue(v.back())
        v.finish()
        advanceUntilIdle()
        assertEquals("tid-A", store.pairingTokenId())
        assertEquals(listOf("tid-B"), ports.revoked)
    }

    @Test fun backDuringASaveStaysWhereBackWent() = runTest {
        val v = atOwnerPin()
        v.submitOwnerPin("482915", "482915")
        assertTrue(v.back())
        advanceUntilIdle()
        assertEquals(WizardStep.WIFI, v.state.value.step)
        assertTrue(ports.minted.isEmpty())
        assertEquals("482915", ownerPin.pin())
    }

    // ── Pairing again cuts off the terminal already paired: the wizard says so first ──

    @Test fun aShopWithAPairedTerminalIsWarnedBeforeANewCode() = runTest {
        store.savePairingTokenId("tid-A")
        val v = atWifiWithExistingWallet()
        assertTrue(v.state.value.alreadyPaired)
    }

    @Test fun aFirstSetUpCarriesNoPairAgainWarning() = runTest {
        val v = atWifiWithExistingWallet()
        assertFalse(v.state.value.alreadyPaired)
    }
}
