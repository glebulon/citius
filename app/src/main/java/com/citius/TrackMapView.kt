package com.citius

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/**
 * Offline track map: draws recorded GPS polylines colored by speed
 * (navy through cyan to gold). Not a geographic basemap —
 * a scaled XY projection of the fixes themselves.
 */
class TrackMapView(context: Context) : View(context) {
    private val cockpit = CockpitStyle(context)
    private var tracks: List<List<TelemetryPoint>> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = cockpit.muted
        textSize = 14f * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }

    fun setLaps(laps: List<TelemetryLap>) {
        tracks = laps.map { it.samples }.filter { it.size >= 2 }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (tracks.isEmpty()) {
            canvas.drawText("no GPS track", width / 2f, height / 2f, emptyPaint)
            return
        }
        var minLat = Double.MAX_VALUE; var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE; var maxLon = -Double.MAX_VALUE
        for (track in tracks) for (p in track) {
            minLat = min(minLat, p.position.latitude); maxLat = max(maxLat, p.position.latitude)
            minLon = min(minLon, p.position.longitude); maxLon = max(maxLon, p.position.longitude)
        }
        val pad = 12f * resources.displayMetrics.density
        val latSpan = max(maxLat - minLat, 1e-6)
        val midLat = (minLat + maxLat) / 2
        val lonScale = cos(Math.toRadians(midLat))
        val lonSpan = max((maxLon - minLon) * lonScale, 1e-6)
        val scale = min((width - 2 * pad) / lonSpan, (height - 2 * pad) / latSpan).toFloat()
        val xOff = pad + ((width - 2 * pad) - (lonSpan * scale)).toFloat() / 2
        val yOff = pad + ((height - 2 * pad) - (latSpan * scale)).toFloat() / 2
        fun x(lon: Double) = xOff + ((lon - minLon) * lonScale * scale).toFloat()
        fun y(lat: Double) = yOff + (latSpan - (lat - minLat)).toFloat() * scale

        paint.strokeWidth = 5f * resources.displayMetrics.density
        val low = Color.rgb(30, 58, 138)
        val mid = Color.rgb(6, 182, 212)
        val high = Color.rgb(250, 204, 21)
        for (track in tracks) {
            val vMax = track.mapNotNull { it.speedMps }.maxOrNull() ?: 1.0
            for (i in 1 until track.size) {
                val v = track[i].speedMps ?: track[i - 1].speedMps ?: continue
                val fraction = (v / vMax).coerceIn(0.0, 1.0).toFloat()
                val slow = if (fraction < .5f) low else mid
                val fast = if (fraction < .5f) mid else high
                val f = if (fraction < .5f) fraction * 2 else (fraction - .5f) * 2
                paint.color = Color.rgb(
                    (Color.red(slow) + (Color.red(fast) - Color.red(slow)) * f).toInt(),
                    (Color.green(slow) + (Color.green(fast) - Color.green(slow)) * f).toInt(),
                    (Color.blue(slow) + (Color.blue(fast) - Color.blue(slow)) * f).toInt())
                canvas.drawLine(
                    x(track[i - 1].position.longitude), y(track[i - 1].position.latitude),
                    x(track[i].position.longitude), y(track[i].position.latitude), paint)
            }
            // Start marker at the first fix.
            paint.style = Paint.Style.FILL
            paint.color = cockpit.text
            canvas.drawCircle(x(track.first().position.longitude),
                y(track.first().position.latitude), paint.strokeWidth, paint)
            paint.style = Paint.Style.STROKE
        }
    }
}
