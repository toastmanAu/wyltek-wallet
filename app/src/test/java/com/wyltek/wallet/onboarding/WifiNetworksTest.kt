package com.wyltek.wallet.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiNetworksTest {
    private fun row(ssid: String, freq: Int = 2437, level: Int = -50, caps: String = "[WPA2-PSK-CCMP][ESS]") =
        WifiScanRow(ssid, freq, level, caps)

    @Test fun fiveGhzExcluded() {
        assertTrue(selectJoinableNetworks(listOf(row("a", freq = 5180))).isEmpty())
    }

    @Test fun sixGhzExcluded() {
        assertTrue(selectJoinableNetworks(listOf(row("a", freq = 5955))).isEmpty())
    }

    @Test fun bandEdgesIncluded() {
        assertEquals(2, selectJoinableNetworks(listOf(row("a", freq = 2400), row("b", freq = 2500))).size)
        assertTrue(selectJoinableNetworks(listOf(row("a", freq = 2399), row("b", freq = 2501))).isEmpty())
    }

    @Test fun enterpriseExcluded() {
        assertTrue(selectJoinableNetworks(listOf(row("corp", caps = "[WPA2-EAP-CCMP][ESS]"))).isEmpty())
    }

    @Test fun hiddenExcluded() {
        assertTrue(selectJoinableNetworks(listOf(row(""), row("  "))).isEmpty())
    }

    @Test fun sameSsidOnBothBandsOneRowWithTwoPointFourSignal() {
        val out = selectJoinableNetworks(listOf(row("home", freq = 5180, level = -30), row("home", freq = 2412, level = -70)))
        assertEquals(1, out.size)
        assertEquals(-70, out[0].level)
    }

    @Test fun sameSsidStrongestTwoPointFourKept() {
        val out = selectJoinableNetworks(listOf(row("home", level = -80), row("home", level = -40), row("home", level = -60)))
        assertEquals(listOf(-40), out.map { it.level })
    }

    @Test fun sortedStrongestFirst() {
        val out = selectJoinableNetworks(listOf(row("a", level = -80), row("b", level = -40), row("c", level = -60)))
        assertEquals(listOf("b", "c", "a"), out.map { it.ssid })
    }

    @Test fun securedFlag() {
        val out = selectJoinableNetworks(listOf(row("open", caps = "[ESS]"), row("psk")))
        assertFalse(out.first { it.ssid == "open" }.secured)
        assertTrue(out.first { it.ssid == "psk" }.secured)
    }

    @Test fun currentNetworkPreselectedWhenPresent() {
        val list = selectJoinableNetworks(listOf(row("home"), row("other", level = -30)))
        assertEquals("home", preselectedSsid(list, "home"))
    }

    @Test fun currentNetworkOnlyOnFiveGhzIsNotPreselected() {
        val list = selectJoinableNetworks(listOf(row("home", freq = 5180), row("other")))
        assertNull(preselectedSsid(list, "home"))
    }

    @Test fun nullOrAbsentCurrentNotPreselected() {
        val list = selectJoinableNetworks(listOf(row("other")))
        assertNull(preselectedSsid(list, null))
        assertNull(preselectedSsid(list, "home"))
    }

    @Test fun emptyListOffersManualEntry() {
        assertTrue(manualEntryOffered(emptyList()))
        assertTrue(manualEntryOffered(selectJoinableNetworks(listOf(row("a", freq = 5180)))))
    }

    @Test fun signalBarsMapping() {
        assertEquals(4, signalBars(-40))
        assertEquals(0, signalBars(-95))
        assertTrue(signalBars(-60) in 2..3)
    }

    // ── The terminal must land on the phone's network ──

    @Test fun sameNetworkAsThePhoneGivesNoNote() {
        assertNull(wifiMismatchNote("Shop WiFi", "Shop WiFi"))
    }

    @Test fun aDifferentNetworkNamesBothNetworks() {
        val note = wifiMismatchNote("Guest", "Shop WiFi")!!
        assertTrue(note.contains("\"Shop WiFi\""))
        assertTrue(note.contains("\"Guest\""))
    }

    @Test fun noNoteWhenThePhonesNetworkIsUnknownOrNothingIsChosen() {
        assertNull(wifiMismatchNote("Guest", null))
        assertNull(wifiMismatchNote("", "Shop WiFi"))
    }

    @Test fun networkNamesAreComparedExactly() {
        // Names are case sensitive: "shop" and "Shop" are two networks.
        assertTrue(wifiMismatchNote("shop", "Shop") != null)
    }

    // ── Waiting for the terminal ──

    @Test fun theWaitIsCalledSlowAfterAMinute() {
        assertEquals(60L, PAIR_SLOW_SECONDS)
    }

    @Test fun theSlowWaitCountsOnlyWhileTheTerminalCouldAnswer() {
        // The first of two codes only carries the Wi-Fi: the terminal cannot answer until the second is scanned.
        assertTrue(pairWaitCounts(qrShown = true, splitQr = false, splitPage = 0))
        assertFalse(pairWaitCounts(qrShown = true, splitQr = true, splitPage = 0))
        assertTrue(pairWaitCounts(qrShown = true, splitQr = true, splitPage = 1))
        assertFalse(pairWaitCounts(qrShown = false, splitQr = false, splitPage = 0))
    }
}
