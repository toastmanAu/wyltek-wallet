package com.wyltek.wallet.feedback

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class QType {
    @SerialName("text") TEXT,
    @SerialName("rating") RATING,
    @SerialName("choice") CHOICE,
    @SerialName("multi") MULTI,
    @SerialName("count") COUNT
}

@Serializable
data class Question(
    val id: String,
    val type: QType,
    val label: String,
    val comment: Boolean = false,
    val options: List<String> = emptyList(),
    val exclusive: String? = null
)

@Serializable
data class Section(
    val title: String,
    val intro: String? = null,
    val questions: List<Question>
)

@Serializable
data class FeedbackSchema(
    val id: String,
    val title: String,
    val intro: String,
    val scale: String,
    val sections: List<Section>
) {
    /** All questions in form order. */
    val questions: List<Question> by lazy(LazyThreadSafetyMode.PUBLICATION) { sections.flatMap { it.questions } }

    fun question(id: String): Question? = questions.firstOrNull { it.id == id }
}

object FeedbackSchemas {
    /** Same literal as the Worker's SCHEMA_SHA256 (worker/usage-report/src/feedback_schema.ts). */
    const val KENYA_PILOT_V1_SHA256: String = "e33aac6b945b37c8c1f262527ccfb947a6304ce6dc3260111b7de68aa5123eb1"

    private const val RESOURCE: String = "/feedback/kenya-pilot-v1.json"
    private val json: Json = Json { ignoreUnknownKeys = true }

    private val bytes: ByteArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val stream = FeedbackSchemas::class.java.getResourceAsStream(RESOURCE)
            ?: error("missing resource $RESOURCE")
        stream.use { it.readBytes() }
    }

    private val parsed: FeedbackSchema by lazy(LazyThreadSafetyMode.PUBLICATION) {
        json.decodeFromString(FeedbackSchema.serializer(), bytes.toString(Charsets.UTF_8))
    }

    fun kenyaPilotV1(): FeedbackSchema = parsed

    fun resourceBytes(): ByteArray = bytes.copyOf()
}
