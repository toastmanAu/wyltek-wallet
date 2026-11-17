package com.wyltek.wallet.feedback

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class HttpReply(val status: Int, val body: String)

/** Throws [IOException] on network failure. */
fun interface FeedbackTransport {
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: String): HttpReply
}

private fun defaultOkHttp(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .writeTimeout(30, TimeUnit.SECONDS)
    .build()

class OkHttpFeedbackTransport(private val client: OkHttpClient = defaultOkHttp()) : FeedbackTransport {
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String): HttpReply =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(url)
                .method(method, body.toRequestBody("application/json".toMediaType()))
            headers.forEach { (k, v) -> builder.header(k, v) }
            client.newCall(builder.build()).execute().use { resp ->
                HttpReply(resp.code, resp.body?.string() ?: "")
            }
        }
}

sealed interface SubmitResult {
    data class Stored(val terminalId: String) : SubmitResult
    data class Rejected(val detail: String) : SubmitResult
    data object Unauthorized : SubmitResult
    data object TooLarge : SubmitResult
    data class Unavailable(val reason: String) : SubmitResult
}

private const val MAX_BODY_BYTES: Int = 64_000
private const val SCHEMA_ID: String = "kenya-pilot-v1"
private val clientJson: Json = Json { encodeDefaults = true }

class FeedbackClient(
    private val transport: FeedbackTransport,
    private val origin: String = "https://report.blackboxdata.xyz",
) {
    suspend fun submit(
        token: String,
        submissionId: String,
        submittedAt: Long,
        profile: MerchantProfile,
        appVersion: String,
        answers: JsonObject,
    ): SubmitResult {
        val body = buildJsonObject {
            put("schema", SCHEMA_ID)
            put("submission_id", submissionId)
            put("submitted_at", submittedAt)
            put("profile", clientJson.encodeToJsonElement(MerchantProfile.serializer(), profile))
            put("app_version", appVersion)
            put("answers", answers)
        }
        return call("POST", "/v1/feedback", token, body)
    }

    suspend fun putProfile(token: String, profile: MerchantProfile): SubmitResult =
        call("PUT", "/v1/profile", token, clientJson.encodeToJsonElement(MerchantProfile.serializer(), profile))

    private suspend fun call(method: String, path: String, token: String, body: JsonElement): SubmitResult {
        val text = clientJson.encodeToString(JsonElement.serializer(), body)
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) return SubmitResult.TooLarge
        val reply = try {
            transport.send(
                method,
                origin + path,
                mapOf("x-feedback-token" to token, "content-type" to "application/json"),
                text,
            )
        } catch (e: IOException) {
            // Class name only: messages can embed URLs and headers (the token).
            return SubmitResult.Unavailable(e.javaClass.simpleName)
        }
        return when (reply.status) {
            200 -> terminalOf(reply.body)?.let { SubmitResult.Stored(it) } ?: SubmitResult.Unavailable("unreadable reply")
            400 -> SubmitResult.Rejected(rejectionDetail(reply.body))
            401 -> SubmitResult.Unauthorized
            413 -> SubmitResult.TooLarge
            else -> SubmitResult.Unavailable("HTTP ${reply.status}")
        }
    }

    private fun parseObject(text: String): JsonObject? =
        try { Json.parseToJsonElement(text).jsonObject } catch (e: Exception) { null }

    private fun stringField(o: JsonObject?, key: String): String? {
        val p = o?.get(key) as? JsonPrimitive ?: return null
        return if (p.isString) p.contentOrNull?.takeIf { it.isNotEmpty() } else null
    }

    private fun terminalOf(text: String): String? = stringField(parseObject(text), "terminal")

    private fun rejectionDetail(text: String): String {
        val o = parseObject(text)
        return stringField(o, "detail") ?: stringField(o, "error") ?: "bad_request"
    }
}
