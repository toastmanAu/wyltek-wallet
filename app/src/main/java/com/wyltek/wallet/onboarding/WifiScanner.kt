package com.wyltek.wallet.onboarding

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import androidx.core.content.ContextCompat

/** Android edge of the Wi-Fi picker; the selection rules are in WifiNetworks.kt. */
object WifiScanner {
    /** The permission the scan needs on this Android version. */
    fun requiredPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, requiredPermission()) == PackageManager.PERMISSION_GRANTED

    /** Android 12 and below return no scan results while location services are off. */
    fun locationServicesOk(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33) return true
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return lm.isLocationEnabled
    }

    private fun wifi(context: Context) = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    /** Asks for a fresh scan; false when Android throttled it (the cached results are still readable). */
    @Suppress("DEPRECATION")
    fun requestScan(context: Context): Boolean = try { wifi(context)?.startScan() ?: false } catch (_: SecurityException) { false }

    /** Cached scan results as raw rows; empty without permission. */
    @Suppress("DEPRECATION")
    fun results(context: Context): List<WifiScanRow> = try {
        wifi(context)?.scanResults.orEmpty().map { r ->
            val ssid = if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.removeSurrounding("\"").orEmpty() else r.SSID.orEmpty()
            WifiScanRow(ssid, r.frequency, r.level, r.capabilities.orEmpty())
        }
    } catch (_: SecurityException) { emptyList() }

    /** Name of the network the phone is on, when readable (needs the same permission); null otherwise. */
    @Suppress("DEPRECATION")
    fun currentSsid(context: Context): String? = try {
        wifi(context)?.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    } catch (_: SecurityException) { null }
}
