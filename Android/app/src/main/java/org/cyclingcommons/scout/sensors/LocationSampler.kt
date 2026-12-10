package org.cyclingcommons.scout.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat

/** Latest fix while RUNNING. Cleared / stopped on pause. */
data class LocationFix(
    val latitude: Double,
    val longitude: Double,
    /** Metres per second when the provider reported it; null otherwise. */
    val speedMps: Float?,
    /** Horizontal accuracy in metres, when the provider reported it. */
    val accuracyM: Float?,
    val timeMs: Long,
    /** Course bearing in degrees `[0, 360)` when reported by the provider. */
    val bearingDeg: Float? = null,
)

/**
 * ~1 Hz GPS while recording. GPS provider only (TECHNICAL §5 — no redundant network poll),
 * and updates are requested only between [start] and [stop] so idle costs nothing.
 */
class LocationSampler(context: Context) {
    private val app = context.applicationContext
    private val lm = app.getSystemService(LocationManager::class.java)

    @Volatile
    var latest: LocationFix? = null
        private set

    private var listening = false
    private var singleFixSignal: CancellationSignal? = null
    private var singleFixListener: LocationListener? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            location.toFix()?.let { latest = it }
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAnyLocationPermission(): Boolean =
        hasPermission() ||
            ContextCompat.checkSelfPermission(app, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (listening || !hasPermission()) return
        latest = null
        try {
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) return
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                UPDATE_INTERVAL_MS,
                0f,
                listener,
                Looper.getMainLooper(),
            )
            listening = true
            seedLastKnown()
        } catch (_: SecurityException) {
            listening = false
        }
    }

    fun stop() {
        cancelSingleFix()
        if (!listening) return
        try {
            lm.removeUpdates(listener)
        } catch (_: Exception) {
            // ignore
        }
        listening = false
    }

    /**
     * Request a one-shot location fix when not actively recording (e.g. standalone photo).
     * Seeds immediately from last-known location if available and cancels any prior request.
     */
    @SuppressLint("MissingPermission")
    fun requestSingleFix(onFix: (LocationFix?) -> Unit) {
        if (listening && latest != null) {
            onFix(latest)
            return
        }
        if (!hasAnyLocationPermission()) {
            onFix(null)
            return
        }
        cancelSingleFix()
        val lastKnown = bestLastKnown()
        if (lastKnown != null) {
            latest = lastKnown
            onFix(lastKnown)
        }
        val provider = pickSingleFixProvider() ?: return

        if (Build.VERSION.SDK_INT >= 30) {
            val signal = CancellationSignal()
            singleFixSignal = signal
            runCatching {
                lm.getCurrentLocation(provider, signal, app.mainExecutor) { loc ->
                    singleFixSignal = null
                    val fix = loc?.toFix()
                    if (fix != null) {
                        latest = fix
                        onFix(fix)
                    }
                }
            }
        } else {
            val oneShot = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    singleFixListener = null
                    val fix = location.toFix()
                    if (fix != null) {
                        latest = fix
                        onFix(fix)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                override fun onProviderEnabled(provider: String) = Unit
                override fun onProviderDisabled(provider: String) = Unit
            }
            singleFixListener = oneShot
            @Suppress("DEPRECATION")
            runCatching {
                lm.requestSingleUpdate(provider, oneShot, Looper.getMainLooper())
            }
        }
    }

    private fun pickSingleFixProvider(): String? {
        if (Build.VERSION.SDK_INT >= 31 && isEnabled(LocationManager.FUSED_PROVIDER)) {
            return LocationManager.FUSED_PROVIDER
        }
        if (isEnabled(LocationManager.NETWORK_PROVIDER)) {
            return LocationManager.NETWORK_PROVIDER
        }
        if (hasPermission() && isEnabled(LocationManager.GPS_PROVIDER)) {
            return LocationManager.GPS_PROVIDER
        }
        return null
    }

    private fun isEnabled(provider: String): Boolean =
        runCatching { lm.isProviderEnabled(provider) }.getOrDefault(false)

    fun cancelSingleFix() {
        singleFixSignal?.cancel()
        singleFixSignal = null
        singleFixListener?.let { l ->
            runCatching { lm.removeUpdates(l) }
        }
        singleFixListener = null
    }

    /** Tag the first samples with the last fix rather than nothing while GPS warms up. */
    @SuppressLint("MissingPermission")
    private fun seedLastKnown() {
        if (latest != null || !hasPermission()) return
        latest = runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }
            .getOrNull()
            ?.toFix()
    }

    @SuppressLint("MissingPermission")
    private fun bestLastKnown(): LocationFix? {
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
            if (hasPermission()) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        val best = providers
            .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
            .filter { it.toFix() != null }
            .maxByOrNull { it.time }
        return best?.toFix()
    }

    private fun Location.toFix(): LocationFix? {
        if (kotlin.math.abs(latitude) < 1e-5 && kotlin.math.abs(longitude) < 1e-5) return null
        return LocationFix(
            latitude = latitude,
            longitude = longitude,
            speedMps = if (hasSpeed()) speed else null,
            accuracyM = if (hasAccuracy()) accuracy else null,
            timeMs = time,
            bearingDeg = if (hasBearing()) bearing else null,
        )
    }

    private companion object {
        /** SPEC §4.2 cadence — one Scout sample per second. */
        const val UPDATE_INTERVAL_MS = 1_000L
    }
}
