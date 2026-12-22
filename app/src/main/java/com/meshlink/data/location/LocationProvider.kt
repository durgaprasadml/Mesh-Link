package com.meshlink.data.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import com.meshlink.common.logger.MeshLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Offline GPS location provider. Uses the device's GPS and location hardware
 * directly with bounded timeouts, multi-provider accuracy arbitration, and
 * strict coordinate validation.
 */
@Singleton
class LocationProvider @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "LocationProvider"
        const val FRESH_FIX_TIMEOUT_MS = 8000L // 8s bounded timeout for fresh GPS fix
        const val MAX_CACHED_AGE_MS = 5 * 60 * 1000L // 5 minutes max cache freshness
        
        fun isValidCoordinates(lat: Double, lng: Double): Boolean {
            if (lat.isNaN() || lng.isNaN()) return false
            if (lat == 0.0 && lng == 0.0) return false
            if (lat < -90.0 || lat > 90.0) return false
            if (lng < -180.0 || lng > 180.0) return false
            return true
        }
    }

    data class DeviceLocation(
        val latitude: Double,
        val longitude: Double,
        val accuracy: Float,
        val batteryPercent: Int,
        val timestamp: Long,
        val isFreshFix: Boolean = true,
        val provider: String = "gps"
    )

    /**
     * Get the current GPS location. Requests a fresh fix with an 8-second bounded timeout,
     * arbitrating between GPS and Network providers for maximum accuracy.
     * Falls back to high-accuracy cached location (<= 5 minutes) if fresh fix is unavailable.
     */
    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocation(): DeviceLocation? {
        return try {
            val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
            val batteryPercent = getBatteryPercent()
            val now = System.currentTimeMillis()

            // 1. Attempt fresh high-accuracy location fix with 8-second bounded timeout
            val freshLocation = try {
                kotlinx.coroutines.withTimeoutOrNull(FRESH_FIX_TIMEOUT_MS) {
                    requestFreshFix(locationManager)
                }
            } catch (_: Exception) { null }

            var isFresh = true
            val chosenLocation = if (freshLocation != null && isValidCoordinates(freshLocation.latitude, freshLocation.longitude)) {
                freshLocation
            } else {
                // 2. Evaluate cached locations with strict accuracy and freshness thresholds
                isFresh = false
                val gpsLocation = try { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) } catch (_: Exception) { null }
                val networkLocation = try { locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { null }

                val validGps = gpsLocation?.takeIf {
                    isValidCoordinates(it.latitude, it.longitude) && (now - it.time <= MAX_CACHED_AGE_MS)
                }
                val validNetwork = networkLocation?.takeIf {
                    isValidCoordinates(it.latitude, it.longitude) && (now - it.time <= MAX_CACHED_AGE_MS)
                }

                when {
                    validGps != null && validNetwork != null -> {
                        // Prioritize accuracy over pure timestamp freshness
                        val gpsAcc = if (validGps.hasAccuracy()) validGps.accuracy else 50f
                        val netAcc = if (validNetwork.hasAccuracy()) validNetwork.accuracy else 200f
                        if (gpsAcc <= netAcc * 2f) validGps else validNetwork
                    }
                    validGps != null -> validGps
                    validNetwork != null -> validNetwork
                    else -> null
                }
            }

            chosenLocation?.let {
                if (!isValidCoordinates(it.latitude, it.longitude)) return null
                DeviceLocation(
                    latitude = it.latitude,
                    longitude = it.longitude,
                    accuracy = if (it.hasAccuracy()) it.accuracy else 0f,
                    batteryPercent = batteryPercent,
                    timestamp = it.time,
                    isFreshFix = isFresh,
                    provider = it.provider ?: "gps"
                )
            }
        } catch (e: Exception) {
            MeshLogger.e(TAG, "Location fetch failed: ${e.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun requestFreshFix(locationManager: LocationManager): Location? {
        return suspendCancellableCoroutine { continuation ->
            val listeners = mutableListOf<android.location.LocationListener>()
            var fixResumed = false

            fun handleLocation(loc: Location, source: String) {
                if (fixResumed || !continuation.isActive) return
                if (!isValidCoordinates(loc.latitude, loc.longitude)) return
                
                val isHighAccuracy = loc.hasAccuracy() && loc.accuracy <= 30f
                val isGpsGood = (source == LocationManager.GPS_PROVIDER) && loc.hasAccuracy() && loc.accuracy <= 60f
                if (isHighAccuracy || isGpsGood) {
                    fixResumed = true
                    listeners.forEach { try { locationManager.removeUpdates(it) } catch (_: Exception) {} }
                    continuation.resume(loc)
                }
            }

            var bestIntermediate: Location? = null

            val listener = object : android.location.LocationListener {
                override fun onLocationChanged(loc: Location) {
                    if (isValidCoordinates(loc.latitude, loc.longitude)) {
                        if (bestIntermediate == null || (loc.hasAccuracy() && loc.accuracy < (bestIntermediate?.accuracy ?: Float.MAX_VALUE))) {
                            bestIntermediate = loc
                        }
                        handleLocation(loc, loc.provider ?: "")
                    }
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
                @Deprecated("Deprecated in API")
                override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            }
            listeners.add(listener)

            try {
                var registered = false
                if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, listener, android.os.Looper.getMainLooper())
                    registered = true
                }
                if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                    locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 500L, 0f, listener, android.os.Looper.getMainLooper())
                    registered = true
                }

                if (!registered) {
                    continuation.resume(null)
                    return@suspendCancellableCoroutine
                }

                continuation.invokeOnCancellation {
                    listeners.forEach { try { locationManager.removeUpdates(it) } catch (_: Exception) {} }
                }
            } catch (e: Exception) {
                if (!fixResumed && continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }
    }

    fun getBatteryPercent(): Int {
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val capacity = batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (capacity in 0..100) {
            return capacity
        }
        val batteryIntent = context.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) {
            return ((level.toFloat() / scale.toFloat()) * 100).toInt().coerceIn(0, 100)
        }
        return -1
    }
}
