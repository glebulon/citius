package com.citius

import android.annotation.SuppressLint
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Looper

/**
 * Emits GNSS clock reference points while a session log is open: each fix
 * pairs Location.time (the receiver's own UTC) with
 * Location.elapsedRealtimeNanos (the phone monotonic clock every log row
 * shares). The overlay uses the pairs to retime GPS samples exactly.
 *
 * Runs regardless of which GPS source the user selected — this is a clock
 * reference only; it produces no position telemetry. Requires
 * ACCESS_FINE_LOCATION, held by the caller. Callbacks arrive on the main
 * thread.
 */
class GnssClockReference(
    private val locationManager: LocationManager,
    private val emit: (elapsedNs: Long, gnssUtcMs: Long, uncertaintyMs: Double?) -> Unit
) {
    @Volatile private var active = false

    private val listener = LocationListener(::onLocation)

    private fun onLocation(location: Location) {
        val elapsedNs = location.elapsedRealtimeNanos
        if (elapsedNs == 0L) return
        val uncertaintyMs = if (Build.VERSION.SDK_INT >= 29 &&
            location.hasElapsedRealtimeUncertaintyNanos()) {
            location.elapsedRealtimeUncertaintyNanos / 1e6
        } else null
        emit(elapsedNs, location.time, uncertaintyMs)
    }

    /** Returns false when the GPS provider is disabled (nothing will arrive). */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (active) return true
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) return false
        active = true
        locationManager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper())
        return true
    }

    fun stop() {
        if (!active) return
        active = false
        locationManager.removeUpdates(listener)
    }
}
