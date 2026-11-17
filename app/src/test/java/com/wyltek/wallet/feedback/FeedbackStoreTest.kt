package com.wyltek.wallet.feedback

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MapBlobs : KeyValueBlobs {
    val map: MutableMap<String, String> = mutableMapOf()
    override fun load(key: String): String? = map[key]
    override fun store(key: String, value: String) { map[key] = value }
    override fun delete(key: String) { map.remove(key) }
}

private class ThrowingBlobs : KeyValueBlobs {
    override fun load(key: String): String? = throw RuntimeException("keystore failure")
    override fun store(key: String, value: String) = Unit
    override fun delete(key: String) = Unit
}

class FeedbackStoreTest {
    private val blobs = MapBlobs()
    private val store = FeedbackStore(blobs)
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4")

    @Test fun profile_round_trips() {
        assertNull(store.profile())
        store.saveProfile(profile)
        assertEquals(profile, store.profile())
    }

    @Test fun link_round_trips() {
        val l = TerminalLink("Counter 1", "tok-secret", "1.0.0", "t_abc")
        assertNull(store.link())
        store.saveLink(l)
        assertEquals(l, store.link())
    }

    @Test fun draft_round_trips() {
        val d = FeedbackDraft(JsonObject(mapOf("role" to JsonPrimitive("Owner"))), "sub-1", "abc123")
        store.saveDraft(d)
        assertEquals(d, store.draft())
    }

    @Test fun draft_from_before_the_hash_field_still_loads() {
        blobs.map["feedback.draft"] = """{"answers":{"role":"Owner"},"pendingSubmissionId":"sub-1"}"""
        assertEquals(FeedbackDraft(JsonObject(mapOf("role" to JsonPrimitive("Owner"))), "sub-1", null), store.draft())
    }

    @Test fun absent_draft_is_empty() {
        assertEquals(FeedbackDraft(), store.draft())
    }

    @Test fun last_submission_round_trips() {
        val r = SubmissionRecord("sub-1", 1_700_000_000L, "t_abc")
        assertNull(store.lastSubmission())
        store.saveLastSubmission(r)
        assertEquals(r, store.lastSubmission())
    }

    @Test fun pairing_token_id_round_trips_and_never_throws() {
        assertNull(store.pairingTokenId())
        store.savePairingTokenId("tid_1")
        assertEquals("tid_1", store.pairingTokenId())
        assertEquals("tid_1", blobs.map["feedback.pairing_token_id"])
        assertNull(FeedbackStore(ThrowingBlobs()).pairingTokenId())
    }

    @Test fun profile_synced_hash_round_trips() {
        assertNull(store.profileSyncedHash())
        store.saveProfileSyncedHash("abc123")
        assertEquals("abc123", store.profileSyncedHash())
    }

    @Test fun corrupt_profile_reads_as_absent() {
        blobs.map["feedback.profile"] = "not json{"
        assertNull(store.profile())
    }

    @Test fun corrupt_link_reads_as_absent() {
        blobs.map["feedback.link"] = "not json{"
        assertNull(store.link())
    }

    @Test fun corrupt_draft_reads_as_empty_draft() {
        blobs.map["feedback.draft"] = "not json{"
        assertEquals(FeedbackDraft(), store.draft())
    }

    @Test fun unparseable_draft_is_copied_once_to_the_unreadable_key() {
        blobs.map["feedback.draft"] = "not json{"
        assertEquals(FeedbackDraft(), store.draft())
        assertEquals("not json{", blobs.map["feedback.draft.unreadable"])
        blobs.map["feedback.draft"] = "[also bad"
        store.draft()
        assertEquals("[also bad", blobs.map["feedback.draft.unreadable"])
    }

    @Test fun absent_or_good_draft_makes_no_unreadable_copy() {
        store.draft()
        store.saveDraft(FeedbackDraft(JsonObject(mapOf("role" to JsonPrimitive("Owner")))))
        store.draft()
        assertFalse(blobs.map.containsKey("feedback.draft.unreadable"))
    }

    @Test fun failing_blob_source_copies_nothing_and_returns_empty_draft() {
        val writes = mutableListOf<String>()
        val failing = object : KeyValueBlobs {
            override fun load(key: String): String? = throw RuntimeException("keystore failure")
            override fun store(key: String, value: String) { writes.add(key) }
            override fun delete(key: String) = Unit
        }
        assertEquals(FeedbackDraft(), FeedbackStore(failing).draft())
        assertTrue(writes.isEmpty())
    }

    @Test fun record_without_hash_loads_with_null_hash() {
        blobs.map["feedback.last"] = """{"submissionId":"s","submittedAt":1,"terminalId":"t"}"""
        assertNull(store.lastSubmission()?.answersHash)
        store.saveLastSubmission(SubmissionRecord("s", 1, "t", "h"))
        assertEquals("h", store.lastSubmission()?.answersHash)
    }

    @Test fun corrupt_last_submission_reads_as_absent() {
        blobs.map["feedback.last"] = "not json{"
        assertNull(store.lastSubmission())
    }

