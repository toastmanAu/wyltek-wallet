package com.wyltek.wallet.agent.provisioning

/** Stable mDNS instance name for this device: "blackbox-" + first 8 alphanumerics of the id. */
fun serviceNameFor(deviceId: String): String =
    "blackbox-" + deviceId.filter { it.isLetterOrDigit() }.take(8).lowercase()

/**
 * The prepaid fields for one token's QR (I5): K_debit is a secret that lets a terminal write card records,
 * so it travels only with a token that was minted with Scope.PREPAID_SETTLE. Otherwise both are null and
 * [buildProvisioningBundle] omits them.
 */
fun prepaidBundleFields(mintedWithPrepaid: Boolean, kDebitHex: String?, merchantIdHex: String?): Pair<String?, String?> =
    if (mintedWithPrepaid) kDebitHex to merchantIdHex else null to null

/** SHA-256 of the TLS cert's SubjectPublicKeyInfo, as 64 lowercase hex chars (see AgentTls.pinHex). */
private val TLS_PIN_HEX = Regex("[0-9a-f]{64}")

/** First eight hex chars of the TLS pin: what the Agent screen and the POS both display. */
fun pinPrefix(pinHex: String): String = pinHex.take(8)

/**
 * Wi-Fi credentials for the terminal. The password is a secret: [toString] never prints it,
 * and it must be held in memory only.
 */
data class WifiCreds(val ssid: String, val password: String) {
    override fun toString(): String = "WifiCreds(ssid=<${ssid.length} chars>, password=<redacted>)"
}

/**
 * True when the SSID is 1..32 UTF-8 bytes and the password is empty (open network) or 8..63 UTF-8 bytes
 * (the WPA2 limit is on the wire bytes, not characters). Neither may contain a NUL character.
 */
fun wifiValid(w: WifiCreds): Boolean {
    if (w.ssid.contains('\u0000') || w.password.contains('\u0000')) return false
    val ssidBytes = w.ssid.toByteArray(Charsets.UTF_8).size
    val passBytes = w.password.toByteArray(Charsets.UTF_8).size
    return ssidBytes in 1..32 && (passBytes == 0 || passBytes in 8..63)
}

private fun b64url(s: String): String =
    java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray(Charsets.UTF_8))

/**
 * Wi-Fi-only QR content for the two-code fallback: exactly `{"wifi_ssid":"<b64url>","wifi_pass":"<b64url>"}`,
 * encoded as in [buildProvisioningBundle]. Invalid [wifi] (see [wifiValid]) throws IllegalArgumentException;
 * the message never contains the password.
 */
fun buildWifiBundle(wifi: WifiCreds): String {
    require(wifiValid(wifi)) { "wifi credentials are invalid" }
    return """{"wifi_ssid":"${b64url(wifi.ssid)}","wifi_pass":"${b64url(wifi.password)}"}"""
}

/**
 * Compact provisioning bundle for the BlackBox POS, or null if the device is not
 * yet paired to the relay (deviceId null/blank).
 *
 * Format (compact, no spaces — the POS matches the literal substrings
 * `"device_id":"`, `"token":"`, `"service_name":"`, `"tls_pin":"`, `"k_debit":"` and `"merchant_id":"`
 * with strstr, NOT a JSON parser):
 *   {"device_id":"<uuid>","token":"<biscuit base64>","service_name":"<mDNS name>","tls_pin":"<64 hex>"}
 *   {"device_id":"<uuid>","token":"<biscuit base64>","service_name":"<mDNS name>","tls_pin":"<64 hex>","k_debit":"<32 hex>","merchant_id":"<16 hex>"}
 *
 * tls_pin is required and must be 64 lowercase hex (SHA-256 of the Vault TLS cert's SPKI);
 * anything else throws IllegalArgumentException. It sits immediately after service_name and
 * before the prepaid fields.
 *
 * The prepaid fields k_debit and merchant_id are appended only when BOTH are non-null.
 *
 * Optional, appended after any prepaid fields in this order, each only when non-null:
 *   ,"wifi_ssid":"<b64url>","wifi_pass":"<b64url>"   (UTF-8 bytes, base64url, NO padding; an open network has "wifi_pass":"")
 *   ,"start_block":<decimal>   (a bare JSON number, NOT quoted: the POS matches `"start_block":` then digits)
 * An invalid [wifi] (see [wifiValid]) or a negative [startBlock] throws IllegalArgumentException; the message
 * never contains the password.
 *
 * Built as a manual string, not org.json.JSONObject: org.json is stubbed in JVM
 * unit tests. All values are quote-free by construction (UUID + URL-safe base64 + mDNS name + hex + digits),
 * so no escaping is required.
 */
fun buildProvisioningBundle(
    deviceId: String?,
    token: String,
    tlsPinHex: String,
    kDebitHex: String? = null,
    merchantIdHex: String? = null,
    wifi: WifiCreds? = null,
    startBlock: Long? = null,
): String? {
    require(TLS_PIN_HEX.matches(tlsPinHex)) { "tls_pin must be 64 lowercase hex" }
    require(wifi == null || wifiValid(wifi)) { "wifi credentials are invalid" }
    require(startBlock == null || startBlock >= 0) { "start_block must not be negative" }
    val id = deviceId?.ifBlank { null } ?: return null
    val svc = serviceNameFor(id)
    val prepaid = if (kDebitHex != null && merchantIdHex != null) {
        ""","k_debit":"$kDebitHex","merchant_id":"$merchantIdHex""""
    } else {
        ""
    }
    val wifiFields = if (wifi != null) {
        ""","wifi_ssid":"${b64url(wifi.ssid)}","wifi_pass":"${b64url(wifi.password)}""""
    } else {
        ""
    }
    val start = if (startBlock != null) ""","start_block":$startBlock""" else ""
    return """{"device_id":"$id","token":"$token","service_name":"$svc","tls_pin":"$tlsPinHex"$prepaid$wifiFields$start}"""
}
