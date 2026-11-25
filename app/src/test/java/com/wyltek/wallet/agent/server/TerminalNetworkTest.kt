package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.model.AccountType
import com.wyltek.wallet.core.model.AddressFormatVersion
import com.wyltek.wallet.core.model.CkbAddress
import com.wyltek.wallet.core.model.LockScript
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.model.WalletAccount
import com.wyltek.wallet.core.native.Intent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalNetworkTest {
    private val secp = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8"
    private val shopArgs = "0x" + "11".repeat(20)
    private val otherArgs = "0x" + "22".repeat(20)

    private fun account(id: String, network: NetworkType, address: String, args: String, codeHash: String = secp, hashType: String = "type") =
        WalletAccount(
            id = id, name = id, type = AccountType.CLASSIC, network = network,
            addresses = listOf(CkbAddress(address, LockScript(codeHash, hashType, args), network, AddressFormatVersion.CKB2021)),
            createdAt = 0L
        )

    private val shop = account("shop", NetworkType.MAINNET, "ckb1shop", shopArgs)
    private val shopTwin = account("shop-testnet", NetworkType.TESTNET, "ckt1shop", shopArgs)
    private val stranger = account("stranger", NetworkType.TESTNET, "ckt1stranger", otherArgs)
    private val play = account("play", NetworkType.TESTNET, "ckt1play", otherArgs)
    private val playTwin = account("play-mainnet", NetworkType.MAINNET, "ckb1play", otherArgs)

    // ---- the effective account rule: all four network combinations

    @Test fun mainnetToken_appOnMainnet_isServedOnTheBoundAccount() {
        assertSame(shop, effectiveAccount(shop, listOf(shop, shopTwin), NetworkType.MAINNET))
    }

    @Test fun mainnetToken_appOnTestnet_followsToTheTestnetTwin() {
        assertSame(shopTwin, effectiveAccount(shop, listOf(stranger, shop, shopTwin), NetworkType.TESTNET))
        assertSame(shopTwin, effectiveAccountFor("ckb1shop", listOf(stranger, shop, shopTwin), NetworkType.TESTNET))
    }

    @Test fun testnetToken_appOnTestnet_isServedOnTheBoundAccount() {
        assertSame(play, effectiveAccount(play, listOf(play, playTwin), NetworkType.TESTNET))
    }

    /** A pairing must not gain authority over real money it was not given: testnet tokens never move to mainnet. */
    @Test fun testnetToken_isNeverServedOnMainnet_evenWithAMainnetTwinAndTheAppOnMainnet() {
        for (app in NetworkType.values()) {
            assertSame("app on $app", play, effectiveAccount(play, listOf(playTwin, play), app))
            assertEquals("app on $app", NetworkType.TESTNET, effectiveAccountFor("ckt1play", listOf(playTwin, play), app)?.network)
        }
    }

    @Test fun noAccountListEverTurnsATestnetTokenIntoMainnet() {
        val everyone = listOf(shop, shopTwin, stranger, play, playTwin)
        for (bound in everyone.filter { it.network != NetworkType.MAINNET })
            for (app in NetworkType.values())
                assertEquals(NetworkType.TESTNET, effectiveAccount(bound, everyone, app).network)
    }

    // ---- no twin: fall back to the bound account

    @Test fun missingTwin_staysOnTheBoundAccount() {
        assertSame(shop, effectiveAccount(shop, listOf(shop), NetworkType.TESTNET))
        assertSame(shop, effectiveAccount(shop, listOf(shop, stranger), NetworkType.TESTNET))
    }

    @Test fun twinMustHaveTheSameLockScript_args_codeHash_and_hashType() {
        val otherArgsTwin = account("t1", NetworkType.TESTNET, "ckt1a", otherArgs)
        val otherCodeTwin = account("t2", NetworkType.TESTNET, "ckt1b", shopArgs, codeHash = "0x" + "ab".repeat(32))
        val otherTypeTwin = account("t3", NetworkType.TESTNET, "ckt1c", shopArgs, hashType = "data1")
        assertSame(shop, effectiveAccount(shop, listOf(shop, otherArgsTwin, otherCodeTwin, otherTypeTwin), NetworkType.TESTNET))
    }

    @Test fun twinIsMatchedOnItsFirstAddressOnly() {
        val secondAddressOnly = WalletAccount(
            id = "hybrid", name = "hybrid", type = AccountType.CLASSIC, network = NetworkType.TESTNET,
            addresses = listOf(
                CkbAddress("ckt1first", LockScript(secp, "type", otherArgs), NetworkType.TESTNET, AddressFormatVersion.CKB2021),
                CkbAddress("ckt1second", LockScript(secp, "type", shopArgs), NetworkType.TESTNET, AddressFormatVersion.CKB2021),
            ),
            createdAt = 0L
        )
        assertSame(shop, effectiveAccount(shop, listOf(shop, secondAddressOnly), NetworkType.TESTNET))
    }

    @Test fun aMainnetAccountWithTheSameLockIsNotATwin() {
        val mainnetCopy = account("copy", NetworkType.MAINNET, "ckb1copy", shopArgs)
        assertSame(shop, effectiveAccount(shop, listOf(mainnetCopy, shop), NetworkType.TESTNET))
    }

    @Test fun hexCaseDoesNotMatterForTheLock() {
        val upper = account("up", NetworkType.TESTNET, "ckt1up", shopArgs.uppercase().replace("0X", "0x"))
        assertSame(upper, effectiveAccount(shop, listOf(shop, upper), NetworkType.TESTNET))
    }

    @Test fun devnetAppNetworkDoesNotMoveAnything() {
        assertSame(shop, effectiveAccount(shop, listOf(shop, shopTwin), NetworkType.DEVNET))
    }

    @Test fun boundAccountGone_isNull() {
        assertNull(effectiveAccountFor("ckb1shop", listOf(shopTwin, stranger), NetworkType.TESTNET))
        assertNull(effectiveAccountFor("ckb1shop", emptyList(), NetworkType.MAINNET))
    }

    // ---- recipient guard

    @Test fun recipientMustBeWrittenForTheNetwork() {
        assertTrue(recipientOnNetwork("ckb1qyq9qjett7ngswt065q5t5ypk0p6c9sgqdlq8gfx5c", NetworkType.MAINNET))
        assertTrue(recipientOnNetwork("ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsq", NetworkType.TESTNET))
        assertFalse(recipientOnNetwork("ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsq", NetworkType.MAINNET))
        assertFalse(recipientOnNetwork("ckb1qyq9qjett7ngswt065q5t5ypk0p6c9sgqdlq8gfx5c", NetworkType.TESTNET))
        assertTrue(recipientOnNetwork("CKB1QYQ", NetworkType.MAINNET))
        assertFalse(recipientOnNetwork("ckb", NetworkType.MAINNET))
        assertTrue(recipientOnNetwork("", NetworkType.MAINNET))
        assertTrue(recipientOnNetwork("", NetworkType.TESTNET))
    }

    // ---- the note after a network switch

    @Test fun note_followsToTestnet_andBack() {
        val accounts = listOf(shop, shopTwin)
        assertEquals(
            "Your terminal follows this change within about a minute and will show a notice. It will take testnet payments only until you switch back.",
            networkSwitchNote("ckb1shop", accounts, NetworkType.TESTNET)
        )
        assertEquals(
            "Your terminal follows this change within about a minute and will show a notice.",
            networkSwitchNote("ckb1shop", accounts, NetworkType.MAINNET)
        )
    }

    @Test fun note_noTwin_terminalStaysOnMainnet() {
        assertEquals("Your terminal stays on mainnet.", networkSwitchNote("ckb1shop", listOf(shop, stranger), NetworkType.TESTNET))
    }

    @Test fun note_nothingToSay_withoutATerminal_orForATestnetTerminal() {
        assertNull(networkSwitchNote(null, listOf(shop, shopTwin), NetworkType.TESTNET))
        assertNull(networkSwitchNote("ckb1gone", listOf(shop, shopTwin), NetworkType.TESTNET))
        assertNull(networkSwitchNote("ckt1play", listOf(play, playTwin), NetworkType.MAINNET))
    }

    // ---- the route

    private class Fake(val network: TerminalNetworkResult = TerminalNetworkResult.BadToken) : AgentDispatchPort {
        var calls = 0; var seenToken: String? = null
        override suspend fun dispatch(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = DispatchResult.Denied("n/a")
        override suspend fun pendingStatus(id: Long): IntentStatusResponse? = null
        override suspend fun accounts(): List<AccountInfo> = emptyList()
        override suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = "x"
        override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? = null
        override suspend fun proxyChainRead(token: String, method: String, rawBody: String) = ChainProxyResult.BadToken
        override suspend fun terminalNetwork(token: String, sourceIp: String, nowUnix: Long): TerminalNetworkResult { calls++; seenToken = token; return network }
    }
    private val hdr: (String) -> String? = { if (it == "x-device-token") "tok" else null }

    @Test fun network_without_token_is_401_and_never_reaches_port() = runBlocking {
        val p = Fake(TerminalNetworkResult.Ok(NetworkType.MAINNET))
        assertEquals(401, routeAgentRequest("GET", "/v1/terminal/network", { null }, "", p).status)
        assertEquals(0, p.calls)
    }

    @Test fun network_bad_token_is_401_with_no_body() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr, "", Fake(TerminalNetworkResult.BadToken))
        assertEquals(401, r.status); assertEquals("", r.body)
    }

    @Test fun network_port_default_is_bad_token() = runBlocking {
        val bare = object : AgentDispatchPort {
            override suspend fun dispatch(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = DispatchResult.Denied("n/a")
            override suspend fun pendingStatus(id: Long): IntentStatusResponse? = null
            override suspend fun accounts(): List<AccountInfo> = emptyList()
            override suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = "x"
            override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? = null
            override suspend fun proxyChainRead(token: String, method: String, rawBody: String) = ChainProxyResult.BadToken
        }
        assertEquals(401, routeAgentRequest("GET", "/v1/terminal/network", hdr, "", bare).status)
    }

    @Test fun network_mainnet_exact_body() = runBlocking {
        val p = Fake(TerminalNetworkResult.Ok(NetworkType.MAINNET))
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr, "", p)
        assertEquals(200, r.status)
        assertEquals("application/json", r.contentType)
        assertEquals("{\"network\":\"mainnet\"}", r.body)
        assertEquals("tok", p.seenToken)
    }

    @Test fun network_testnet_exact_body() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr, "", Fake(TerminalNetworkResult.Ok(NetworkType.TESTNET)))
        assertEquals(200, r.status)
        assertEquals("application/json", r.contentType)
        assertEquals("{\"network\":\"testnet\"}", r.body)
    }

    @Test fun network_devnet_is_never_called_mainnet() = runBlocking {
        assertEquals("{\"network\":\"testnet\"}",
            routeAgentRequest("GET", "/v1/terminal/network", hdr, "", Fake(TerminalNetworkResult.Ok(NetworkType.DEVNET))).body)
    }

    @Test fun network_wrong_method_is_404() = runBlocking {
        assertEquals(404, routeAgentRequest("POST", "/v1/terminal/network", hdr, "", Fake(TerminalNetworkResult.Ok(NetworkType.MAINNET))).status)
    }

    @Test fun chainRead_isAnsweredOnlyWhenTerminalAndPhoneAgree() {
        val M = NetworkType.MAINNET; val T = NetworkType.TESTNET
        // The terminal says its network: it must be the one it is served on.
        assertTrue(chainReadNetworkOk("mainnet", bound = M, served = M))
        assertTrue(chainReadNetworkOk("testnet", bound = M, served = T))
        assertTrue(chainReadNetworkOk("testnet", bound = T, served = T))
        assertFalse(chainReadNetworkOk("mainnet", bound = M, served = T))   // Vault switched, terminal not yet
        assertFalse(chainReadNetworkOk("testnet", bound = M, served = M))   // Vault switched back, terminal not yet
        assertFalse(chainReadNetworkOk("", bound = M, served = M))
        assertFalse(chainReadNetworkOk("MAINNET", bound = M, served = M))
        // A terminal that sends nothing (older firmware) is answered only on the account it is bound to.
        assertTrue(chainReadNetworkOk(null, bound = M, served = M))
        assertTrue(chainReadNetworkOk(null, bound = T, served = T))
        assertFalse(chainReadNetworkOk(null, bound = M, served = T))
    }

    @Test fun terminalIntent_sendsFollowTheNetwork_everythingElseStaysBound() {
        val main = account("m", NetworkType.MAINNET, "ckb1qmain", "0xaa")
        val twin = account("t", NetworkType.TESTNET, "ckt1qtwin", "0xaa")
        // Not following: a send needs a mainnet recipient; other ops run on the bound account as before.
        assertEquals(main, terminalExecutionAccount(main, main, "send_ckb", "ckb1qdest"))
        assertNull(terminalExecutionAccount(main, main, "send_ckb", "ckt1qdest"))
        assertNull(terminalExecutionAccount(main, main, "send_ckb", ""))
        assertEquals(main, terminalExecutionAccount(main, main, "dao", ""))
        assertEquals(main, terminalExecutionAccount(main, main, "messaging", "someone"))
        // Following: a send runs on the twin and only to a testnet recipient; nothing else runs at all.
        assertEquals(twin, terminalExecutionAccount(main, twin, "send_ckb", "ckt1qdest"))
        assertEquals(twin, terminalExecutionAccount(main, twin, "send_udt", "ckt1qdest"))
        assertNull(terminalExecutionAccount(main, twin, "send_ckb", "ckb1qdest"))   // asked on mainnet, approved on testnet
        assertNull(terminalExecutionAccount(main, twin, "dao", ""))
        assertNull(terminalExecutionAccount(main, twin, "messaging", "someone"))
    }

    // ---- the testnet twin the Vault makes on a switch

    private fun addr(a: String, network: NetworkType, args: String, codeHash: String = secp) =
        CkbAddress(a, LockScript(codeHash, "type", args), network, AddressFormatVersion.CKB2021)

    @Test fun twin_ofAMainnetSecpAccount_isATestnetAccountWithTheSameLock() {
        val twin = testnetTwinOf(shop, listOf(addr("ckt1shop", NetworkType.TESTNET, shopArgs.uppercase().replace("0X", "0x"))), "new-id", 77L)!!
        assertEquals("new-id", twin.id)
        assertEquals("shop (testnet)", twin.name)
        assertEquals(NetworkType.TESTNET, twin.network)
        assertEquals(shop.type, twin.type)
        assertEquals(77L, twin.createdAt)
        // What the follow needs: the saved twin is found as the sibling, and the terminal is served on it.
        assertSame(twin, testnetSiblingOf(shop, listOf(shop, twin)))
        assertSame(twin, effectiveAccount(shop, listOf(shop, twin), NetworkType.TESTNET))
    }

    @Test fun twin_isRefused_whenTheDerivedLockDiffers() {
        assertNull(testnetTwinOf(shop, listOf(addr("ckt1x", NetworkType.TESTNET, otherArgs)), "new-id", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckt1x", NetworkType.TESTNET, shopArgs, codeHash = "0x" + "ab".repeat(32))), "new-id", 0L))
    }

    @Test fun twin_isRefused_forATestnetSource_aMainnetAddress_orABadId() {
        assertNull(testnetTwinOf(play, listOf(addr("ckt1play", NetworkType.TESTNET, otherArgs)), "new-id", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckb1shop", NetworkType.MAINNET, shopArgs)), "new-id", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckb1shop", NetworkType.TESTNET, shopArgs)), "new-id", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckt1shop", NetworkType.TESTNET, shopArgs), addr("ckb1b", NetworkType.MAINNET, otherArgs)), "new-id", 0L))
        assertNull(testnetTwinOf(shop, emptyList(), "new-id", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckt1shop", NetworkType.TESTNET, shopArgs)), "", 0L))
        assertNull(testnetTwinOf(shop, listOf(addr("ckt1shop", NetworkType.TESTNET, shopArgs)), shop.id, 0L))
    }

    // ---- which account the wallet shows on a network

    @Test fun shown_keepsTheCurrentAccountWhileItIsOnTheNetwork() {
        assertSame(shop, accountShownOn(NetworkType.MAINNET, shop, listOf(playTwin, shop, shopTwin)))
    }

    @Test fun shown_movesToTheOldestAccountOnTheNewNetwork() {
        val older = shopTwin.copy(createdAt = 5L)
        val newer = stranger.copy(createdAt = 9L)
        assertSame(older, accountShownOn(NetworkType.TESTNET, shop, listOf(newer, shop, older)))
        assertSame(shop, accountShownOn(NetworkType.MAINNET, older, listOf(newer, shop, older)))
    }

    @Test fun shown_staysPut_whenNoAccountIsOnTheNetwork() {
        assertSame(shop, accountShownOn(NetworkType.TESTNET, shop, listOf(shop)))
        assertSame(shop, accountShownOn(NetworkType.TESTNET, null, listOf(shop)))
        assertNull(accountShownOn(NetworkType.TESTNET, null, emptyList()))
    }

    @Test fun shown_atStartUp_prefersTheAccountOnTheAppNetwork_whateverTheListOrder() {
        assertSame(shop, accountShownOn(NetworkType.MAINNET, null, listOf(shopTwin, shop)))
        assertSame(shopTwin, accountShownOn(NetworkType.TESTNET, null, listOf(shop, shopTwin)))
    }

    @Test fun shown_dropsACurrentAccountThatNoLongerExists() {
        assertSame(shopTwin, accountShownOn(NetworkType.TESTNET, stranger, listOf(shop, shopTwin)))
    }

    @Test fun walletSend_goesOnlyWhenAccountAppAndRecipientAgree() {
        assertNull(walletSendRefusal(shop, "ckb1qexample", NetworkType.MAINNET))
        assertNull(walletSendRefusal(shopTwin, "ckt1qexample", NetworkType.TESTNET))
    }

    @Test fun walletSend_refusesAnAccountLabelledForTheOtherNetwork() {
        assertEquals(SEND_REFUSED_ACCOUNT_NETWORK, walletSendRefusal(shop, "ckt1qexample", NetworkType.TESTNET))
        assertEquals(SEND_REFUSED_ACCOUNT_NETWORK, walletSendRefusal(shop, "ckb1qexample", NetworkType.TESTNET))
        assertEquals(SEND_REFUSED_ACCOUNT_NETWORK, walletSendRefusal(shopTwin, "ckb1qexample", NetworkType.MAINNET))
    }

    @Test fun walletSend_refusesARecipientOnTheOtherNetwork_orNone() {
        assertEquals(SEND_REFUSED_RECIPIENT_NETWORK, walletSendRefusal(shopTwin, "ckb1qexample", NetworkType.TESTNET))
        assertEquals(SEND_REFUSED_RECIPIENT_NETWORK, walletSendRefusal(shop, "ckt1qexample", NetworkType.MAINNET))
        assertEquals(SEND_REFUSED_RECIPIENT_NETWORK, walletSendRefusal(shop, "", NetworkType.MAINNET))
    }
}
