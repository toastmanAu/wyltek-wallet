package com.wyltek.wallet.agent.server

import com.wyltek.wallet.agent.DispatchResult
import com.wyltek.wallet.core.native.Intent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Result of routing a single HTTP request through [routeAgentRequest]. The HTTP server
 * (currently [AgentHttpServer], NanoHTTPD-backed) is responsible for turning this into an
 * actual wire response; this type keeps that translation trivial and testable without any
 * HTTP-server dependency at all.
 */
data class RouteResult(
    val status: Int,
    val contentType: String = "application/json",
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
    /** A binary body; when set it is sent instead of [body]. Compare with contentEquals, not equals. */
    val bytes: ByteArray? = null
)

private val LOGO_ID_RE = Regex("[0-9a-f]{16}")

/** The terminal's `x-terminal-logo` request header, only when it is 16 lower-case hex or `none`; anything else is untrusted noise. */
fun terminalLogoHeaderOrNull(value: String?): String? =
    value?.takeIf { it == "none" || LOGO_ID_RE.matches(it) }

/** The terminal's `x-terminal-pin` request header: 16 lower-case hex or `none`, else untrusted noise. */
fun terminalOwnerPinHeaderOrNull(value: String?): String? = terminalLogoHeaderOrNull(value)

/**
 * The reply headers announcing the owner PIN. The PIN is optional: a failure here must not cost the terminal its
 * answer, and then no PIN header is sent. A stored odd value never reaches a header.
 */
private suspend fun ownerPinHeaders(port: AgentDispatchPort, token: String, terminalPin: String?, now: Long, report: Boolean): Map<String, String> {
    val announced = try {
        port.terminalOwnerPinAnnounce(token, terminalPin, now, report)?.takeIf { LOGO_ID_RE.matches(it) }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        runCatching { android.util.Log.w("AgentRouter", "owner PIN announce failed: ${e.javaClass.simpleName}") }
        null
    }
    return if (announced == null) emptyMap() else mapOf("x-terminal-pin" to announced)
}

private val json = Json { ignoreUnknownKeys = true }

/**
 * Pure router for the Agent Gateway HTTP API — the single source of truth for routes,
 * status codes, and response bodies. No HTTP-server dependency: callable directly from
 * host-JVM tests, and wrapped by [AgentHttpServer] on device.
 *
 * Routes:
 *   POST /v1/intent               — dispatch an agent intent, returns 200/202/403/502
 *   GET  /v1/intent/{id}          — poll a pending intent by row ID
 *   GET  /v1/account              — list all registered token accounts
 *   POST /relay/intent            — relay-compatible async facade: accept an intent,
 *                                    return {"status":"queued","intent_id":<id>} immediately
 *   GET  /relay/intent/{intent_id} — poll a /relay-facade intent by intent_id; 404 if unknown
 *   POST /relay/ckb                — token-gated, method-whitelisted CKB read-RPC proxy
 *   POST /v1/prepaid/journal       — verify + settle a prepaid terminal journal batch (x-device-token)
 *   GET  /v1/prepaid/cards         — active prepaid card set for terminals (x-device-token)
 *   GET  /v1/merchant/profile      — the stored merchant profile for a paired terminal (x-device-token, no scope)
 *   POST /v1/terminal/hello        — a paired terminal announces itself (x-device-token, no scope)
 *   GET  /v1/terminal/network      — the network a paired terminal is served on: {"network":"mainnet"|"testnet"} (x-device-token, no scope)
 *   GET  /v1/terminal/logo         — the published merchant logo blob, octet-stream (x-device-token, no scope); 404 when none
 *   GET  /v1/terminal/pin          — the 60-byte owner PIN record, octet-stream (x-device-token, no scope); 404 when none
 *   GET  /v1/prepaid/staff         — active staff keys that have a PIN (key_id, pin_ver, pin_check; max 16) for terminals (x-device-token)
 *
 * [port] is an [AgentDispatchPort] — on device it is an adapter over AgentGateway;
 * in host-JVM tests it is a pure in-memory fake.
 *
 * [sourceIp] is advisory only (passed through to [AgentDispatchPort.dispatch] /
 * [AgentDispatchPort.submitRelayIntent]) — the token is what actually gates access.
 */
