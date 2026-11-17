package com.wyltek.wallet.feedback

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Test

class FeedbackSchemaTest {
    @Test fun resource_matches_the_workers_pinned_hash() {
        val hex = MessageDigest.getInstance("SHA-256").digest(FeedbackSchemas.resourceBytes()).joinToString("") { "%02x".format(it) }
        assertEquals(FeedbackSchemas.KENYA_PILOT_V1_SHA256, hex)
    }

    @Test fun has_43_questions_in_seven_sections() {
        val s = FeedbackSchemas.kenyaPilotV1()
        assertEquals("kenya-pilot-v1", s.id); assertEquals(7, s.sections.size); assertEquals(43, s.questions.size)
        assertEquals("business_type", s.questions.first().id); assertEquals("anything_else", s.questions.last().id)
    }

    @Test fun help_needed_is_multi_with_no_as_exclusive() {
        val q = FeedbackSchemas.kenyaPilotV1().question("help_needed")!!
        assertEquals(QType.MULTI, q.type); assertEquals("No", q.exclusive); assertEquals(3, q.options.size)
    }
}
