package com.citius

/** SDK LOCAL_TIME is Unix seconds; TIME_ZONE is seconds east of UTC. */
data class CameraClockRequest(val phoneUtcMs: Long, val utcSeconds: Long, val timeZoneSeconds: Int) {
    fun logDetail(phase: String): String =
        "phase=$phase; phone_utc_ms=$phoneUtcMs; utc_seconds=$utcSeconds; " +
            "time_zone_seconds=$timeZoneSeconds; api_resolution_ms=1000; frame_sync_verified=false"

    companion object {
        fun fromPhone(epochMs: Long, timeZoneOffsetMs: Int) = CameraClockRequest(
            epochMs, Math.floorDiv(epochMs, 1000L), timeZoneOffsetMs / 1000
        )
    }
}
