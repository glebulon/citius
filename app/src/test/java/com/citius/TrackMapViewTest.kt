package com.citius

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

// Robolectric is required here: TrackMapView is final and View's resources are
// unavailable under the plain android.jar stubs, so onDraw needs a real context.
@RunWith(RobolectricTestRunner::class)
class TrackMapViewTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun draw(view: View) {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 400, 300)
        view.draw(Canvas(Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)))
    }

    @Test fun drawsEmptyStateWhenThereIsNoTrack() {
        val view = TrackMapView(context)
        draw(view) // "no GPS track" placeholder; must not throw.
    }

    @Test fun drawsSpeedColoredTracksAndStartMarkers() {
        val lap = TelemetryLap("s:run-001", "Lap 1", listOf(
            TelemetryPoint(0.0, 0.0, GeoPoint(42.0, -71.0), speedMps = null),
            TelemetryPoint(0.5, 5.0, GeoPoint(42.0001, -71.0001), speedMps = 10.0),
            TelemetryPoint(1.0, 12.0, GeoPoint(42.0002, -71.00005), speedMps = 20.0),
            TelemetryPoint(1.5, 20.0, GeoPoint(42.00025, -71.0), speedMps = null)
        ))
        val other = TelemetryLap("s:run-002", "Lap 2", listOf(
            TelemetryPoint(0.0, 0.0, GeoPoint(42.0, -71.0), speedMps = 30.0),
            TelemetryPoint(0.5, 15.0, GeoPoint(42.00015, -71.00012), speedMps = 25.0)
        ))
        // Single-point tracks are dropped instead of crashing the projection.
        val degenerate = TelemetryLap("s:run-003", "Lap 3",
            listOf(TelemetryPoint(0.0, 0.0, GeoPoint(42.0, -71.0))))

        val view = TrackMapView(context)
        view.setLaps(listOf(lap, other, degenerate))
        draw(view)
    }
}
