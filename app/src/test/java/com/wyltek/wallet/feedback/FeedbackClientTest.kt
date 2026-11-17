package com.wyltek.wallet.feedback

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

private data class Recorded(val method: String, val url: String, val headers: Map<String, String>, val body: String)

private class FakeTransport(private val reply: () -> HttpReply) : FeedbackTransport {
    val calls: MutableList<Recorded> = mutableListOf()
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String): HttpReply {
        calls.add(Recorded(method, url, headers, body))
        return reply()
    }
}

class FeedbackClientTest {
    private val token = "tok-secret-123"
    private val id = "0b9f3c1e-6c5a-4d6e-8a57-1d2f3a4b5c6d"
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4")
    private val answers: JsonObject = buildJsonObject { put("role", "owner") }

    private fun client(t: FakeTransport) = FeedbackClient(t)
    private suspend fun submit(c: FeedbackClient, a: JsonObject = answers) = c.submit(token, id, 1_790_000_000L, profile, "1.2.3", a)
    private fun reply(status: Int, body: String) = FakeTransport { HttpReply(status, body) }

    @Test fun submit_sends_expected_request() = runTest {
        val t = reply(200, """{"terminal":"t_1","submission_id":"$id","stored":true}""")
        submit(client(t))
        val c = t.calls.single()
        assertEquals("POST", c.method)
        assertEquals("https://report.blackboxdata.xyz/v1/feedback", c.url)
        assertEquals(token, c.headers["x-feedback-token"])
        assertEquals("application/json", c.headers["content-type"])
        val expected = Json.parseToJsonElement(
            """{"schema":"kenya-pilot-v1","submission_id":"$id","submitted_at":1790000000,
            "profile":{"name":"Njeri","business_name":"Mama Njeri's Shop","location":"Nairobi","ckb_address":"ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"},
            "app_version":"1.2.3","answers":{"role":"owner"}}"""
        )
        assertEquals(expected, Json.parseToJsonElement(c.body))
    }

    @Test fun ok_reply_is_stored() = runTest {
        assertEquals(SubmitResult.Stored("t_1"), submit(client(reply(200, """{"terminal":"t_1","submission_id":"x","stored":true}"""))))
    }

    @Test fun bad_answers_uses_detail() = runTest {
        assertEquals(SubmitResult.Rejected("bad:role"), submit(client(reply(400, """{"error":"bad_answers","detail":"bad:role"}"""))))
    }

    @Test fun bad_body_uses_error() = runTest {
        assertEquals(SubmitResult.Rejected("bad_body"), submit(client(reply(400, """{"error":"bad_body"}"""))))
    }

    @Test fun empty_detail_falls_back_to_error() = runTest {
        assertEquals(SubmitResult.Rejected("bad_answers"), submit(client(reply(400, """{"error":"bad_answers","detail":""}"""))))
    }

    @Test fun unparseable_400_is_bad_request() = runTest {
        assertEquals(SubmitResult.Rejected("bad_request"), submit(client(reply(400, "<html>"))))
    }

    @Test fun status_401_is_unauthorized() = runTest {
        assertEquals(SubmitResult.Unauthorized, submit(client(reply(401, """{"error":"unauthorized"}"""))))
    }

    @Test fun status_413_is_too_large_for_submit_and_profile() = runTest {
        val t = reply(413, "")
        assertEquals(SubmitResult.TooLarge, submit(client(t)))
        assertEquals(SubmitResult.TooLarge, client(t).putProfile(token, profile))
    }

    @Test fun status_500_is_unavailable_without_body() = runTest {
        val r = submit(client(reply(500, "SECRET-BODY")))
        assertEquals(SubmitResult.Unavailable("HTTP 500"), r)
    }

    @Test fun other_statuses_are_unavailable() = runTest {
        for (s in listOf(403, 404, 409, 429, 503)) {
            assertEquals(SubmitResult.Unavailable("HTTP $s"), submit(client(reply(s, "{}"))))
        }
    }

    @Test fun io_exception_is_unavailable() = runTest {
        val r = submit(client(FakeTransport { throw IOException("boom") }))
        assertEquals(SubmitResult.Unavailable("IOException"), r)
    }

    @Test fun io_exception_message_never_leaks_token() = runTest {
        val r = submit(client(FakeTransport { throw IOException("leak $token") }))
        assertTrue(r is SubmitResult.Unavailable)
        assertFalse((r as SubmitResult.Unavailable).reason.contains(token))
    }

    @Test fun non_json_200_is_unavailable() = runTest {
        assertTrue(submit(client(reply(200, "not json"))) is SubmitResult.Unavailable)
    }

    @Test fun ok_without_terminal_is_unavailable() = runTest {
        assertTrue(submit(client(reply(200, """{"stored":true}"""))) is SubmitResult.Unavailable)
        assertTrue(submit(client(reply(200, """{"terminal":5}"""))) is SubmitResult.Unavailable)
    }

    @Test fun oversize_body_is_too_large_without_transport_call() = runTest {
        val t = reply(200, "{}")
        val big = buildJsonObject { put("note", "x".repeat(64_001)) }
        assertEquals(SubmitResult.TooLarge, submit(client(t), big))
        assertEquals(0, t.calls.size)
    }

    @Test fun size_limit_counts_utf8_bytes_not_chars() = runTest {
        val t = reply(200, "{}")
        // 25,000 three-byte chars = 75,000 bytes but only 25,000 chars.
        val big = buildJsonObject { put("note", "€".repeat(25_000)) }
        assertEquals(SubmitResult.TooLarge, submit(client(t), big))
        assertEquals(0, t.calls.size)
    }

    @Test fun put_profile_uses_put_and_maps_terminal() = runTest {
        val t = reply(200, """{"terminal":"t_1"}""")
        val r = client(t).putProfile(token, profile)
        assertEquals(SubmitResult.Stored("t_1"), r)
        val c = t.calls.single()
        assertEquals("PUT", c.method)
        assertEquals("https://report.blackboxdata.xyz/v1/profile", c.url)
        assertEquals(token, c.headers["x-feedback-token"])
        assertEquals(
            Json.parseToJsonElement("""{"name":"Njeri","business_name":"Mama Njeri's Shop","location":"Nairobi","ckb_address":"ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"}"""),
            Json.parseToJsonElement(c.body)
        )
    }

    @Test fun put_profile_401_is_unauthorized() = runTest {
        assertEquals(SubmitResult.Unauthorized, client(reply(401, "{}")).putProfile(token, profile))
    }
}
