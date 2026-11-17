package com.wyltek.wallet.agent.provisioning

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

private const val PIN = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

class AgentProvisioningTest {

    @Test
    fun `bundle is compact json carrying device_id token service_name and tls_pin`() {
        val out = buildProvisioningBundle("dev-123", "tok-abc", PIN)
        assertEquals("""{"device_id":"dev-123","token":"tok-abc","service_name":"blackbox-dev123","tls_pin":"$PIN"}""", out)
    }

    @Test
    fun `bundle contains the POS substring markers and no space after colons`() {
        val out = buildProvisioningBundle("id", "t", PIN)!!
        assertTrue(out.contains("\"device_id\":\""))
        assertTrue(out.contains("\"token\":\""))
        assertTrue(out.contains("\"tls_pin\":\""))
        assertFalse("must be compact (no space after colon)", out.contains("\": \""))
    }

    @Test
    fun `long url-safe base64 token survives intact and untruncated`() {
        val token = "A".repeat(700) + "_-="
        val out = buildProvisioningBundle("11111111-2222-3333-4444-555555555555", token, PIN)!!
        assertTrue("token must appear whole", out.contains(token))
        assertTrue("must end on closing quote+brace", out.endsWith("\"}"))
    }

    @Test
    fun `null deviceId returns null (unpaired guard)`() {
        assertNull(buildProvisioningBundle(null, "tok", PIN))
    }

    @Test
    fun `blank deviceId returns null (unpaired guard)`() {
        assertNull(buildProvisioningBundle("   ", "tok", PIN))
    }

    @Test
    fun `bundle carries k_debit and merchant_id after tls_pin`() {
        val out = buildProvisioningBundle("dev-123", "tok-abc", PIN, kDebitHex = "00112233445566778899aabbccddeeff", merchantIdHex = "1122334455667788")
        assertEquals(
            """{"device_id":"dev-123","token":"tok-abc","service_name":"blackbox-dev123","tls_pin":"$PIN","k_debit":"00112233445566778899aabbccddeeff","merchant_id":"1122334455667788"}""",
            out
        )
    }

    @Test
    fun `bundle without prepaid fields is the three-field bundle plus tls_pin`() {
        assertEquals(
            """{"device_id":"dev-123","token":"tok-abc","service_name":"blackbox-dev123","tls_pin":"$PIN"}""",
            buildProvisioningBundle("dev-123", "tok-abc", PIN)
        )
        assertEquals(
            buildProvisioningBundle("dev-123", "tok-abc", PIN),
            buildProvisioningBundle("dev-123", "tok-abc", PIN, kDebitHex = "aa", merchantIdHex = null)
        )
    }

    @Test
    fun `k_debit travels only with a token minted with prepaid_settle`() {
        val k = "11".repeat(16); val m = "22".repeat(8)
        val (k1, m1) = prepaidBundleFields(mintedWithPrepaid = false, kDebitHex = k, merchantIdHex = m)
        assertNull(k1); assertNull(m1)
        val plain = buildProvisioningBundle("dev-1", "tok", PIN, k1, m1)!!
        assertFalse(plain.contains("k_debit")); assertFalse(plain.contains(k))
        val (k2, m2) = prepaidBundleFields(mintedWithPrepaid = true, kDebitHex = k, merchantIdHex = m)
        assertTrue(buildProvisioningBundle("dev-1", "tok", PIN, k2, m2)!!.contains("\"k_debit\":\"$k\""))
    }

    @Test
    fun `bundle carries tls_pin immediately after service_name and before k_debit`() {
        val b = buildProvisioningBundle("abc12345-x", "TOK", PIN, "00".repeat(16), "11".repeat(8))!!
        val i = b.indexOf("\"service_name\":\"")
        val p = b.indexOf("\"tls_pin\":\"$PIN\"")
        val k = b.indexOf("\"k_debit\":\"")
        assertTrue(i in 0 until p)
        assertTrue(p < k)
    }

