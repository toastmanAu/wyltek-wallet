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
