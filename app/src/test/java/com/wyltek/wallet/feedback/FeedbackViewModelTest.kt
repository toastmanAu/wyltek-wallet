package com.wyltek.wallet.feedback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

private class VmBlobs : KeyValueBlobs {
    val map: MutableMap<String, String> = mutableMapOf()
    override fun load(key: String): String? = map[key]
    override fun store(key: String, value: String) { map[key] = value }
    override fun delete(key: String) { map.remove(key) }
}

private data class Call(val method: String, val body: String)

private class VmTransport : FeedbackTransport {
    val calls: MutableList<Call> = mutableListOf()
    var feedbackReply: () -> HttpReply = { HttpReply(200, """{"terminal":"t_9","stored":true}""") }
    var profileReply: () -> HttpReply = { HttpReply(200, """{"terminal":"t_9"}""") }
    var gate: CompletableDeferred<Unit>? = null
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String): HttpReply {
        calls.add(Call(method, body))
        if (method == "POST") gate?.await()
        return if (method == "POST") feedbackReply() else profileReply()
    }
    val posts get() = calls.filter { it.method == "POST" }
    val puts get() = calls.filter { it.method == "PUT" }
    fun postField(i: Int, f: String): String = Json.parseToJsonElement(posts[i].body).jsonObject[f]!!.jsonPrimitive.content
}

@OptIn(ExperimentalCoroutinesApi::class)
class FeedbackViewModelTest {
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4")
    private val blobs = VmBlobs()
    private val store = FeedbackStore(blobs)
    private val transport = VmTransport()
    private var clock = 1_790_000_000L
    private var ids = 0

    private fun sha(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun TestScope.vm(scope: CoroutineScope = TestScope(StandardTestDispatcher(testScheduler))): FeedbackViewModel =
        FeedbackViewModel(store, FeedbackClient(transport), "1.0", now = { clock }, newId = { "id-${++ids}" }, scope = scope)

    private fun ready() {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("Counter", "tok", "1.0"))
    }

    private fun answer(v: FeedbackViewModel, role: String = "Owner") = v.edit { it.withText("role", role) }

    @Test fun block_no_profile() = runTest {
        assertEquals(SubmitBlock.NO_PROFILE, vm().state.value.block)
    }

    @Test fun block_invalid_profile() = runTest {
        store.saveProfile(profile.copy(ckb_address = "ckt1"))
        assertEquals(SubmitBlock.NO_PROFILE, vm().state.value.block)
    }

    @Test fun block_no_terminal() = runTest {
        store.saveProfile(profile)
        assertEquals(SubmitBlock.NO_TERMINAL, vm().state.value.block)
    }

    @Test fun block_terminal_not_enrolled() = runTest {
        store.saveProfile(profile)
        store.saveLink(TerminalLink("Counter", "", "1.0"))
        assertEquals(SubmitBlock.TERMINAL_NOT_ENROLLED, vm().state.value.block)
    }

    @Test fun block_nothing_answered_then_none() = runTest {
        ready()
        val v = vm()
        assertEquals(SubmitBlock.NOTHING_ANSWERED, v.state.value.block)
        answer(v)
        assertEquals(SubmitBlock.NONE, v.state.value.block)
    }

    @Test fun refresh_picks_up_new_profile_and_link() = runTest {
        val v = vm()
        answer(v)
        assertEquals(SubmitBlock.NO_PROFILE, v.state.value.block)
        ready()
        v.refresh()
        assertEquals(SubmitBlock.NONE, v.state.value.block)
    }

    @Test fun edit_is_in_draft_immediately() = runTest {
        ready()
        val v = vm()
        answer(v)
        assertEquals("Owner", store.draft().answers["role"]!!.jsonPrimitive.content)
    }

    @Test fun new_view_model_shows_saved_answers() = runTest {
        ready()
        answer(vm())
        assertEquals(Answer.Text("Owner"), vm().state.value.answers.values["role"])
    }

