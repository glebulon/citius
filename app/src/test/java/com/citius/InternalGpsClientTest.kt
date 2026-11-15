package com.citius

import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class InternalGpsClientTest {
    private val manager = mock<LocationManager>()

    private fun listener(): LocationListener {
        val captor = argumentCaptor<LocationListener>()
        // Looper.getMainLooper() is null under the android.jar stubs.
        verify(manager).requestLocationUpdates(
            eq(LocationManager.GPS_PROVIDER), eq(0L), eq(0f), captor.capture(),
            anyOrNull<Looper>())
        return captor.firstValue
    }

    @Test fun reportsOffWhenGpsProviderIsDisabled() {
        whenever(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(false)
        val statuses = mutableListOf<String>()
        InternalGpsClient(manager, statuses::add) {}.connect()
        assertEquals(listOf("Phone GPS is off; enable Location"), statuses)
    }

    @Test fun locationUpdatesBecomeFixesUntilDisconnect() {
        whenever(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(true)
        val statuses = mutableListOf<String>()
        val events = mutableListOf<NmeaEvent>()
        val client = InternalGpsClient(manager, statuses::add, events::add)

        client.connect()
        client.connect() // Second call is a no-op.
        assertEquals(listOf("Phone GPS connected; waiting for fixes"), statuses)
        val listener = listener()

        listener.onLocationChanged(mock<Location> {
            on { latitude } doReturn 42.35
            on { longitude } doReturn -71.06
            on { time } doReturn 1_800_000_000_000L // 2027-01-15T08:00:00Z
            on { hasSpeed() } doReturn true
            on { speed } doReturn 20f                 // 72 km/h
            on { hasBearing() } doReturn true
            on { bearing } doReturn 90f
            on { hasAltitude() } doReturn true
            on { altitude } doReturn 15.0
            on { elapsedRealtimeNanos } doReturn 9_000_000_000L
        })
        assertEquals(1, events.size)
        val fix = (events.single() as NmeaEvent.Fix).value
        assertEquals(42.35, fix.latitude, 1e-9)
        assertEquals(-71.06, fix.longitude, 1e-9)
        assertEquals(72.0, fix.speedKmh!!, 1e-9)
        assertEquals(90.0, fix.courseDeg!!, 1e-9)
        assertEquals(15.0, fix.altitudeMeters!!, 1e-9)
        assertEquals(9_000_000_000L, fix.receivedNanos)
        assertEquals("080000.000", fix.utc)
        assertEquals("150127", fix.date)

        // Optional channels stay null rather than being fabricated.
        listener.onLocationChanged(mock<Location> {
            on { time } doReturn 1_800_000_001_000L
        })
        val sparse = (events.last() as NmeaEvent.Fix).value
        assertNull(sparse.speedKmh)
        assertNull(sparse.courseDeg)
        assertNull(sparse.altitudeMeters)

        client.disconnect()
        verify(manager).removeUpdates(listener)
        verify(manager).unregisterGnssStatusCallback(any())
        client.disconnect() // Safe to call again.
    }

    @Test fun gnssStatusReportsSatellitesUsedInFix() {
        whenever(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(true)
        val events = mutableListOf<NmeaEvent>()
        val client = InternalGpsClient(manager, {}, events::add)
        client.connect()

        val captor = argumentCaptor<GnssStatus.Callback>()
        verify(manager).registerGnssStatusCallback(captor.capture())
        captor.firstValue.onSatelliteStatusChanged(mock<GnssStatus> {
            on { satelliteCount } doReturn 7
            on { usedInFix(0) } doReturn true
            on { usedInFix(1) } doReturn true
            on { usedInFix(2) } doReturn true
            on { usedInFix(3) } doReturn true
            on { usedInFix(4) } doReturn false
            on { usedInFix(5) } doReturn false
            on { usedInFix(6) } doReturn false
        })

        val quality = events.single() as NmeaEvent.Quality
        assertEquals(1, quality.fixType)
        assertEquals(4, quality.satellites)
        assertNull(quality.hdop)
    }
}
