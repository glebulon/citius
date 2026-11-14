package com.citius.telemetry

import com.citius.*
import org.junit.Assert.*
import org.junit.Test

class RecordedTimelineTest {
    private fun lap(id:String="lap",offset:Double=100.0,duration:Double=60.0)=TelemetryLap(id,id,(0..100).map { i ->
        TelemetryPoint(offset+i*duration/100,1000.0+i*3,GeoPoint(42.0+i*.00001,-71.0+i*.00001),
            speedMps=20.0+i*.1,pedalPercent=null)
    })

    @Test fun usesRecordedDistanceAndRelativeTime() {
        val data=RecordedTimeline(lap(),null)
        assertEquals(300.0,data.distance,1e-8)
        assertEquals(60.0,data.duration,1e-8)
        assertEquals(15.0,data.elapsed(data.at(.25f)!!),1e-8)
        assertEquals(1075.0,data.at(.25f)!!.distanceMeters,1e-8)
        assertNull(data.delta(.25f))
    }
    @Test fun missingChannelsRemainMissingBetweenSamples() {
        val source=lap().copy(samples=listOf(
            TelemetryPoint(0.0,0.0,GeoPoint(42.0,-71.0),speedMps=20.0,pedalPercent=50.0),
            TelemetryPoint(1.0,10.0,GeoPoint(42.1,-71.1))))
        val data=RecordedTimeline(source,null)
        assertNull(data.at(.5f)!!.speedMps)
        assertNull(data.at(.5f)!!.pedalPercent)
        assertNull(data.at(.5f)!!.lateralG)
        assertEquals(20.0,data.at(0f)!!.speedMps!!,1e-8)
    }
    @Test fun comparesRelativeTimeDespiteDifferentSourceEpochs() {
        val data=RecordedTimeline(lap(duration=59.0),lap("ref",offset=10000.0,duration=60.0))
        assertEquals(-.5,data.delta(.5f)!!,1e-8)
        assertEquals(-1.0,data.delta(1f)!!,1e-8)
    }
    @Test fun playbackAndDistanceScrubbingAgree() {
        val data=RecordedTimeline(lap(),null)
        listOf(0f,.12345f,.25f,.46f,.9f,1f).forEach { p ->
            assertEquals(p,data.progressAtTime(data.elapsed(data.at(p)!!)),.00001f)
        }
        assertEquals(0f,data.progressAtTime(-20.0),0f)
        assertEquals(1f,data.progressAtTime(200.0),0f)
    }
    @Test fun emptyAndStationaryRecordingsAreSafe() {
        val empty=RecordedTimeline(TelemetryLap("empty","empty",emptyList()),null)
        assertNull(empty.at(.5f));assertEquals(0f,empty.progressAtTime(1.0),0f)
        val source=lap().copy(samples=lap().samples.map {it.copy(distanceMeters=0.0)})
        val stationary=RecordedTimeline(source,null)
        assertEquals(0.0,stationary.distance,0.0)
        assertTrue(stationary.progressAtTime(5.0).isFinite())
    }
}