    @Test fun failed_submit_then_retry_sends_same_id() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        assertTrue(v.state.value.message!!.startsWith("Could not reach the server"))
        assertEquals("Owner", store.draft().answers["role"]!!.jsonPrimitive.content)
        transport.feedbackReply = { HttpReply(200, """{"terminal":"t_9"}""") }
        clock += 3 * 86_400
        v.submit(); advanceUntilIdle()
        assertEquals(2, transport.posts.size)
        assertEquals(transport.postField(0, "submission_id"), transport.postField(1, "submission_id"))
        assertNotEquals(transport.postField(0, "submitted_at"), transport.postField(1, "submitted_at"))
    }

    @Test fun pending_id_is_saved_before_request_is_sent() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); advanceUntilIdle()
        assertEquals("id-1", store.draft().pendingSubmissionId)
        transport.gate!!.complete(Unit); advanceUntilIdle()
    }

    @Test fun success_then_edit_and_submit_sends_new_id() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        assertNull(store.draft().pendingSubmissionId)
        assertEquals("Owner", store.draft().answers["role"]!!.jsonPrimitive.content)
        answer(v, "Manager")
        v.submit(); advanceUntilIdle()
        assertNotEquals(transport.postField(0, "submission_id"), transport.postField(1, "submission_id"))
    }

    @Test fun stored_writes_terminal_id_to_link_and_record() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        assertEquals("t_9", store.link()!!.terminalId)
        assertEquals(SubmissionRecord("id-1", clock, "t_9", sha(Json.parseToJsonElement("{\"role\":\"Owner\"}").toString())), store.lastSubmission())
        assertEquals("t_9", v.state.value.terminalId)
        assertEquals(clock, v.state.value.lastSubmittedAt)
        assertEquals(false, v.state.value.submitting)
    }

    @Test fun stored_leaves_link_alone_when_terminal_was_repaired() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); advanceUntilIdle()
        val other = TerminalLink("Counter 2", "other-tok", "1.0")
        store.saveLink(other)
        transport.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(other, store.link())
        assertEquals(SubmissionRecord("id-1", clock, "t_9", sha(Json.parseToJsonElement("{\"role\":\"Owner\"}").toString())), store.lastSubmission())
    }

    @Test fun rejected_bad_key_sets_badkey_and_keeps_draft() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(400, """{"error":"invalid","detail":"bad:role"}""") }
        v.submit(); advanceUntilIdle()
        val label = FeedbackSchemas.kenyaPilotV1().question("role")!!.label
        assertEquals("role", v.state.value.badKey)
        assertEquals("One answer was not accepted: $label", v.state.value.message)
        assertEquals("Owner", store.draft().answers["role"]!!.jsonPrimitive.content)
        assertEquals("id-1", store.draft().pendingSubmissionId)
    }

    @Test fun comment_key_resolves_to_question() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(400, """{"error":"invalid","detail":"bad:setup_ease_comment"}""") }
        v.submit(); advanceUntilIdle()
        assertEquals("setup_ease", v.state.value.badKey)
        assertTrue(v.state.value.message!!.contains(FeedbackSchemas.kenyaPilotV1().question("setup_ease")!!.label))
    }

    @Test fun other_rejection_message() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(400, """{"error":"invalid","detail":"schema"}""") }
        v.submit(); advanceUntilIdle()
        assertNull(v.state.value.badKey)
        assertTrue(v.state.value.message!!.startsWith("The form could not be accepted ("))
    }

    @Test fun unauthorized_message() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(401, "") }
        v.submit(); advanceUntilIdle()
        assertEquals("This terminal is no longer registered for the pilot. Contact the Blackbox team.", v.state.value.message)
    }

    @Test fun locally_invalid_answer_sends_nothing() = runTest {
        ready()
        val v = vm()
        v.edit { it.withText("role", "x".repeat(2001)) }
        v.submit(); advanceUntilIdle()
        assertTrue(transport.calls.isEmpty())
        assertEquals("role", v.state.value.badKey)
        assertTrue(v.state.value.message!!.startsWith("One answer was not accepted"))
    }

    @Test fun second_submit_in_flight_sends_one_request() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); v.submit(); advanceUntilIdle()
        assertTrue(v.state.value.submitting)
        v.submit(); advanceUntilIdle()
        transport.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals(1, transport.posts.size)
    }

    @Test fun edit_during_submit_survives_the_result() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); advanceUntilIdle()
        answer(v, "Manager")
        transport.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals("Manager", store.draft().answers["role"]!!.jsonPrimitive.content)
        assertEquals(Answer.Text("Manager"), v.state.value.answers.values["role"])
    }

    @Test fun profile_put_once_when_unchanged() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        answer(v, "Manager")
        v.submit(); advanceUntilIdle()
        assertEquals(1, transport.puts.size)
        assertEquals(sha("tok" + "\u0000" + """{"name":"Njeri","business_name":"Mama Njeri's Shop","location":"Nairobi","ckb_address":"ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"}"""), store.profileSyncedHash())
    }

    @Test fun failed_profile_put_does_not_block_and_is_retried() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.profileReply = { HttpReply(401, "") }
        v.submit(); advanceUntilIdle()
        assertEquals(1, transport.posts.size)
        assertNull(store.profileSyncedHash())
        answer(v, "Manager")
        v.submit(); advanceUntilIdle()
        assertEquals(2, transport.puts.size)
    }

    @Test fun rejected_bad_body_shows_the_actionable_message() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(400, """{"error":"bad_body"}""") }
        v.submit(); advanceUntilIdle()
        assertEquals(
            "The form could not be accepted. Check the business details in terminal setup and this phone's date and time, then try again.",
            v.state.value.message
        )
    }

    @Test fun other_rejected_details_keep_their_message() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(400, """{"error":"weird"}""") }
        v.submit(); advanceUntilIdle()
        assertTrue(v.state.value.message!!.startsWith("The form could not be accepted ("))
    }

    @Test fun edit_save_failure_keeps_edit_and_sets_message() = runTest {
        val failing = object : KeyValueBlobs {
            val inner = VmBlobs()
            var failWrites = false
            override fun load(key: String): String? = inner.load(key)
            override fun store(key: String, value: String) { if (failWrites) throw RuntimeException("disk full") else inner.store(key, value) }
            override fun delete(key: String) = inner.delete(key)
        }
        val st = FeedbackStore(failing)
        st.saveProfile(profile)
        st.saveLink(TerminalLink("Counter", "tok", "1.0"))
        val v = FeedbackViewModel(st, FeedbackClient(transport), "1.0", now = { clock }, newId = { "id-${++ids}" },
            scope = TestScope(StandardTestDispatcher(testScheduler)))
        failing.failWrites = true
        answer(v)
        assertEquals(Answer.Text("Owner"), v.state.value.answers.values["role"])
        assertEquals("Could not save your answers on this phone. They will be lost if the app closes.", v.state.value.message)
        assertEquals(SubmitBlock.NONE, v.state.value.block)
    }

    @Test fun no_changes_block_after_success_then_lifted_by_edit() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        assertEquals(SubmitBlock.NO_CHANGES, v.state.value.block)
        assertEquals(false, v.state.value.changesNotSent)
        v.submit(); advanceUntilIdle()
        assertEquals(1, transport.posts.size)
        answer(v, "Manager")
        assertEquals(SubmitBlock.NONE, v.state.value.block)
        assertEquals(true, v.state.value.changesNotSent)
        answer(v, "Owner")
        assertEquals(SubmitBlock.NO_CHANGES, v.state.value.block)
    }

    @Test fun no_changes_block_survives_a_restart() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        assertEquals(SubmitBlock.NO_CHANGES, vm().state.value.block)
    }

    @Test fun record_without_hash_never_blocks_and_shows_no_changes_flag() = runTest {
        ready()
        store.saveLastSubmission(SubmissionRecord("old", clock, "t_9"))
        store.saveDraft(FeedbackDraft(kotlinx.serialization.json.buildJsonObject { put("role", kotlinx.serialization.json.JsonPrimitive("Owner")) }))
        val v = vm()
        assertEquals(SubmitBlock.NONE, v.state.value.block)
        assertEquals(false, v.state.value.changesNotSent)
    }

    @Test fun message_shown_clears_message() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        v.messageShown()
        assertNull(v.state.value.message)
    }

    // A
    @Test fun profile_put_again_when_terminal_token_changes() = runTest {
        ready()
        val v = vm()
        answer(v)
        v.submit(); advanceUntilIdle()
        store.saveLink(TerminalLink("Counter", "tok-2", "1.0"))
        v.refresh()
        answer(v, "Manager")
        v.submit(); advanceUntilIdle()
        assertEquals(2, transport.puts.size)
    }

    // B
    @Test fun repaired_link_keeps_state_terminal_of_the_stored_link() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); advanceUntilIdle()
        store.saveLink(TerminalLink("Counter 2", "other-tok", "1.0", "t_other"))
        transport.gate!!.complete(Unit); advanceUntilIdle()
        assertEquals("t_other", v.state.value.terminalId)
        assertEquals("t_other", store.link()!!.terminalId)
    }

    // C
    @Test fun retry_after_an_edit_sends_a_new_id() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        answer(v, "Manager")
        v.submit(); advanceUntilIdle()
        assertNotEquals(transport.postField(0, "submission_id"), transport.postField(1, "submission_id"))
    }

    @Test fun retry_without_edit_sends_same_id() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        v.submit(); advanceUntilIdle()
        assertEquals(transport.postField(0, "submission_id"), transport.postField(1, "submission_id"))
    }

    @Test fun draft_from_old_code_without_hash_gets_a_new_id() = runTest {
        ready()
        store.saveDraft(FeedbackDraft(kotlinx.serialization.json.buildJsonObject {
            put("role", kotlinx.serialization.json.JsonPrimitive("Owner"))
        }, "old-id", null))
        val v = vm()
        v.submit(); advanceUntilIdle()
        assertNotEquals("old-id", transport.postField(0, "submission_id"))
    }

    // D1
    @Test fun new_view_model_reuses_stored_pending_id_when_unchanged() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        val v2 = vm()
        v2.submit(); advanceUntilIdle()
        assertEquals(2, transport.posts.size)
        assertEquals(transport.postField(0, "submission_id"), transport.postField(1, "submission_id"))
    }

    // D2
    @Test fun edit_keeps_pending_id_and_hash_in_the_draft() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { HttpReply(503, "") }
        v.submit(); advanceUntilIdle()
        val before = store.draft()
        answer(v, "Manager")
        val after = store.draft()
        assertEquals("id-1", after.pendingSubmissionId)
        assertEquals(before.pendingAnswersHash, after.pendingAnswersHash)
        assertTrue(after.pendingAnswersHash != null)
    }

    // D3
    @Test fun submitting_resets_after_a_non_io_exception() = runTest {
        ready()
        val v = vm()
        answer(v)
        transport.feedbackReply = { throw IllegalStateException("boom") }
        v.submit(); advanceUntilIdle()
        assertEquals(false, v.state.value.submitting)
        assertTrue(v.state.value.message != null)
    }

    @Test fun submitting_resets_when_scope_is_cancelled_mid_request() = runTest {
        ready()
        val s = TestScope(StandardTestDispatcher(testScheduler))
        val v = vm(s)
        answer(v)
        transport.gate = CompletableDeferred()
        v.submit(); advanceUntilIdle()
        assertTrue(v.state.value.submitting)
        s.cancel(); advanceUntilIdle()
        assertEquals(false, v.state.value.submitting)
    }

    // D4
    @Test fun oversized_answers_show_too_large_and_send_no_submission() = runTest {
        ready()
        val v = vm()
        val schema = FeedbackSchemas.kenyaPilotV1()
        val big = "\u00e9".repeat(2000)
        v.edit { start ->
            schema.questions.fold(start) { acc, q ->
                var a = acc
                if (q.type == QType.TEXT) a = a.withText(q.id, big)
                if (q.comment) a = a.withText(q.id + "_comment", big)
                a
            }
        }
        assertEquals(null, validateAnswers(schema, v.state.value.answers))
        v.submit(); advanceUntilIdle()
        assertEquals("Your answers are too long to send. Shorten the longest ones.", v.state.value.message)
        assertTrue(transport.posts.isEmpty())
        assertEquals(false, v.state.value.submitting)
    }
}
