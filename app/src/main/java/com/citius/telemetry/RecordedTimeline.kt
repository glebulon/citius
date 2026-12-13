package com.citius.telemetry

import com.citius.TelemetryLap
import com.citius.TelemetryPoint
import kotlin.math.*

/** A distance-indexed view of recorded samples. No generated circuit or vehicle channels. */
class RecordedTimeline(val lap:TelemetryLap,val reference:TelemetryLap?) {
    val samples=lap.samples.filter { it.distanceMeters.isFinite() && it.timeSeconds.isFinite() }
        .sortedBy { it.distanceMeters }
    val distance=(samples.lastOrNull()?.distanceMeters ?: 0.0)-(samples.firstOrNull()?.distanceMeters ?: 0.0)
    val duration=((samples.lastOrNull()?.timeSeconds ?: 0.0)-(samples.firstOrNull()?.timeSeconds ?: 0.0)).coerceAtLeast(0.0)
    private val refSamples=reference?.samples?.sortedBy { it.distanceMeters }.orEmpty()
    val referenceDuration=refSamples.takeIf { it.size>1 }?.let { (it.last().timeSeconds-it.first().timeSeconds).coerceAtLeast(0.0) }
    val minLatitude=samples.minOfOrNull { it.position.latitude } ?: 0.0
    val maxLatitude=samples.maxOfOrNull { it.position.latitude } ?: 0.0
    val minLongitude=samples.minOfOrNull { it.position.longitude } ?: 0.0
    val maxLongitude=samples.maxOfOrNull { it.position.longitude } ?: 0.0

    fun progress(point:TelemetryPoint):Float = if(distance>0)
        ((point.distanceMeters-samples.first().distanceMeters)/distance).toFloat().coerceIn(0f,1f) else 0f
    fun progressAtDistance(meters:Double):Float=if(distance>0)
        ((meters-samples.first().distanceMeters)/distance).toFloat().coerceIn(0f,1f) else 0f
    fun elapsed(point:TelemetryPoint)=point.timeSeconds-(samples.firstOrNull()?.timeSeconds ?: 0.0)
    fun at(progress:Float):TelemetryPoint?=interpolate(samples,progress)
    fun referenceAt(progress:Float):TelemetryPoint?=interpolate(refSamples,progress)
    fun delta(progress:Float):Double? {
        val current=at(progress) ?: return null
        val ref=referenceAt(progress) ?: return null
        return elapsed(current)-(ref.timeSeconds-refSamples.first().timeSeconds)
    }
    fun progressAtTime(time:Double):Float {
        if(samples.size<2)return 0f
        val target=samples.first().timeSeconds+time.coerceIn(0.0,duration)
        val index=samples.indexOfFirst { it.timeSeconds>=target }
        if(index<=0)return if(index<0)1f else 0f
        val a=samples[index-1];val b=samples[index]
        val f=if(b.timeSeconds>a.timeSeconds)(target-a.timeSeconds)/(b.timeSeconds-a.timeSeconds) else 0.0
        return (progress(a)+(progress(b)-progress(a))*f).toFloat().coerceIn(0f,1f)
    }

    private fun interpolate(points:List<TelemetryPoint>,progress:Float):TelemetryPoint? {
        if(points.isEmpty())return null
        if(points.size==1)return points.first()
        val d=points.first().distanceMeters+progress.coerceIn(0f,1f)*(points.last().distanceMeters-points.first().distanceMeters)
        // Upper bound preserves the latest recorded sample through stationary plateaus.
        var lo=0;var hi=points.size
        while(lo<hi) { val mid=(lo+hi)/2;if(points[mid].distanceMeters<=d)lo=mid+1 else hi=mid }
        if(lo==0)return points.first()
        if(lo>=points.size)return points.last()
        val a=points[lo-1];val b=points[lo]
        val f=((d-a.distanceMeters)/(b.distanceMeters-a.distanceMeters)).coerceIn(0.0,1.0)
        fun mix(a:Double,b:Double)=a+(b-a)*f
        fun channel(a:Double?,b:Double?):Double?=when {
            f==0.0 -> a
            f==1.0 -> b
            a==null || b==null -> null
            else -> mix(a,b)
        }
        return a.copy(timeSeconds=mix(a.timeSeconds,b.timeSeconds),distanceMeters=d,
            position=com.citius.GeoPoint(mix(a.position.latitude,b.position.latitude),mix(a.position.longitude,b.position.longitude)),
            speedMps=channel(a.speedMps,b.speedMps),lateralG=channel(a.lateralG,b.lateralG),
            longitudinalG=channel(a.longitudinalG,b.longitudinalG),pedalPercent=channel(a.pedalPercent,b.pedalPercent),
            rpm=channel(a.rpm,b.rpm),throttlePercent=channel(a.throttlePercent,b.throttlePercent),
            obdSpeedMps=channel(a.obdSpeedMps,b.obdSpeedMps),gearRatio=channel(a.gearRatio,b.gearRatio))
    }
}
