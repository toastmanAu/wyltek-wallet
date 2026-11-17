package com.wyltek.wallet.feedback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Bech32mTest {
    private val mainnet = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqxwquc4"
    private val testnet = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdnnw7qkdnnclfkg59uzn8umtfd2kwxceqgutnjd"
    private val profile = MerchantProfile("Njeri", "Mama Njeri's Shop", "Nairobi", mainnet)

    private fun swap(s: String, i: Int): String = s.substring(0, i) + (if (s[i] == 'q') 'p' else 'q') + s.substring(i + 1)

    @Test fun mainnet_vector_is_valid() {
        assertTrue(bech32mValid(mainnet, listOf("ckb")))
        assertTrue(profileValid(profile))
    }

    @Test fun testnet_vector_has_a_valid_checksum_but_is_the_wrong_network() {
        assertTrue(bech32mValid(testnet, listOf("ckt")))
        assertFalse(bech32mValid(testnet, listOf("ckb")))
        assertFalse(profileValid(profile.copy(ckb_address = testnet)))
    }

    @Test fun last_character_changed() = assertFalse(profileValid(profile.copy(ckb_address = swap(mainnet, mainnet.length - 1))))
    @Test fun middle_character_changed() = assertFalse(profileValid(profile.copy(ckb_address = swap(mainnet, 40))))
    @Test fun uppercase_refused() = assertFalse(profileValid(profile.copy(ckb_address = mainnet.uppercase())))
    @Test fun truncated_by_one() = assertFalse(profileValid(profile.copy(ckb_address = mainnet.dropLast(1))))
    @Test fun legacy_short_address_refused() =
        assertFalse(profileValid(profile.copy(ckb_address = "ckb1qyq9qjett7ngswt065q5t5ypk0p6c9sgqdlq8gfx5c")))
    @Test fun ckb1_plus_50_q_refused() = assertFalse(profileValid(profile.copy(ckb_address = "ckb1" + "q".repeat(50))))
    @Test fun longer_than_200_refused() = assertFalse(bech32mValid("ckb1" + "q".repeat(200), listOf("ckb")))
    @Test fun empty_and_short_refused() {
        assertFalse(bech32mValid("", listOf("ckb")))
        assertFalse(bech32mValid("ckb1", listOf("ckb")))
    }
}