    @Test
    fun `three-field bundle still carries tls_pin`() {
        assertTrue(buildProvisioningBundle("abc12345-x", "TOK", PIN)!!.contains("\"tls_pin\":\"$PIN\"}"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `uppercase pin is refused`() {
        buildProvisioningBundle("abc12345-x", "TOK", PIN.uppercase())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `63-char pin is refused`() {
        buildProvisioningBundle("abc12345-x", "TOK", PIN.dropLast(1))
    }

    @Test
    fun `pinPrefix is the first eight hex`() {
        assertEquals(PIN.take(8), pinPrefix(PIN))
    }

    @Test
    fun `existing bundles are byte identical with the new defaults`() {
        assertEquals(
            """{"device_id":"dev-123","token":"tok-abc","service_name":"blackbox-dev123","tls_pin":"$PIN"}""",
            buildProvisioningBundle("dev-123", "tok-abc", PIN, null, null, null, null)
        )
        assertEquals(
            """{"device_id":"dev-123","token":"tok-abc","service_name":"blackbox-dev123","tls_pin":"$PIN","k_debit":"00112233445566778899aabbccddeeff","merchant_id":"1122334455667788"}""",
            buildProvisioningBundle("dev-123", "tok-abc", PIN, "00112233445566778899aabbccddeeff", "1122334455667788", null, null)
        )
    }

    @Test
    fun `wifi and start_block are appended in order after the prepaid fields`() {
        val b = buildProvisioningBundle("d", "tok", PIN, wifi = WifiCreds("Shop WiFi", "pa\"ss\\word1"), startBlock = 21000000)!!
        assertTrue(b.endsWith(""","wifi_ssid":"U2hvcCBXaUZp","wifi_pass":"cGEic3Ncd29yZDE","start_block":21000000}"""))
        val p = buildProvisioningBundle("d", "tok", PIN, "00".repeat(16), "11".repeat(8), WifiCreds("Shop WiFi", "pa\"ss\\word1"), 5)!!
        assertTrue(p.indexOf("\"merchant_id\"") < p.indexOf("\"wifi_ssid\""))
        assertTrue(p.endsWith(""","start_block":5}"""))
    }

    @Test
    fun `start_block is a bare JSON number, the exact tail the terminal parses`() {
        // The firmware reads only "start_block":<digits> (agent_svc.cpp); a quoted value is dropped silently.
        val b = buildProvisioningBundle("d", "tok", PIN, startBlock = 21000000)!!
        assertTrue(b.endsWith(""","start_block":21000000}"""))
        assertFalse(b.contains(""""start_block":""""))
    }

    @Test
    fun `start_block alone and zero are emitted`() {
        assertTrue(buildProvisioningBundle("d", "tok", PIN, startBlock = 0)!!.endsWith(""","tls_pin":"$PIN","start_block":0}"""))
    }

    @Test
    fun `an open network has an empty password field`() {
        val b = buildProvisioningBundle("d", "tok", PIN, wifi = WifiCreds("Shop WiFi", ""))!!
        assertTrue(b.endsWith(""","wifi_ssid":"U2hvcCBXaUZp","wifi_pass":""}"""))
    }

    @Test
    fun `non ascii ssid round trips`() {
        val b = buildProvisioningBundle("d", "tok", PIN, wifi = WifiCreds("Caf\u00e9", ""))!!
        val field = Regex(""""wifi_ssid":"([^"]*)"""").find(b)!!.groupValues[1]
        assertFalse(field.contains("="))
        assertArrayEquals("Caf\u00e9".toByteArray(Charsets.UTF_8), java.util.Base64.getUrlDecoder().decode(field))
    }

    @Test
    fun `invalid wifi or negative height throws`() {
        fun bad(w: WifiCreds?, h: Long? = null) {
            try { buildProvisioningBundle("d", "tok", PIN, wifi = w, startBlock = h); fail("expected throw for $w $h") }
            catch (_: IllegalArgumentException) {}
        }
        bad(WifiCreds("a".repeat(33), ""))
        bad(WifiCreds("", ""))
        bad(WifiCreds("ok", "1234567"))
        bad(WifiCreds("ok", "a".repeat(64)))
        bad(WifiCreds("ok", "12345678\u0000"))
        bad(WifiCreds("o\u0000k", ""))
        bad(null, -1)
    }

    @Test
    fun `wifi limits are measured in utf8 bytes`() {
        assertTrue(wifiValid(WifiCreds("a".repeat(32), "a".repeat(63))))
        assertTrue(wifiValid(WifiCreds("a", "a".repeat(8))))
        // 11 x 3-byte chars = 33 bytes, only 11 characters
        assertFalse(wifiValid(WifiCreds("\u20ac".repeat(11), "")))
        assertTrue(wifiValid(WifiCreds("\u20ac".repeat(10), "")))
        // 4 x 2-byte chars = 8 bytes passes; 3 x 2 = 6 fails; 32 x 2 = 64 bytes fails
        assertTrue(wifiValid(WifiCreds("x", "\u00e9".repeat(4))))
        assertFalse(wifiValid(WifiCreds("x", "\u00e9".repeat(3))))
        assertFalse(wifiValid(WifiCreds("x", "\u00e9".repeat(32))))
    }

    @Test
    fun `wifi creds toString never prints the password`() {
        val s = WifiCreds("Shop WiFi", "hunter2hunter2").toString()
        assertFalse(s.contains("hunter2"))
    }

    @Test
    fun `wifi only bundle is exactly the two wifi fields`() {
        assertEquals(
            """{"wifi_ssid":"U2hvcCBXaUZp","wifi_pass":"cGEic3Ncd29yZDE"}""",
            buildWifiBundle(WifiCreds("Shop WiFi", "pa\"ss\\word1"))
        )
        assertEquals("""{"wifi_ssid":"U2hvcCBXaUZp","wifi_pass":""}""", buildWifiBundle(WifiCreds("Shop WiFi", "")))
    }

    @Test
    fun `wifi only bundle uses the same encoding as the combined bundle`() {
        val w = WifiCreds("Caf\u00e9 \u20ac", "p\u00e4ssword-1")
        val combined = buildProvisioningBundle("d", "tok", PIN, wifi = w)!!
        val inner = buildWifiBundle(w).removePrefix("{").removeSuffix("}")
        assertTrue(combined.endsWith(",$inner}"))
    }

    @Test
    fun `wifi only bundle refuses invalid credentials without echoing the password`() {
        try { buildWifiBundle(WifiCreds("ok", "short1")); fail("expected throw") }
        catch (e: IllegalArgumentException) { assertFalse(e.message.orEmpty().contains("short1")) }
    }
}
