package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.model.NetworkType
import com.wyltek.wallet.core.native.Intent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLogoRoutesTest {
    private class Fake(
        val network: TerminalNetworkResult = TerminalNetworkResult.Ok(NetworkType.MAINNET),
        val announce: String? = "none",
        val logo: TerminalLogoResult = TerminalLogoResult.BadToken,
        val announceThrows: Throwable? = null,
    ) : AgentDispatchPort {
        var announceCalls = 0
        var seenLogoHeader: String? = "unset"
        override suspend fun dispatch(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = DispatchResult.Denied("n/a")
        override suspend fun pendingStatus(id: Long): IntentStatusResponse? = null
        override suspend fun accounts(): List<AccountInfo> = emptyList()
        override suspend fun submitRelayIntent(token: String, intent: Intent, sourceIp: String, nowUnix: Long) = "x"
        override suspend fun relayIntentStatus(intentId: String): IntentStatusResponse? = null
        override suspend fun proxyChainRead(token: String, method: String, rawBody: String) = ChainProxyResult.BadToken
        override suspend fun terminalNetwork(token: String, sourceIp: String, nowUnix: Long) = network
        override suspend fun terminalLogoAnnounce(token: String, terminalLogo: String?, nowUnix: Long): String? {
            announceCalls++; announceThrows?.let { throw it }; seenLogoHeader = terminalLogo; return announce
        }
        override suspend fun terminalLogo(token: String) = logo
    }

    private fun hdr(logo: String? = null): (String) -> String? = {
        when (it) { "x-device-token" -> "tok"; "x-terminal-logo" -> logo; else -> null }
    }

    private val id = "31db27e4366f8d40"
    private val blob = ByteArray(34_960) { (it % 251).toByte() }

    @Test fun network_carriesTheAnnouncementHeader_andTheBodyIsUnchanged() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = id))
        assertEquals(200, r.status)
        assertEquals("""{"network":"mainnet"}""", r.body)
        assertEquals(mapOf("x-terminal-logo" to id), r.headers)
    }

    @Test fun network_withNothingPublished_headerIsNone() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = "none"))
        assertEquals("none", r.headers["x-terminal-logo"])
    }

    @Test fun network_noAnnouncement_meansNoHeader() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = null))
        assertEquals(200, r.status)
        assertTrue(r.headers.isEmpty())
    }

    @Test fun network_badToken_is401_noHeader_andNoAnnounce() = runBlocking {
        val p = Fake(network = TerminalNetworkResult.BadToken, announce = id)
        val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", p)
        assertEquals(401, r.status)
        assertTrue(r.headers.isEmpty())
        assertEquals(0, p.announceCalls)
    }

    @Test fun requestHeader_isPassedToThePort() = runBlocking {
        val p = Fake()
        routeAgentRequest("GET", "/v1/terminal/network", hdr(id), "", p)
        assertEquals(id, p.seenLogoHeader)
        routeAgentRequest("GET", "/v1/terminal/network", hdr("none"), "", p)
        assertEquals("none", p.seenLogoHeader)
    }

    @Test fun requestHeader_absent_isNull() = runBlocking {
        val p = Fake()
        routeAgentRequest("GET", "/v1/terminal/network", hdr(null), "", p)
        assertNull(p.seenLogoHeader)
    }

    @Test fun requestHeader_300Characters_isNull() = runBlocking {
        val p = Fake()
        routeAgentRequest("GET", "/v1/terminal/network", hdr("a".repeat(300)), "", p)
        assertNull(p.seenLogoHeader)
    }

    @Test fun requestHeaderFilter_acceptsOnlySixteenLowerHexOrNone() {
        assertEquals(id, terminalLogoHeaderOrNull(id))
        assertEquals("none", terminalLogoHeaderOrNull("none"))
        for (bad in listOf(null, "", "NONE", id.uppercase(), id + "0", id.dropLast(1), "g".repeat(16), " $id", "$id\n", "None"))
            assertNull("[$bad]", terminalLogoHeaderOrNull(bad))
    }

    @Test fun logo_withoutToken_is401() = runBlocking {
        assertEquals(401, routeAgentRequest("GET", "/v1/terminal/logo", { null }, "", Fake(logo = TerminalLogoResult.Ok(blob))).status)
    }

    @Test fun logo_badToken_is401() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/logo", hdr(), "", Fake(logo = TerminalLogoResult.BadToken))
        assertEquals(401, r.status); assertNull(r.bytes)
    }

    @Test fun logo_nothingPublished_is404() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/logo", hdr(), "", Fake(logo = TerminalLogoResult.None))
        assertEquals(404, r.status); assertNull(r.bytes)
    }

    @Test fun logo_published_isBinary200() = runBlocking {
        val r = routeAgentRequest("GET", "/v1/terminal/logo", hdr(), "", Fake(logo = TerminalLogoResult.Ok(blob)))
        assertEquals(200, r.status)
        assertEquals("application/octet-stream", r.contentType)
        assertTrue(r.bytes!!.contentEquals(blob))
        assertEquals("", r.body)
    }

    @Test fun logo_post_isNotFound() = runBlocking {
        val r = routeAgentRequest("POST", "/v1/terminal/logo", hdr(), "", Fake(logo = TerminalLogoResult.Ok(blob)))
        assertEquals(404, r.status); assertNull(r.bytes)
    }

    @Test fun network_announceThrows_stillAnswers200WithTheExactBodyAndNoHeader() = runBlocking {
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
        for (bad in listOf("abc\r\nX: y", "", "NONE", id + "0")) {
            val r = routeAgentRequest("GET", "/v1/terminal/network", hdr(), "", Fake(announce = bad))
            assertEquals(200, r.status)
            assertTrue("[$bad]", r.headers.isEmpty())
        }
    }

    @Test fun logoReply_unauthorised_isBadToken_whateverTheStoreHolds() {
        assertEquals(TerminalLogoResult.BadToken, terminalLogoReply(null, true) { blob })
    }

    @Test fun logoReply_authorisedButBoundAccountGone_isBadToken_andReadsNoBlob() {
        var reads = 0
        assertEquals(TerminalLogoResult.BadToken, terminalLogoReply("t1", false) { reads++; blob })
        assertEquals(0, reads)
    }

    @Test fun logoReply_authorised_noBlob_isNone_andBlob_isOk() {
        assertEquals(TerminalLogoResult.None, terminalLogoReply("t1", true) { null })
        assertTrue((terminalLogoReply("t1", true) { blob } as TerminalLogoResult.Ok).blob.contentEquals(blob))
    }

    @Test fun announceReply_unauthorised_isNull_recordsNothing() {
        var reports = 0
        assertNull(terminalLogoAnnounceReply(null, { reports++ }, { id }))
        assertEquals(0, reports)
    }

    @Test fun announceReply_authorised_recordsUnderTheTokenAndAnnounces() {
        var seen: String? = null
        assertEquals(id, terminalLogoAnnounceReply("t1", { seen = it }, { id }))
        assertEquals("t1", seen)
    }
}
