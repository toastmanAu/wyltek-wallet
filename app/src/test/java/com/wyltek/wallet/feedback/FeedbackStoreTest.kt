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

class FeedbackStoreTest {
    private val blobs = MapBlobs()
    private val store = FeedbackStore(blobs)
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsq")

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
        val d = FeedbackDraft(JsonObject(mapOf("role" to JsonPrimitive("Owner"))), "sub-1")
        store.saveDraft(d)
        assertEquals(d, store.draft())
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
}
