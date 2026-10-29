package com.citius

import android.annotation.SuppressLint
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Phone-internal GNSS via [LocationManager.GPS_PROVIDER]. Emits the same
 * [NmeaEvent.Fix] and [NmeaEvent.Quality] events as the external NMEA receiver
 * (satellite count from [GnssStatus]; HDOP is not reported, so it stays null).
 * Callbacks arrive on the main thread. Caller holds ACCESS_FINE_LOCATION.
 */
class InternalGpsClient(
    private val locationManager: LocationManager,
    private val onStatus: (String) -> Unit,
    private val onEvent: (NmeaEvent) -> Unit
) : GpsClient {
    @Volatile private var active = false

    private val utcTime = SimpleDateFormat("HHmmss.SSS", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val utcDate = SimpleDateFormat("ddMMyy", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private val listener = LocationListener { location -> onEvent(NmeaEvent.Fix(toFix(location))) }

    private val gnss = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            var used = 0
            for (i in 0 until status.satelliteCount) if (status.usedInFix(i)) used++
            onEvent(NmeaEvent.Quality(1, used, null))
        }
    }

    @SuppressLint("MissingPermission")
    override fun connect() {
        if (active) return
        if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
            onStatus("Phone GPS is off; enable Location")
            return
        }
        active = true
        onStatus("Phone GPS connected; waiting for fixes")
        locationManager.requestLocationUpdates(
            LocationManager.GPS_PROVIDER, 0L, 0f, listener, Looper.getMainLooper())
        @Suppress("DEPRECATION")
        locationManager.registerGnssStatusCallback(gnss)
    }

    override fun disconnect() {
        if (!active) return
        active = false
        locationManager.removeUpdates(listener)
        @Suppress("DEPRECATION")
        locationManager.unregisterGnssStatusCallback(gnss)
    }

    private fun toFix(location: Location): GpsFix {
        val date = Date(location.time)
        val received = location.elapsedRealtimeNanos.takeIf { it != 0L }
            ?: SystemClock.elapsedRealtimeNanos()
        return GpsFix(
            location.latitude,
            location.longitude,
            if (location.hasSpeed()) location.speed * 3.6 else null,
            utcTime.format(date),
            received,
            if (location.hasBearing()) location.bearing.toDouble() else null,
            if (location.hasAltitude()) location.altitude else null,
            utcDate.format(date)
        )
    }
}
