package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.native.Intent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalOwnerPinRoutesTest {
    private val addr = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
    private val sample = com.wyltek.wallet.feedback.MerchantProfile(
        name = "Jane Doe", business_name = "Jane's Kiosk", location = "Nairobi, Kenya", ckb_address = addr
    )

    private class Fake(
        val network: TerminalNetworkResult = TerminalNetworkResult.Ok(NetworkType.MAINNET),
        val profile: MerchantProfileResult = MerchantProfileResult.BadToken,
        val announce: String? = null,
        val pin: TerminalPinResult = TerminalPinResult.BadToken,
        val announceThrows: Throwable? = null,
        val logo: String? = null,
    ) : AgentDispatchPort {
        var announceCalls = 0
        var reportedCalls = 0
        var seenPinHeader: String? = "unset"
        override suspend fun dispatch(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = DispatchResult.Denied("n/a")
        override suspend fun pendingStatus(id: Long): IntentStatusResponse? = null
        override suspend fun accounts(): List<AccountInfo> = emptyList()
        override suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = "x"
        override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? = null
        override suspend fun proxyChainRead(token: String, method: String, rawBody: String) = ChainProxyResult.BadToken
        override suspend fun terminalNetwork(token: String, sourceIp: String, nowUnix: Long) = network
        override suspend fun merchantProfile(token: String, sourceIp: String, nowUnix: Long) = profile
        override suspend fun terminalOwnerPinAnnounce(token: String, terminalPin: String?, nowUnix: Long, report: Boolean): String? {
            announceCalls++; if (report) reportedCalls++
            announceThrows?.let { throw it }; seenPinHeader = terminalPin; return announce
        }
        override suspend fun terminalOwnerPin(token: String) = pin
        override suspend fun terminalLogoAnnounce(token: String, terminalLogo: String?, nowUnix: Long): String? = logo
    }

    private fun hdr(pin: String? = null): (String) -> String? = {
        when (it) { "x-device-token" -> "tok"; "x-terminal-pin" -> pin; else -> null }
    }

    private val id = "4eb62e1a696d8fb8"
    private val record = ByteArray(60) { (it + 1).toByte() }

    @Test fun network_carriesTheHeader_bodyUnchanged() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = id))
        assertEquals(200, r.status)
        assertEquals("""{"network":"mainnet"}""", r.body)
        assertEquals(mapOf("x-terminal-pin" to id), r.headers)
    }

    @Test fun network_logoAndPin_bothHeaders_exactly() = runBlocking {
        val logoId = "0123456789abcdef"
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = id, logo = logoId))
        assertEquals(200, r.status)
        assertEquals("""{"network":"mainnet"}""", r.body)
        assertEquals(mapOf("x-terminal-logo" to logoId, "x-terminal-pin" to id), r.headers)
    }

    @Test fun network_noPin_noHeader() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = null))
        assertEquals(200, r.status)
        assertTrue(r.headers.isEmpty())
    }

    @Test fun network_badToken_401_noHeader_noAnnounce() = runBlocking {
        val p = Fake(network = TerminalNetworkResult.BadToken, announce = id)
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", p)
        assertEquals(401, r.status)
        assertTrue(r.headers.isEmpty())
        assertEquals(0, p.announceCalls)
    }

    @Test fun network_requestHeader_isFilteredThenPassedAndReported() = runBlocking {
        for (good in listOf(id, "none")) {
            val p = Fake(); routeAgentRequest("GET", "/v1/terminal/network", hdr(good), "", p)
            assertEquals(good, p.seenPinHeader); assertEquals(1, p.reportedCalls)
        }
        for (bad in listOf<String?>(null, "a".repeat(300), "NONE", id.uppercase(), id + "0", "$id\n")) {
            val p = Fake(); routeAgentRequest("GET", "/v1/terminal/network", hdr(bad), "", p)
            assertNull("[$bad]", p.seenPinHeader)
        }
    }

    @Test fun requestHeaderFilter_acceptsOnlySixteenLowerHexOrNone() {
        assertEquals(id, terminalOwnerPinHeaderOrNull(id))
        assertEquals("none", terminalOwnerPinHeaderOrNull("none"))
        for (bad in listOf(null, "", "NONE", id.uppercase(), id + "0", id.dropLast(1), "g".repeat(16), " $id", "None"))
            assertNull("[$bad]", terminalOwnerPinHeaderOrNull(bad))
    }

    @Test fun network_announceThrows_stillAnswers200_noHeader() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announceThrows = IllegalStateException("keystore")))
        assertEquals(200, r.status)
        assertEquals("""{"network":"mainnet"}""", r.body)
        assertTrue(r.headers.isEmpty())
    }

    @Test fun network_cancellationIsNotSwallowed() {
        val p = Fake(announceThrows = kotlinx.coroutines.CancellationException("c"))
        try {
            runBlocking { routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", p) }
            org.junit.Assert.fail("expected cancellation")
        } catch (e: kotlinx.coroutines.CancellationException) { /* expected */ }
    }

    @Test fun network_oddAnnouncement_neverReachesAHeader() = runBlocking {
        for (bad in listOf("abc\r\nX: y", "", "none", "NONE", id + "0")) {
            val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = bad))
            assertEquals(200, r.status)
            assertTrue("[$bad]", r.headers.isEmpty())
        }
    }

    @Test fun profile_carriesTheHeader_recordsNoReport() = runBlocking {
        val p = Fake(profile = MerchantProfileResult.Ok(sample), announce = id)
        val r = routeAgentRequest("GET", "/v1/merchant/profile", hdr(id), "", p)
        assertEquals(200, r.status)
        assertEquals(mapOf("x-terminal-pin" to id), r.headers)
        assertEquals(0, p.reportedCalls)
        assertNull(p.seenPinHeader)
    }

    @Test fun profile_noPin_noHeader_andBadToken_learnsNothing() = runBlocking {
        assertTrue(routeAgentRequest("GET", "/v1/merchant/profile", hdr(), "", Fake(profile = MerchantProfileResult.Ok(sample))).headers.isEmpty())
        val p = Fake(profile = MerchantProfileResult.BadToken, announce = id)
        val r = routeAgentRequest("GET", "/v1/merchant/profile", hdr(), "", p)
        assertEquals(401, r.status); assertTrue(r.headers.isEmpty()); assertEquals(0, p.announceCalls)
    }

    @Test fun profile_announceThrows_stillAnswers200() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/merchant/profile", hdr(), "", Fake(profile = MerchantProfileResult.Ok(sample), announceThrows = IllegalStateException("x")))
        assertEquals(200, r.status); assertTrue(r.headers.isEmpty())
    }

    @Test fun pin_withoutToken_401() = runBlocking {
        assertEquals(401, routeAgentRequest("GET", "/v1/terminal/pin", { null }, "", Fake(pin = TerminalPinResult.Ok(record))).status)
    }

    @Test fun pin_badToken_401_nothingServed() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/pin", hdr(), "", Fake(pin = TerminalPinResult.BadToken))
        assertEquals(401, r.status); assertNull(r.bytes)
    }

    @Test fun pin_none_404() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/pin", hdr(), "", Fake(pin = TerminalPinResult.None))
        assertEquals(404, r.status); assertNull(r.bytes)
    }

    @Test fun pin_ok_60ByteOctetStream() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/pin", hdr(), "", Fake(pin = TerminalPinResult.Ok(record)))
        assertEquals(200, r.status)
        assertEquals("application/octet-stream", r.contentType)
        assertEquals(60, r.bytes!!.size)
        assertTrue(r.bytes!!.contentEquals(record))
        assertEquals("", r.body)
    }

    @Test fun pin_post_notFound() = runBlocking {
        assertEquals(404, routeAgentRequest("POST", "/v1/terminal/pin", hdr(), "", Fake(pin = TerminalPinResult.Ok(record))).status)
    }

    @Test fun pinReply_unauthorised_isBadToken_readsNothing() {
        var reads = 0
        assertEquals(TerminalPinResult.BadToken, terminalPinReply(null, true) { reads++; record })
        assertEquals(0, reads)
    }

    @Test fun pinReply_boundAccountGone_isBadToken_readsNothing() {
        var reads = 0
        assertEquals(TerminalPinResult.BadToken, terminalPinReply("t1", false) { reads++; record })
        assertEquals(0, reads)
    }

    @Test fun pinReply_authorised_noRecord_isNone_andRecord_isOk() {
        assertEquals(TerminalPinResult.None, terminalPinReply("t1", true) { null })
        assertTrue((terminalPinReply("t1", true) { record } as TerminalPinResult.Ok).record.contentEquals(record))
    }

    @Test fun announceReply_unauthorised_isNull_recordsNothing_readsNothing() {
        var reports = 0; var reads = 0
        assertNull(terminalPinAnnounceReply(null, { reports++ }, { reads++; id }))
        assertEquals(0, reports); assertEquals(0, reads)
    }

    @Test fun announceReply_authorised_reportsUnderTheTokenAndAnnounces() {
        var seen: String? = null
        assertEquals(id, terminalPinAnnounceReply("t1", { seen = it }, { id }))
        assertEquals("t1", seen)
        assertNull(terminalPinAnnounceReply("t1", { }, { null }))
    }
}