suspend fun routeAgentRequest(
    method: String,
    path: String,
    header: (String) -> String?,
    body: String,
    port: AgentDispatchPort,
    sourceIp: String = "0.0.0.0"
): RouteResult {
    val relayIntentIdRegex = Regex("^/relay/intent/(.+)$")
    val intentIdRegex = Regex("^/v1/intent/(.+)$")

    return when {
        method == "POST" && path == "/v1/intent" -> {
            val req = try {
                json.decodeFromString(IntentRequest.serializer(), body)
            } catch (e: Exception) {
                return result(400, IntentStatusResponse("bad_request"))
            }
            val intent = Intent(
                op = req.op,
                asset = req.asset,
                to = req.to,
                amount = req.amount,
                nonce = req.nonce,
                action = req.action,
                daoRef = req.daoRef
            )
            val now = System.currentTimeMillis() / 1000
            when (val d = port.dispatch(req.token, intent, sourceIp, now)) {
                is DispatchResult.Sent ->
                    ok(IntentResponse("sent", txHash = d.txHash))
                is DispatchResult.Approval ->
                    result(202, IntentResponse("needs_approval", pendingId = d.pendingId))
                is DispatchResult.Denied ->
                    result(403, IntentResponse("denied", reason = d.reason))
                is DispatchResult.Failed ->
                    result(502, IntentResponse("failed", reason = d.message))
            }
        }

        method == "GET" && intentIdRegex.matches(path) -> {
            val idStr = intentIdRegex.matchEntire(path)!!.groupValues[1]
            val id = idStr.toLongOrNull()
                ?: return result(400, IntentStatusResponse("bad_id"))
            val status = port.pendingStatus(id)
                ?: return result(404, IntentStatusResponse("not_found"))
            ok(status)
        }

        method == "GET" && path == "/v1/account" ->
            ok(port.accounts(), ListSerializers.accountInfoList)

        method == "POST" && path == "/relay/intent" -> {
            val req = try {
                json.decodeFromString(IntentRequest.serializer(), body)
            } catch (e: Exception) {
                return result(400, IntentStatusResponse("bad_request"))
            }
            val intent = Intent(
                op = req.op, asset = req.asset, to = req.to, amount = req.amount,
                nonce = req.nonce, action = req.action, daoRef = req.daoRef
            )
            val now = System.currentTimeMillis() / 1000
            val intentId = port.submitRelayIntent(req.token, intent, sourceIp, now)
            ok(RelayAcceptResponse("queued", intentId))
        }

        method == "GET" && relayIntentIdRegex.matches(path) -> {
            val id = relayIntentIdRegex.matchEntire(path)!!.groupValues[1]
            val status = port.relayIntentStatus(id)
                ?: return result(404, IntentStatusResponse("not_found"))
            ok(status)
        }

        method == "POST" && path == "/relay/ckb" -> {
            val token = header("x-device-token") ?: ""
            val rpcMethod = try {
                Json.parseToJsonElement(body).jsonObject["method"]?.jsonPrimitive?.content ?: ""
            } catch (e: Exception) { "" }
            when (val r = port.proxyChainRead(token, rpcMethod, body, header("x-terminal-network"))) {
                is ChainProxyResult.Ok -> RouteResult(200, "application/json", r.body)
                ChainProxyResult.BadToken -> RouteResult(401)
                ChainProxyResult.BadMethod -> RouteResult(403)
                ChainProxyResult.WrongNetwork -> RouteResult(409)
                is ChainProxyResult.Upstream -> RouteResult(502)
            }
        }

        method == "POST" && path == "/v1/prepaid/journal" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            val req = try { json.decodeFromString(PrepaidJournalRequest.serializer(), body) } catch (e: Exception) { return RouteResult(400) }
            when (val r = port.prepaidJournal(token, req.entriesHex, sourceIp, System.currentTimeMillis() / 1000)) {
                PrepaidJournalResult.BadToken -> RouteResult(401)
                is PrepaidJournalResult.BadRequest -> RouteResult(400, "application/json", """{"error":${kotlinx.serialization.json.JsonPrimitive(r.reason)}}""")
                is PrepaidJournalResult.Ok -> RouteResult(200, "application/json", json.encodeToString(PrepaidJournalResponse.serializer(), PrepaidJournalResponse(r.results)))
            }
        }
        method == "GET" && path == "/v1/prepaid/cards" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            when (val r = port.prepaidCards(token, sourceIp, System.currentTimeMillis() / 1000)) {
                PrepaidCardsResult.BadToken -> RouteResult(401)
                is PrepaidCardsResult.Ok -> RouteResult(200, "application/json", json.encodeToString(PrepaidCardsResponse.serializer(), PrepaidCardsResponse(r.cards)))
            }
        }
        method == "GET" && path == "/v1/prepaid/staff" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            when (val r = port.prepaidStaff(token, sourceIp, System.currentTimeMillis() / 1000)) {
                PrepaidStaffResult.BadToken -> RouteResult(401)
                is PrepaidStaffResult.Ok -> RouteResult(200, "application/json", json.encodeToString(StaffKeysResponse.serializer(), StaffKeysResponse(r.staff)))
            }
        }

        method == "GET" && path == "/v1/merchant/profile" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            when (val r = port.merchantProfile(token, sourceIp, System.currentTimeMillis() / 1000)) {
                MerchantProfileResult.BadToken -> RouteResult(401)
                MerchantProfileResult.NotSet -> RouteResult(404)
                is MerchantProfileResult.Ok ->
                    // The terminal's parser is substring-based and cannot unescape: only emit a profile that
                    // passes the shared validator (printable ASCII, no quote/backslash), built by hand. The port has
                    // already matched the address to the token's account; this re-checks only the content.
                    when (val v = merchantProfileReply(r.profile, boundFirstAddress = r.profile.ckb_address)) {
                        is MerchantProfileResult.Ok -> RouteResult(
                            200, "application/json",
                            "{\"name\":\"${v.profile.name}\",\"business_name\":\"${v.profile.business_name}\"," +
                                "\"location\":\"${v.profile.location}\",\"ckb_address\":\"${v.profile.ckb_address}\"}",
                            headers = ownerPinHeaders(port, token, null, System.currentTimeMillis() / 1000, report = false)
                        )
                        else -> RouteResult(404)
                    }
            }
        }
        method == "POST" && path == "/v1/terminal/hello" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            if (body.toByteArray(Charsets.UTF_8).size > MAX_HELLO_BODY_BYTES) return RouteResult(400)
            val hello = try { json.decodeFromString(TerminalHello.serializer(), body) } catch (e: Exception) { return RouteResult(400) }
            if (!helloValid(hello)) return RouteResult(400)
            when (port.terminalHello(token, hello, sourceIp, System.currentTimeMillis() / 1000)) {
                TerminalHelloResult.BadToken -> RouteResult(401)
                TerminalHelloResult.BadRequest -> RouteResult(400)
                TerminalHelloResult.Ok -> RouteResult(200, "application/json", """{"ok":true}""")
            }
        }
        method == "GET" && path == "/v1/terminal/network" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            val now = System.currentTimeMillis() / 1000
            when (val r = port.terminalNetwork(token, sourceIp, now)) {
                TerminalNetworkResult.BadToken -> RouteResult(401)
                // Built by hand, compact: the terminal's parser matches the exact substring.
                is TerminalNetworkResult.Ok -> {
                    // The logo is optional: a failure here must not cost the terminal its network answer.
                    val announced = try {
                        port.terminalLogoAnnounce(token, terminalLogoHeaderOrNull(header("x-terminal-logo")), now)
                            ?.let { terminalLogoHeaderOrNull(it) } // never let a stored odd value reach a header
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Class name only; Log is absent on the host JVM, where logging must not become a second failure.
                        runCatching { android.util.Log.w("AgentRouter", "logo announce failed: ${e.javaClass.simpleName}") }
                        null
                    }
                    RouteResult(
                        200, "application/json", "{\"network\":\"${terminalNetworkWord(r.network)}\"}",
                        headers = (if (announced == null) emptyMap() else mapOf("x-terminal-logo" to announced)) +
                            ownerPinHeaders(port, token, terminalOwnerPinHeaderOrNull(header("x-terminal-pin")), now, report = true)
                    )
                }
            }
        }
        method == "GET" && path == "/v1/terminal/logo" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            when (val r = port.terminalLogo(token)) {
                TerminalLogoResult.BadToken -> RouteResult(401)
                TerminalLogoResult.None -> RouteResult(404)
                is TerminalLogoResult.Ok -> RouteResult(200, "application/octet-stream", bytes = r.blob)
            }
        }

        method == "GET" && path == "/v1/terminal/pin" -> {
            val token = header("x-device-token") ?: return RouteResult(401)
            when (val r = port.terminalOwnerPin(token)) {
                TerminalPinResult.BadToken -> RouteResult(401)
                TerminalPinResult.None -> RouteResult(404)
                is TerminalPinResult.Ok -> RouteResult(200, "application/octet-stream", bytes = r.record)
            }
        }

        else -> RouteResult(404)
    }
}

private fun ok(response: IntentResponse) = result(200, response)
private fun ok(response: IntentStatusResponse) = result(200, response)
private fun ok(response: RelayAcceptResponse) = result(200, response)
private fun ok(response: List<AccountInfo>, serializer: kotlinx.serialization.KSerializer<List<AccountInfo>>) =
    RouteResult(200, "application/json", json.encodeToString(serializer, response))

private fun result(status: Int, response: IntentResponse) =
    RouteResult(status, "application/json", json.encodeToString(IntentResponse.serializer(), response))

private fun result(status: Int, response: IntentStatusResponse) =
    RouteResult(status, "application/json", json.encodeToString(IntentStatusResponse.serializer(), response))

private fun result(status: Int, response: RelayAcceptResponse) =
    RouteResult(status, "application/json", json.encodeToString(RelayAcceptResponse.serializer(), response))

/** kotlinx.serialization needs an explicit serializer for List<AccountInfo>; kept in one place. */
private object ListSerializers {
    val accountInfoList = kotlinx.serialization.builtins.ListSerializer(AccountInfo.serializer())
}
