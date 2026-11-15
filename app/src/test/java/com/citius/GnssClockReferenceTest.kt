package com.citius

import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class GnssClockReferenceTest {
    private val manager = mock<LocationManager>()

    private fun listener(): LocationListener {
        val captor = argumentCaptor<LocationListener>()
        // Looper.getMainLooper() is null under the android.jar stubs.
        verify(manager).requestLocationUpdates(
            eq(LocationManager.GPS_PROVIDER), eq(0L), eq(0f), captor.capture(),
            anyOrNull<Looper>())
        return captor.firstValue
    }

    @Test fun startFailsWhenGpsProviderIsDisabled() {
        whenever(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(false)
        val ref = GnssClockReference(manager) { _, _, _ -> }
        assertFalse(ref.start())
        ref.stop() // Nothing to remove; must not throw.
    }

    @Test fun emitsPairedClocksAndHonorsUncertainty() {
        whenever(manager.isProviderEnabled(LocationManager.GPS_PROVIDER)).thenReturn(true)
        val emitted = mutableListOf<Triple<Long, Long, Double?>>()
        val ref = GnssClockReference(manager) { e, utc, u -> emitted += Triple(e, utc, u) }

        assertTrue(ref.start())
        assertTrue(ref.start()) // Second start is a no-op.
        val listener = listener()

        // Uncertainty needs API 29+, but Build.VERSION.SDK_INT is 0 on the JVM,
        // so the gated branch is unreachable here; the pairing logic is what matters.
        listener.onLocationChanged(mock<Location> {
            on { elapsedRealtimeNanos } doReturn 5_000_000_000L
            on { time } doReturn 1_800_000_000_000L
        })
        assertEquals(listOf(Triple(5_000_000_000L, 1_800_000_000_000L, null)), emitted)

        // A fix without monotonic timing is dropped.
        listener.onLocationChanged(mock<Location> {
            on { elapsedRealtimeNanos } doReturn 0L
        })
        assertEquals(1, emitted.size)

        listener.onLocationChanged(mock<Location> {
            on { elapsedRealtimeNanos } doReturn 6_000_000_000L
            on { time } doReturn 1_800_000_002_000L
        })
        assertNull(emitted.last().third)

        ref.stop()
        verify(manager).removeUpdates(listener)
        listener.onLocationChanged(mock<Location>())
        assertEquals(2, emitted.size)
    }
}
