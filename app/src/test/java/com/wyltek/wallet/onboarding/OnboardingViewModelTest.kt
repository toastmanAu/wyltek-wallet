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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
private const val SECRET_PASS = "s3cret-shop-pass"
private const val SECRET_TOKEN = "En0KE2JpcmQtc2VjcmV0LXRva2VuLXZhbHVl"

private class MemBlobs : KeyValueBlobs {
    val map: MutableMap<String, String> = mutableMapOf()
    override fun load(key: String): String? = map[key]
    override fun store(key: String, value: String) { map[key] = value }
    override fun delete(key: String) { map.remove(key) }
}

private class FakePorts : OnboardingPorts {
    val minted: MutableList<TokenSpec> = mutableListOf()
    var tokenId: String = "tid-1"
    var gatewayStarts: Int = 0
    var gatewayOk: Boolean = true
    var tip: Long? = 18_500_000L
    var tipReads: Int = 0
    val flow = MutableSharedFlow<TerminalLink>(replay = 1)
    override val hellos: SharedFlow<TerminalLink> = flow
    override suspend fun ensureGatewayRunning(): Boolean { gatewayStarts++; return gatewayOk }
    override suspend fun deviceId(): String = "dev-123"
    override suspend fun tlsPinHex(): String = PIN
    override suspend fun mint(spec: TokenSpec): MintedToken { minted.add(spec); return MintedToken(SECRET_TOKEN, tokenId) }
    override suspend fun mainnetTip(): Long? { tipReads++; return tip }
}

private class FakeFlags : WizardFlags {
    var dismissedFlag = false
    override fun dismissed(): Boolean = dismissedFlag
    override fun setDismissed() { dismissedFlag = true }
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
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", ADDR)

    // A sibling scope on the test scheduler: advanceUntilIdle skips backgroundScope work, so it is not used here.
    private fun TestScope.vm() = OnboardingViewModel(store, ports, flags, scope = TestScope(StandardTestDispatcher(testScheduler)))

    /** A pre-existing eligible wallet with saved details, driven to the Wi-Fi step from Settings. */
    private fun TestScope.atWifiWithExistingWallet(): OnboardingViewModel {
        store.saveProfile(profile)
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), accountCount = 1, merchantPhrasePending = false)
        assertEquals(WizardStep.WIFI, v.state.value.step)
        return v
    }

    /** A wallet created in this run: auto-start, create, verify, account appears, details saved. */
    private fun TestScope.atWifiWithNewWallet(): OnboardingViewModel {
        val v = vm()
        v.start(WizardEntry.AUTO, null, accountCount = 0, merchantPhrasePending = false)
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
        advanceUntilIdle()
    }

    // ── Pair: token ──────────────────────────────────────────────────────────

    @Test fun reachingPairMintsExactlyOneWizardToken() = runTest {
        val v = atWifiWithExistingWallet()
        pair(v)
        assertEquals(WizardStep.PAIR, v.state.value.step)
        assertEquals(listOf(wizardTokenSpec(ADDR)), ports.minted)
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
        assertTrue(qr.combined.endsWith(""","start_block":"18500000"}"""))
        assertTrue(qr.pairingOnly.endsWith(""","start_block":"18500000"}"""))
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
        v.start(WizardEntry.SETTINGS, testnetAccount(), accountCount = 1, merchantPhrasePending = false)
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
        v.start(WizardEntry.SETTINGS, merchantAccount(), accountCount = 1, merchantPhrasePending = false)
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        v.editDetails("Njeri", "Café Njeri", "Nairobi")
        v.saveDetails()
        assertEquals(WizardStep.DETAILS, v.state.value.step)
        assertNull(store.profile())
        assertTrue(v.state.value.detailsErrors[FIELD_BUSINESS_NAME]!!.contains("é"))
    }

    @Test fun validDetailsSaveTrimmedWithTheEligibleAddress() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), accountCount = 1, merchantPhrasePending = false)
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
        v.start(WizardEntry.SETTINGS, merchantAccount(), accountCount = 1, merchantPhrasePending = false)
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
        v.start(WizardEntry.AUTO, null, accountCount = 0, merchantPhrasePending = false)
        assertEquals(WizardStep.WELCOME, v.state.value.step)
        v.justTheWallet()
        assertTrue(flags.dismissedFlag)
    }

    @Test fun completedSetupFromSettingsOpensAtWifi() = runTest {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("Counter", "fb", "1.0"))
        val v = vm()
        v.start(WizardEntry.SETTINGS, merchantAccount(), accountCount = 1, merchantPhrasePending = false)
        assertEquals(WizardStep.WIFI, v.state.value.step)
    }

    @Test fun ineligibleActiveAccountExplainsAndOffersCreation() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, testnetAccount(), accountCount = 1, merchantPhrasePending = false)
        assertEquals(WizardStep.CREATE_WALLET, v.state.value.step)
        assertNotNull(v.state.value.accountNote)
        assertNull(v.state.value.address)
    }

    @Test fun pendingMerchantPhraseResumesAtVerify() = runTest {
        val v = vm()
        v.start(WizardEntry.SETTINGS, null, accountCount = 0, merchantPhrasePending = true)
        assertEquals(WizardStep.VERIFY_PHRASE, v.state.value.step)
    }

    @Test fun failedCreationReturnsToCreate() = runTest {
        val v = vm()
        v.start(WizardEntry.AUTO, null, accountCount = 0, merchantPhrasePending = false)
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
        v.start(WizardEntry.AUTO, null, accountCount = 0, merchantPhrasePending = false)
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
}
