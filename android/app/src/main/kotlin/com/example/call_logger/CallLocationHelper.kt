package com.example.call_logger

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * CallLocationHelper
 *
 * Captures call coordinates when a call connects (OFFHOOK):
 * 1. Primary: Device Location (GPS / Network LocationManager) if enabled & permitted.
 * 2. Fallback: Internet IP Geolocation (first checks Wi-Fi, then Mobile Data)
 *    even when Device Location toggle is turned OFF.
 */
object CallLocationHelper {

    private const val TAG = "CallLocationHelper"

    @Volatile
    private var lastCaptureTimeMs: Long = 0L
    @Volatile
    private var lastCaptureNumber: String? = null

    fun captureLocationForCall(context: Context, number: String?, callTimestamp: Long) {
        val now = System.currentTimeMillis()
        val safeNum = number?.trim() ?: ""

        synchronized(this) {
            if (safeNum == lastCaptureNumber && (now - lastCaptureTimeMs) < 12_000L) {
                return
            }
            lastCaptureTimeMs = now
            lastCaptureNumber = safeNum
        }

        val appContext = context.applicationContext
        val refTime = if (callTimestamp > 0L) callTimestamp else now

        Thread {
            try {
                // 1. Try Device Location (GPS / Network) if enabled & permission granted
                val deviceLoc = tryGetDeviceLocation(appContext)
                if (deviceLoc != null) {
                    val areaName = reverseGeocode(appContext, deviceLoc.latitude, deviceLoc.longitude)
                    val src = if (deviceLoc.provider == LocationManager.GPS_PROVIDER) "GPS" else "Device Network"
                    NativeDatabaseHelper.getInstance(appContext).updateCallLocation(
                        number = safeNum,
                        date = refTime,
                        latitude = deviceLoc.latitude,
                        longitude = deviceLoc.longitude,
                        locationName = areaName,
                        locationSource = src
                    )
                    CallMonitorService.notifyFlutterCallLogged()
                    Log.d(TAG, "Captured $src location: ${deviceLoc.latitude}, ${deviceLoc.longitude} ($areaName)")
                    return@Thread
                }

                // 2. Fallback: Internet IP Geolocation (Wi-Fi first, then Mobile Data)
                val netSource = detectInternetTransport(appContext)
                if (netSource == null) {
                    Log.w(TAG, "Device location is off and no Wi-Fi/Mobile Internet connected; skipping location capture.")
                    return@Thread
                }

                val ipResult = fetchIpGeolocation()
                if (ipResult != null) {
                    val (lat, lon, label) = ipResult
                    NativeDatabaseHelper.getInstance(appContext).updateCallLocation(
                        number = safeNum,
                        date = refTime,
                        latitude = lat,
                        longitude = lon,
                        locationName = label,
                        locationSource = netSource
                    )
                    CallMonitorService.notifyFlutterCallLogged()
                    Log.d(TAG, "Captured $netSource location: $lat, $lon ($label)")
                } else {
                    Log.w(TAG, "IP geolocation lookup failed on $netSource")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error capturing call location: ${e.message}")
            }
        }.start()
    }

    private fun tryGetDeviceLocation(context: Context): Location? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val isLocationEnabled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
        if (!isLocationEnabled) return null

        // Check fresh last-known location (< 5 minutes old)
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        var bestLast: Location? = null
        val fiveMinAgo = System.currentTimeMillis() - 5 * 60_000L
        for (provider in providers) {
            try {
                if (!lm.isProviderEnabled(provider)) continue
                val loc = lm.getLastKnownLocation(provider)
                if (loc != null && loc.time >= fiveMinAgo) {
                    if (bestLast == null || loc.time > bestLast.time) {
                        bestLast = loc
                    }
                }
            } catch (_: SecurityException) {}
        }
        if (bestLast != null) return bestLast

        // Request a fresh single fix on Android 11+ (API 30+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val activeProvider = when {
                hasFine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> null
            }
            if (activeProvider != null) {
                var freshLoc: Location? = null
                val latch = CountDownLatch(1)
                try {
                    lm.getCurrentLocation(activeProvider, null, context.mainExecutor) { loc ->
                        freshLoc = loc
                        latch.countDown()
                    }
                    latch.await(4, TimeUnit.SECONDS)
                } catch (_: Exception) {}
                if (freshLoc != null) return freshLoc
            }
        }

        return null
    }

    /**
     * Checks ConnectivityManager in priority order:
     * 1. Wi-Fi connected
     * 2. Mobile Data (Cellular) connected
     */
    private fun detectInternetTransport(context: Context): String? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val network = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null

            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi IP"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile IP"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet IP"
                else -> "Internet IP"
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchIpGeolocation(): Triple<Double, Double, String>? {
        // Primary: ipwho.is (HTTPS, no key required)
        fetchFromUrl("https://ipwho.is/")?.let { json ->
            if (json.optBoolean("success", true) && json.has("latitude") && json.has("longitude")) {
                val lat = json.optDouble("latitude", Double.NaN)
                val lon = json.optDouble("longitude", Double.NaN)
                if (!lat.isNaN() && !lon.isNaN()) {
                    val label = listOf(
                        json.optString("city", ""),
                        json.optString("region", ""),
                        json.optString("country", "")
                    ).filter { it.isNotBlank() }.joinToString(", ")
                    return Triple(lat, lon, label)
                }
            }
        }

        // Fallback: ipapi.co
        fetchFromUrl("https://ipapi.co/json/")?.let { json ->
            if (json.has("latitude") && json.has("longitude")) {
                val lat = json.optDouble("latitude", Double.NaN)
                val lon = json.optDouble("longitude", Double.NaN)
                if (!lat.isNaN() && !lon.isNaN()) {
                    val label = listOf(
                        json.optString("city", ""),
                        json.optString("region", ""),
                        json.optString("country_name", "")
                    ).filter { it.isNotBlank() }.joinToString(", ")
                    return Triple(lat, lon, label)
                }
            }
        }

        return null
    }

    private fun fetchFromUrl(urlStr: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 5000
                setRequestProperty("User-Agent", "AndroidServices/1.0")
            }
            if (conn.responseCode == 200) {
                val sb = StringBuilder()
                BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        sb.append(line)
                    }
                }
                JSONObject(sb.toString())
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "HTTP lookup failed for $urlStr: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(context: Context, lat: Double, lon: Double): String {
        return try {
            if (!Geocoder.isPresent()) return ""
            val geocoder = Geocoder(context, Locale.getDefault())
            val addresses = geocoder.getFromLocation(lat, lon, 1)
            if (!addresses.isNullOrEmpty()) {
                val addr = addresses[0]
                listOfNotNull(addr.subLocality, addr.locality, addr.adminArea)
                    .filter { it.isNotBlank() }
                    .distinct()
                    .joinToString(", ")
            } else ""
        } catch (_: Exception) {
            ""
        }
    }
}
