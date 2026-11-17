package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.native.Intent
import com.wyltek.wallet.feedback.MerchantProfile
import com.wyltek.wallet.feedback.TerminalLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingRoutesTest {
    private val addr = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
    private val sample = MerchantProfile("Jane Doe", "Jane's Kiosk", "Nairobi, Kenya", addr)
    private val tok64 = "a".repeat(64)
    private val otherAddr = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqfzyg3zyg3zyg3zyg3zyg3zyg3zyg3zygssd2hqn"
    private val thirdAddr = "ckb1qyq9qjett7ngswt065q5t5ypk0p6c9sgqdlq8gfx5c"

    private fun account(id: String, vararg addresses: String) = com.wyltek.wallet.core.model.WalletAccount(
        id = id, name = id, type = com.wyltek.wallet.core.model.AccountType.CLASSIC,
        network = com.wyltek.wallet.core.model.NetworkType.MAINNET,
        addresses = addresses.map {
            com.wyltek.wallet.core.model.CkbAddress(
                it, com.wyltek.wallet.core.model.LockScript("0x" + "00".repeat(32), "type", "0x"),
                com.wyltek.wallet.core.model.NetworkType.MAINNET, com.wyltek.wallet.core.model.AddressFormatVersion.CKB2021
            )
        },
        createdAt = 0L
    )

    private class Fake(
        val profile: MerchantProfileResult = MerchantProfileResult.BadToken,
        val hello: TerminalHelloResult = TerminalHelloResult.BadToken,
    ) : AgentDispatchPort {
        var profileCalls = 0; var helloCalls = 0
        var seenToken: String? = null; var seenHello: TerminalHello? = null
        override suspend fun dispatch(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = DispatchResult.Denied("n/a")
        override suspend fun pendingStatus(id: Long): IntentStatusResponse? = null
        override suspend fun accounts(): List<AccountInfo> = emptyList()
        override suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = "x"
        override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? = null
        override suspend fun proxyChainRead(token: String, method: String, rawBody: String) = ChainProxyResult.BadToken
        override suspend fun merchantProfile(token: String, sourceIp: String, nowUnix: Long): MerchantProfileResult { profileCalls++; seenToken = token; return profile }
        override suspend fun terminalHello(token: String, hello: TerminalHello, sourceIp: String, nowUnix: Long): TerminalHelloResult { helloCalls++; seenToken = token; seenHello = hello; return this.hello }
    }
    private val hdr: (String) -> String? = { if (it == "x-device-token") "tok" else null }
    private val noHdr: (String) -> String? = { null }
    private fun helloBody(label: String = "Counter 1", token: String = tok64, fw: String = "1.0.0") =
        """{"label":"$label","feedback_token":"$token","fw":"$fw"}"""

    // ---- profile route
    @Test fun profile_without_token_never_reaches_port() = runBlocking {
        val p = Fake(profile = MerchantProfileResult.Ok(sample))
        assertEquals(401, routeAgentRequest("GET", "/v1/merchant/profile", noHdr, "", p).status)
        assertEquals(0, p.profileCalls)
    }
    @Test fun profile_bad_token_401_notset_404() = runBlocking {
        assertEquals(401, routeAgentRequest("GET", "/v1/merchant/profile", hdr, "", Fake(profile = MerchantProfileResult.BadToken)).status)
        assertEquals(404, routeAgentRequest("GET", "/v1/merchant/profile", hdr, "", Fake(profile = MerchantProfileResult.NotSet)).status)
    }
    @Test fun profile_ok_exact_compact_body() = runBlocking {
        val p = Fake(profile = MerchantProfileResult.Ok(sample))
        val r = routeAgentRequest("GET", "/v1/merchant/profile", hdr, "", p)
        assertEquals(200, r.status)
        assertEquals("application/json", r.contentType)
        assertEquals("""{"name":"Jane Doe","business_name":"Jane's Kiosk","location":"Nairobi, Kenya","ckb_address":"$addr"}""", r.body)
        assertEquals("tok", p.seenToken)
    }
    @Test fun profile_router_refuses_to_emit_an_invalid_profile() = runBlocking {
        val bad = sample.copy(name = "Ja\"ne")
        assertEquals(404, routeAgentRequest("GET", "/v1/merchant/profile", hdr, "", Fake(profile = MerchantProfileResult.Ok(bad))).status)
    }

    // ---- hello route
    @Test fun hello_without_token_never_reaches_port() = runBlocking {
        val p = Fake(hello = TerminalHelloResult.Ok)
        assertEquals(401, routeAgentRequest("POST", "/v1/terminal/hello", noHdr, helloBody(), p).status)
        assertEquals(0, p.helloCalls)
    }
    @Test fun hello_bad_token_401() = runBlocking {
        assertEquals(401, routeAgentRequest("POST", "/v1/terminal/hello", hdr, helloBody(), Fake(hello = TerminalHelloResult.BadToken)).status)
    }
    @Test fun hello_ok_200_and_port_gets_parsed_hello() = runBlocking {
        val p = Fake(hello = TerminalHelloResult.Ok)
        val r = routeAgentRequest("POST", "/v1/terminal/hello", hdr, helloBody(), p)
        assertEquals(200, r.status); assertEquals("""{"ok":true}""", r.body)
        assertEquals(TerminalHello("Counter 1", tok64, "1.0.0"), p.seenHello)
    }
    @Test fun hello_port_bad_request_is_400() = runBlocking {
        assertEquals(400, routeAgentRequest("POST", "/v1/terminal/hello", hdr, helloBody(), Fake(hello = TerminalHelloResult.BadRequest)).status)
    }
    @Test fun hello_invalid_bodies_are_400_and_never_reach_port() = runBlocking {
        val bodies = listOf(
            "not json", "{}", helloBody(token = "a".repeat(63)), helloBody(token = "A".repeat(64)),
            helloBody(label = "x".repeat(32)), helloBody(fw = ""), helloBody(fw = "1.0.0.0.0.0.0.0"), helloBody(fw = "1 0"),
            helloBody(label = "a\\\\b"),
            helloBody(label = "x".repeat(600)),
        )
        for (b in bodies) {
            val p = Fake(hello = TerminalHelloResult.Ok)
            assertEquals("body: ${b.take(60)}", 400, routeAgentRequest("POST", "/v1/terminal/hello", hdr, b, p).status)
            assertEquals(0, p.helloCalls)
        }
    }
    @Test fun hello_empty_token_and_empty_label_are_accepted() = runBlocking {
        val p = Fake(hello = TerminalHelloResult.Ok)
        assertEquals(200, routeAgentRequest("POST", "/v1/terminal/hello", hdr, helloBody(label = "", token = ""), p).status)
    }
    @Test fun wrong_methods_are_404() = runBlocking {
        val p = Fake()
        assertEquals(404, routeAgentRequest("POST", "/v1/merchant/profile", hdr, "", p).status)
        assertEquals(404, routeAgentRequest("GET", "/v1/terminal/hello", hdr, "", p).status)
    }

    // ---- pure logic
    @Test fun helloValid_limits() {
        assertTrue(helloValid(TerminalHello("x".repeat(31), "", "a.B_c-1")))
        assertFalse(helloValid(TerminalHello("x".repeat(32), "", "1")))
        assertFalse(helloValid(TerminalHello("a\"b", "", "1")))
        assertFalse(helloValid(TerminalHello("aé", "", "1")))
        assertFalse(helloValid(TerminalHello("a\nb", "", "1")))
        assertFalse(helloValid(TerminalHello("", "", "")))
        assertTrue(helloValid(TerminalHello("", "", "x".repeat(12))))
        assertFalse(helloValid(TerminalHello("", "", "x".repeat(13))))
        assertFalse(helloValid(TerminalHello("", "g".repeat(64), "1")))
        assertFalse(helloValid(TerminalHello("", "a".repeat(65), "1")))
    }
    @Test fun merchantProfileReply_invalid_or_missing_is_notset() {
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(null, addr))
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(sample.copy(name = ""), addr))
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(sample.copy(ckb_address = "ckt1bad"), "ckt1bad"))
        assertEquals(MerchantProfileResult.Ok(sample), merchantProfileReply(sample, addr))
    }
    @Test fun merchantProfileReply_only_for_the_tokens_own_account() {
        // A token bound to another wallet must not be told this shop's receiving address (final review item 4).
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(sample, otherAddr))
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(sample, null))
        assertEquals(MerchantProfileResult.NotSet, merchantProfileReply(sample, ""))
        assertEquals(MerchantProfileResult.Ok(sample), merchantProfileReply(sample, addr))
    }
    @Test fun firstAddressOfBoundAccount_resolves_the_accounts_first_address() {
        val shop = account("shop", addr, otherAddr)
        val other = account("other", thirdAddr)
        assertEquals(addr, firstAddressOfBoundAccount(addr, listOf(other, shop)))
        // Bound to the account's second address: the account's first address is what counts.
        assertEquals(addr, firstAddressOfBoundAccount(otherAddr, listOf(other, shop)))
        assertEquals(thirdAddr, firstAddressOfBoundAccount(thirdAddr, listOf(other, shop)))
        // The bound account is gone from this phone.
        assertNull(firstAddressOfBoundAccount(addr, listOf(other)))
        assertNull(firstAddressOfBoundAccount(addr, emptyList()))
    }
    @Test fun terminalIdToKeep_decision() {
        val prev = TerminalLink("a", tok64, "1", "t_1")
        assertEquals("t_1", terminalIdToKeep(prev, tok64))
        assertNull(terminalIdToKeep(prev, "b".repeat(64)))
        assertNull(terminalIdToKeep(prev, ""))
        assertNull(terminalIdToKeep(prev.copy(feedbackToken = ""), ""))
        assertNull(terminalIdToKeep(null, ""))
        assertNull(terminalIdToKeep(null, tok64))
    }
    @Test fun terminalTokenAllowed_table() {
        assertFalse(terminalTokenAllowed(found = false, revoked = false, tokenId = "a", pairingTokenId = "a"))
        assertFalse(terminalTokenAllowed(found = true, revoked = true, tokenId = "a", pairingTokenId = "a"))
        assertFalse(terminalTokenAllowed(found = true, revoked = false, tokenId = "a", pairingTokenId = null))
        assertFalse(terminalTokenAllowed(found = true, revoked = false, tokenId = "a", pairingTokenId = "b"))
        assertTrue(terminalTokenAllowed(found = true, revoked = false, tokenId = "a", pairingTokenId = "a"))
    }
    @Test fun profile_reply_is_trimmed_and_has_no_control_characters() = runBlocking {
        val stored = sample.copy(name = "Jane\n", business_name = "\tShop ")
        val reply = merchantProfileReply(stored, addr)
        assertEquals(MerchantProfileResult.Ok(sample.copy(name = "Jane", business_name = "Shop")), reply)
        val r = routeAgentRequest("GET", "/v1/merchant/profile", hdr, "", Fake(profile = reply))
        assertEquals(200, r.status)
        assertTrue(r.body.contains("\"name\":\"Jane\"") && r.body.contains("\"business_name\":\"Shop\""))
        assertTrue(r.body.all { it.code >= 0x20 })
    }
    @Test fun hello_label_with_double_quote_is_400() = runBlocking {
        val p = Fake(hello = TerminalHelloResult.Ok)
        assertEquals(400, routeAgentRequest("POST", "/v1/terminal/hello", hdr, """{"label":"a\"b","feedback_token":"","fw":"1"}""", p).status)
        assertEquals(0, p.helloCalls)
    }
    @Test fun hello_toString_redacts_token() {
        val s = TerminalHello("L", tok64, "1").toString()
        assertFalse(s.contains(tok64)); assertTrue(s.contains("<redacted>"))
    }
}
