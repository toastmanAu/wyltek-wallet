package com.wyltek.wallet.onboarding

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/** Android edge of the Wi-Fi picker; the selection rules are in WifiNetworks.kt. */
object WifiScanner {
    private const val TAG = "WifiScanner"

    /**
     * Permissions to request together. Scan results need FINE location on every Android version (NEARBY_WIFI_DEVICES
     * alone is refused by WifiService on Android 13+); Android 12+ requires COARSE in the same request as FINE.
     */
    fun permissionsToRequest(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }.toTypedArray()

    /** True when the scan can be read: fine location, plus nearby-devices on Android 13+. */
    fun hasPermission(context: Context): Boolean {
        fun ok(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        return ok(Manifest.permission.ACCESS_FINE_LOCATION) &&
            (Build.VERSION.SDK_INT < 33 || ok(Manifest.permission.NEARBY_WIFI_DEVICES))
    }

    /** Android returns no scan results while location services are off. */
    fun locationServicesOk(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return true
        return lm.isLocationEnabled
    }

    private fun wifi(context: Context) = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    /** Asks for a fresh scan; false when Android throttled or refused it (the cached results may still be readable). */
    @Suppress("DEPRECATION")
    fun requestScan(context: Context): Boolean = try {
        wifi(context)?.startScan() ?: false
    } catch (e: SecurityException) {
        Log.w(TAG, "startScan refused: ${e.message}")
        false
    }

    /** Cached scan results as raw rows, or null when Android refused to hand them over (a permission is missing). */
    @Suppress("DEPRECATION")
    fun results(context: Context): List<WifiScanRow>? = try {
        wifi(context)?.scanResults.orEmpty().map { r ->
            val ssid = if (Build.VERSION.SDK_INT >= 33) r.wifiSsid?.toString()?.removeSurrounding("\"").orEmpty() else r.SSID.orEmpty()
            WifiScanRow(ssid, r.frequency, r.level, r.capabilities.orEmpty())
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "getScanResults refused: ${e.message}")
        null
    }

    /** Name of the network the phone is on, when readable (needs the same permission); null otherwise. */
    @Suppress("DEPRECATION")
    fun currentSsid(context: Context): String? = try {
        wifi(context)?.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
    } catch (_: SecurityException) { null }
}
