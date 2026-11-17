package com.wyltek.wallet.feedback

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackAnswersTest {
    private val s = FeedbackSchemas.kenyaPilotV1()

    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw).jsonObject

    @Test fun json_matches_the_wire_shape_the_worker_validates() {
        val a = FeedbackAnswers().withText("role", " Owner ").withRating("setup_ease", 4).withText("setup_ease_comment", "fine")
            .withRating("hw_fit", null).withChoice("duration", "4–7 days")
            .toggleMulti(s, "help_needed", "Yes, during use").toggleMulti(s, "help_needed", "Yes, during setup").withCount("n_attempted", "0")
        assertEquals(
            """{"role":"Owner","setup_ease":4,"setup_ease_comment":"fine","hw_fit":"n/o","duration":"4–7 days","help_needed":["Yes, during setup","Yes, during use"],"n_attempted":0}""",
            a.toJson().toString()
        )
        assertNull(validateAnswers(s, a))
    }

    @Test fun choosing_no_clears_the_yes_options_and_back() {
        val both = FeedbackAnswers().toggleMulti(s, "help_needed", "Yes, during setup").toggleMulti(s, "help_needed", "Yes, during use")
        assertEquals(listOf("Yes, during setup", "Yes, during use"), (both.values["help_needed"] as Answer.Multi).values)
        val no = both.toggleMulti(s, "help_needed", "No")
        assertEquals(listOf("No"), (no.values["help_needed"] as Answer.Multi).values)
        val back = no.toggleMulti(s, "help_needed", "Yes, during use")
        assertEquals(listOf("Yes, during use"), (back.values["help_needed"] as Answer.Multi).values)
        assertNull(validateAnswers(s, back))
    }

    @Test fun toggling_an_option_off_and_the_last_one_off_removes_the_key() {
        val a = FeedbackAnswers().toggleMulti(s, "help_needed", "No")
        assertTrue(a.values.containsKey("help_needed"))
        assertFalse(a.toggleMulti(s, "help_needed", "No").values.containsKey("help_needed"))
    }

    @Test fun toggle_ignores_unknown_questions_non_multi_and_foreign_options() {
        val a = FeedbackAnswers()
        assertEquals(a, a.toggleMulti(s, "nope", "x"))
        assertEquals(a, a.toggleMulti(s, "role", "x"))
        assertEquals(a, a.toggleMulti(s, "help_needed", "Maybe"))
    }

    @Test fun multi_stays_in_schema_order_regardless_of_tap_order() {
        val a = FeedbackAnswers().toggleMulti(s, "help_needed", "Yes, during use").toggleMulti(s, "help_needed", "Yes, during setup")
        assertEquals(listOf("Yes, during setup", "Yes, during use"), (a.values["help_needed"] as Answer.Multi).values)
    }

    @Test fun clearing_an_answer_removes_its_key() {
        val a = FeedbackAnswers().withText("role", "x").withRating("setup_ease", 3).withChoice("duration", "2–3 days").withCount("n_failed", "4")
        assertEquals(4, a.values.size)
        assertFalse(a.withText("role", "").values.containsKey("role"))
        assertFalse(a.withText("role", "   ").values.containsKey("role"))
        assertFalse(a.withRating("setup_ease", null, cleared = true).values.containsKey("setup_ease"))
        assertEquals(Answer.Rating(null), a.withRating("setup_ease", null).values["setup_ease"])
        assertFalse(a.withChoice("duration", null).values.containsKey("duration"))
        assertFalse(a.withCount("n_failed", "").values.containsKey("n_failed"))
        assertFalse(a.withCount("n_failed", "abc").values.containsKey("n_failed"))
    }

    @Test fun text_is_stored_raw_while_editing_and_trimmed_on_the_wire() {
        val a = FeedbackAnswers().withText("role", "Owner ")
        assertEquals(Answer.Text("Owner "), a.values["role"])
        assertEquals("Owner", a.toJson()["role"]!!.toString().trim('"'))
    }

    @Test fun trimming_uses_the_exact_ecmascript_whitespace_set() {
        val bom = "\uFEFF"
        assertFalse(FeedbackAnswers().withText("role", bom).values.containsKey("role"))
        assertFalse(FeedbackAnswers().withText("role", "  \u3000").values.containsKey("role"))
        assertEquals("Owner", FeedbackAnswers().withText("role", bom + "Owner ").toJson()["role"]!!.let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        val long = FeedbackAnswers().withText("best", bom + "x".repeat(2000))
        assertNull(validateAnswers(s, long))
        assertEquals(2000, (long.toJson()["best"] as kotlinx.serialization.json.JsonPrimitive).content.length)
        val ctl = FeedbackAnswers().withText("role", "\u001Cx")
        assertEquals(Answer.Text("\u001Cx"), ctl.values["role"])
        assertNull(validateAnswers(s, ctl))
        assertEquals("\u001Cx", (ctl.toJson()["role"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("bad:role", validateAnswers(s, FeedbackAnswers(mapOf("role" to Answer.Text(bom)))))
        assertTrue(FeedbackAnswers.fromJson(s, obj("""{"role":"\uFEFF"}""")).values.isEmpty())
    }

    @Test fun count_ignores_non_digits_and_caps_at_one_million() {
        assertEquals(Answer.Count(12), FeedbackAnswers().withCount("n_attempted", "12a").values["n_attempted"])
        val big = FeedbackAnswers().withCount("n_attempted", "9999999")
        assertEquals("bad:n_attempted", validateAnswers(s, big))
        val huge = FeedbackAnswers().withCount("n_attempted", "99999999999999999999")
        assertEquals("bad:n_attempted", validateAnswers(s, huge))
        assertNull(validateAnswers(s, FeedbackAnswers().withCount("n_attempted", "1000000")))
    }

    @Test fun empty_answers_are_invalid() { assertEquals("empty", validateAnswers(s, FeedbackAnswers())) }

    @Test fun text_over_2000_is_bad() {
        assertNull(validateAnswers(s, FeedbackAnswers().withText("best", "x".repeat(2000))))
        assertEquals("bad:best", validateAnswers(s, FeedbackAnswers().withText("best", "x".repeat(2001))))
        assertNull(validateAnswers(s, FeedbackAnswers().withText("best", " " + "x".repeat(2000) + " ")))
    }

    @Test fun round_trips_through_json() {
        val a = FeedbackAnswers().withText("role", "Owner").withRating("setup_ease", 4).withText("setup_ease_comment", "fine")
            .withRating("hw_fit", null).withChoice("duration", "4–7 days")
            .toggleMulti(s, "help_needed", "Yes, during setup").withCount("n_attempted", "7")
        assertEquals(a, FeedbackAnswers.fromJson(s, a.toJson()))
    }

    @Test fun fromJson_drops_what_it_does_not_understand() {
        val a = FeedbackAnswers.fromJson(s, obj("""{"nope":1,"setup_ease":"x","role":"R"}"""))
        assertEquals(mapOf<String, Answer>("role" to Answer.Text("R")), a.values)
    }

    @Test fun fromJson_drops_comments_of_questions_without_one_and_wrong_shapes() {
        val a = FeedbackAnswers.fromJson(
            s,
            obj("""{"hw_fit_comment":"x","setup_ease":6,"setup_ease_comment":3,"duration":"a week","help_needed":[],"n_failed":-1,"n_retry":"3","n_completed":2.5,"role":"  "}""")
        )
        assertTrue(a.values.isEmpty())
    }

    @Test fun validate_flags_unknown_keys_and_comments_on_questions_without_one() {
        assertEquals("unknown:nope", validateAnswers(s, FeedbackAnswers(mapOf("nope" to Answer.Text("x")))))
        assertEquals("unknown:hw_fit_comment", validateAnswers(s, FeedbackAnswers(mapOf("hw_fit_comment" to Answer.Text("x")))))
        assertEquals("bad:setup_ease_comment", validateAnswers(s, FeedbackAnswers(mapOf("setup_ease_comment" to Answer.Rating(3)))))
    }

    @Test fun validate_flags_type_mismatches() {
        assertEquals("bad:role", validateAnswers(s, FeedbackAnswers(mapOf("role" to Answer.Count(7)))))
    }

    /** Mirrors the it.each table of worker/usage-report/test/feedback_schema.test.ts. */
    private val serverCases: List<Pair<String, String>> = listOf(
        """{}""" to "empty",
        """{"nope":"x"}""" to "unknown:nope", """{"hw_fit_comment":"x"}""" to "unknown:hw_fit_comment",
        """{"setup_ease":6}""" to "bad:setup_ease", """{"setup_ease":2.5}""" to "bad:setup_ease", """{"setup_ease":"N/O"}""" to "bad:setup_ease",
        """{"duration":"a week"}""" to "bad:duration",
        """{"help_needed":["No","Yes, during use"]}""" to "bad:help_needed", """{"help_needed":[]}""" to "bad:help_needed",
        """{"help_needed":["No","No"]}""" to "bad:help_needed",
        """{"n_failed":-1}""" to "bad:n_failed", """{"n_failed":"3"}""" to "bad:n_failed",
        """{"role":"   "}""" to "bad:role", """{"best":"${"x".repeat(2001)}"}""" to "bad:best", """{"role":7}""" to "bad:role"
    )

    @Test fun server_cases_through_fromJson_are_dropped_or_give_the_same_error() {
        for ((raw, error) in serverCases) {
            val a = FeedbackAnswers.fromJson(s, obj(raw))
            val key = error.substringAfter(':', "")
            if (error == "empty") {
                assertEquals(raw, error, validateAnswers(s, a))
            } else if (a.values.containsKey(key)) {
                assertEquals(raw, error, validateAnswers(s, a))
            } else {
                // dropped by fromJson, so the app can never send it; nothing left to validate
                assertTrue(raw, a.values.isEmpty())
                assertEquals(raw, "empty", validateAnswers(s, a))
            }
        }
    }

    @Test fun server_cases_expressible_in_the_typed_model_give_the_same_error() {
        val typed: List<Pair<Map<String, Answer>, String>> = listOf(
            emptyMap<String, Answer>() to "empty",
            mapOf<String, Answer>("nope" to Answer.Text("x")) to "unknown:nope",
            mapOf<String, Answer>("hw_fit_comment" to Answer.Text("x")) to "unknown:hw_fit_comment",
            mapOf<String, Answer>("setup_ease" to Answer.Rating(6)) to "bad:setup_ease",
            mapOf<String, Answer>("setup_ease" to Answer.Rating(0)) to "bad:setup_ease",
            mapOf<String, Answer>("duration" to Answer.Choice("a week")) to "bad:duration",
            mapOf<String, Answer>("help_needed" to Answer.Multi(listOf("No", "Yes, during use"))) to "bad:help_needed",
            mapOf<String, Answer>("help_needed" to Answer.Multi(emptyList())) to "bad:help_needed",
            mapOf<String, Answer>("help_needed" to Answer.Multi(listOf("No", "No"))) to "bad:help_needed",
            mapOf<String, Answer>("n_failed" to Answer.Count(-1)) to "bad:n_failed",
            mapOf<String, Answer>("role" to Answer.Text("   ")) to "bad:role",
            mapOf<String, Answer>("best" to Answer.Text("x".repeat(2001))) to "bad:best"
        )
        for ((map, error) in typed) assertEquals(error, validateAnswers(s, FeedbackAnswers(map)), error)
    }
}