    @Test fun wrong_shape_json_reads_as_absent() {
        blobs.map["feedback.profile"] = "[1,2,3]"
        blobs.map["feedback.link"] = "\"text\""
        blobs.map["feedback.last"] = "42"
        blobs.map["feedback.draft"] = "[]"
        assertNull(store.profile())
        assertNull(store.link())
        assertNull(store.lastSubmission())
        assertEquals(FeedbackDraft(), store.draft())
    }

    @Test fun json_missing_a_required_field_reads_as_absent() {
        blobs.map["feedback.profile"] = """{"name":"a","business_name":"b","location":"c"}"""
        blobs.map["feedback.link"] = """{"label":"x","fw":"1"}"""
        blobs.map["feedback.last"] = """{"submissionId":"s","submittedAt":1}"""
        assertNull(store.profile())
        assertNull(store.link())
        assertNull(store.lastSubmission())
    }

    @Test fun profile_uses_the_exact_wire_field_names() {
        store.saveProfile(profile)
        val raw = blobs.map.getValue("feedback.profile")
        for (k in listOf("\"name\"", "\"business_name\"", "\"location\"", "\"ckb_address\"")) assertTrue(raw, raw.contains(k))
    }

    @Test fun save_link_with_a_new_token_stores_the_terminal_id_as_given() {
        store.saveLink(TerminalLink("Counter", "old-token", "1.0.0", "t_old"))
        store.saveLink(TerminalLink("Counter", "new-token", "1.0.0", null))
        assertEquals(TerminalLink("Counter", "new-token", "1.0.0", null), store.link())
        assertNull(store.link()?.terminalId)
    }

    @Test fun terminal_link_to_string_redacts_the_token() {
        val s = TerminalLink("Counter", "super-secret-token", "1.0.0", "t_abc").toString()
        assertFalse(s, s.contains("super-secret-token"))
        assertTrue(s, s.contains("Counter"))
    }

    @Test fun profile_valid_accepts_an_apostrophe_name() {
        assertTrue(profileValid(profile.copy(business_name = "Mama Njeri's Shop")))
    }

    @Test fun profile_valid_rejects_an_empty_field() {
        assertFalse(profileValid(profile.copy(name = "")))
        assertFalse(profileValid(profile.copy(business_name = "   ")))
        assertFalse(profileValid(profile.copy(location = "")))
    }

    @Test fun profile_valid_rejects_a_65_char_name_and_accepts_64() {
        assertFalse(profileValid(profile.copy(name = "a".repeat(65))))
        assertTrue(profileValid(profile.copy(name = "a".repeat(64))))
    }

    @Test fun profile_valid_rejects_non_ascii() {
        assertFalse(profileValid(profile.copy(name = "Café")))
    }

    @Test fun profile_valid_rejects_a_double_quote() {
        assertFalse(profileValid(profile.copy(name = "a\"b")))
    }

    @Test fun profile_valid_rejects_a_backslash() {
        assertFalse(profileValid(profile.copy(name = "a\\b")))
    }

    @Test fun profile_valid_rejects_a_control_character() {
        assertFalse(profileValid(profile.copy(location = "a\u0007b")))
        assertFalse(profileValid(profile.copy(location = "a\nb")))
    }

    @Test fun profile_valid_rejects_a_testnet_address() {
        assertFalse(profileValid(profile.copy(ckb_address = "ckt1qzda0cr08m85")))
        assertFalse(profileValid(profile.copy(ckb_address = "")))
    }

    @Test fun profile_valid_trims_before_checking() {
        assertTrue(profileValid(profile.copy(name = "  " + "a".repeat(64) + "  ")))
    }

    @Test fun profile_blob_with_an_unknown_key_still_reads() {
        blobs.map["feedback.profile"] =
            """{"name":"Njeri","business_name":"Shop","location":"Nairobi","ckb_address":"ckb1abc","future_field":"x"}"""
        assertEquals(MerchantProfile("Njeri", "Shop", "Nairobi", "ckb1abc"), store.profile())
    }

    @Test fun link_blob_with_an_unknown_key_still_reads() {
        blobs.map["feedback.link"] = """{"label":"C","feedbackToken":"t","fw":"1","terminalId":"t_1","future_field":7}"""
        assertEquals(TerminalLink("C", "t", "1", "t_1"), store.link())
    }

    @Test fun profile_text_charset_boundaries() {
        val accepted = mapOf("U+0020 inside" to "a b", "U+0021" to "!", "U+0023" to "#", "U+005B" to "[", "U+005D" to "]", "U+007E" to "~")
        for ((label, v) in accepted) assertTrue("$label should be accepted", profileValid(profile.copy(name = v)))
        val rejected = mapOf("U+001F" to "a\u001fb", "U+0022" to "a\"b", "U+005C" to "a\\b", "U+007F" to "a\u007fb", "U+0080" to "a\u0080b")
        for ((label, v) in rejected) assertFalse("$label should be rejected", profileValid(profile.copy(name = v)))
        assertTrue(profileValid(profile.copy(name = "!#[]~")))
        assertFalse(profileValid(profile.copy(name = "\u007f")))
    }

    @Test fun reads_never_throw_when_the_blob_source_throws() {
        val s = FeedbackStore(ThrowingBlobs())
        assertNull(s.profile())
        assertNull(s.link())
        assertEquals(FeedbackDraft(), s.draft())
        assertNull(s.lastSubmission())
        assertNull(s.profileSyncedHash())
    }
}
