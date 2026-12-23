package com.wyltek.wallet.onboarding

/** One raw Wi-Fi scan result, free of Android types so the selection rules are JVM-testable. */
data class WifiScanRow(val ssid: String, val frequencyMhz: Int, val level: Int, val capabilities: String)

/** One network the terminal could join, as the picker shows it. */
data class WifiChoice(val ssid: String, val level: Int, val secured: Boolean)

private const val BAND_2G_MIN = 2400
private const val BAND_2G_MAX = 2500

/** The terminal's ESP32-S3 has only a 2.4 GHz radio. */
private fun is24Ghz(mhz: Int) = mhz in BAND_2G_MIN..BAND_2G_MAX

/** The terminal cannot do WPA-Enterprise. */
private fun isEnterprise(caps: String) = caps.contains("EAP", ignoreCase = true)

private fun isSecured(caps: String) =
    listOf("WPA", "WEP", "SAE", "PSK", "OWE").any { caps.contains(it, ignoreCase = true) }

/**
 * Networks the terminal can join: 2.4 GHz, not enterprise, not hidden. A name seen on several access points appears
 * once, with its strongest 2.4 GHz signal. Strongest first.
 */
fun selectJoinableNetworks(rows: List<WifiScanRow>): List<WifiChoice> =
    rows.asSequence()
        .filter { it.ssid.isNotBlank() && is24Ghz(it.frequencyMhz) && !isEnterprise(it.capabilities) }
        .groupBy { it.ssid }
        .map { (ssid, group) ->
            val best = group.maxByOrNull { it.level }!!
            WifiChoice(ssid, best.level, isSecured(best.capabilities))
        }
        .sortedByDescending { it.level }

/** The phone's current network name when it is among [choices] (so on 2.4 GHz); otherwise null. */
fun preselectedSsid(choices: List<WifiChoice>, currentSsid: String?): String? =
    currentSsid?.takeIf { cur -> choices.any { it.ssid == cur } }

/** True when there is nothing to pick, so the manual field must be shown. */
fun manualEntryOffered(choices: List<WifiChoice>): Boolean = choices.isEmpty()

/** 0..4 signal bars from an RSSI in dBm. */
fun signalBars(levelDbm: Int): Int = when {
    levelDbm >= -55 -> 4
    levelDbm >= -65 -> 3
    levelDbm >= -75 -> 2
    levelDbm >= -85 -> 1
    else -> 0
}

/**
 * A note for the Wi-Fi step when the network picked for the terminal is not the one the phone is on. Only a note: one
 * router often gives its 2.4 and 5 GHz bands two names, and those are the same network. Null when the names match,
 * nothing is picked, or the phone's own network cannot be read.
 */
fun wifiMismatchNote(chosenSsid: String, phoneSsid: String?): String? {
    if (chosenSsid.isEmpty() || phoneSsid == null || chosenSsid == phoneSsid) return null
    return "This phone is on \"$phoneSsid\", not \"$chosenSsid\". The terminal can only reach this phone when both " +
        "are on the same network. If these are two separate networks, pairing will not finish: pick the one this phone is on."
}

/** How long the pairing code may wait for the terminal before the wizard says something may be wrong. */
const val PAIR_SLOW_SECONDS = 60L

/**
 * The slow-wait count runs only while the terminal could answer: a code is on show, and it is not the first of two
 * (that one only carries the Wi-Fi; the terminal says hello after the second).
 */
fun pairWaitCounts(qrShown: Boolean, splitQr: Boolean, splitPage: Int): Boolean = qrShown && (!splitQr || splitPage > 0)

const val PAIR_SLOW_NOTE =
    "The terminal has not answered yet. If it scanned the code, it may not have joined the Wi-Fi. Check these:"

/** Shown under "Having trouble?", and without asking once the wait is slow. */
val PAIR_HINTS: List<String> = listOf(
    "Make sure the phone and the terminal are on the same Wi-Fi network.",
    "Check the Wi-Fi password is correct (go Back to change it).",
    "Hold the phone 10 to 15 cm from the terminal's scanner.",
)

/** Shown on the Wi-Fi step of a shop whose terminal is already paired, before a new code can cut it off. */
const val PAIR_AGAIN_WARNING =
    "A terminal is already paired with this phone. When the new code appears, that terminal stops working with this " +
        "phone until it scans the code. Go back if you did not mean to pair again."
