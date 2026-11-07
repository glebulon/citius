package com.citius

import java.util.Locale
import kotlin.math.abs

/** Camera media time and phone wall time have separate origins. Never call media time UTC. */
data class CameraClockDiagnostic(
    val before: PhoneStamp,
    val after: PhoneStamp,
    val raw: Long,
    val unit: String?,
    val offsetMs: Double?,
    val uncertaintyMs: Double?,
    val status: String,
    /** Camera clock rate vs phone, parts per million (positive = camera fast). */
    val ratePpm: Double? = null
) {
    val midpointNs get() = before.elapsedNs + (after.elapsedNs - before.elapsedNs) / 2
    val rttMs get() = (after.elapsedNs - before.elapsedNs) / 1e6
    val phoneUtcMs get() = before.epochMs + rttMs / 2
    val cameraMs get() = when (unit) { "ms" -> raw.toDouble(); "us" -> raw / 1000.0; else -> null }

    fun detail(phase: String) = listOf(
        "phase=$phase", "clock_kind=media", "camera_clock_raw=$raw", "camera_clock_unit=${unit ?: "unknown"}",
        "camera_minus_phone_ms=${offsetMs?.let { String.format(Locale.US, "%.6f", it) } ?: ""}",
        "phone_probe_utc_ms=${String.format(Locale.US, "%.3f", phoneUtcMs)}",
        "before_elapsed_ns=${before.elapsedNs}", "after_elapsed_ns=${after.elapsedNs}",
        "sync_status=$status", "clock_rate_ppm=${ratePpm?.let { String.format(Locale.US, "%.1f", it) } ?: ""}",
        "wall_clock_verified=false"
    ).joinToString("; ")

    companion object {
        fun measure(before: PhoneStamp, after: PhoneStamp, raw: Long, anchor: CameraClockDiagnostic?): CameraClockDiagnostic {
            val rtt = (after.elapsedNs - before.elapsedNs) / 1e6
            if (raw <= 0 || rtt < 0 || abs((after.epochMs - before.epochMs) - rtt) > 250)
                return CameraClockDiagnostic(before, after, raw, null, null, null, "unavailable")
            val mid = before.elapsedNs + (after.elapsedNs - before.elapsedNs) / 2
            val deltaMs = anchor?.let { (mid - it.midpointNs) / 1e6 } ?: 0.0
            val rate = if (deltaMs >= 100) (raw - anchor!!.raw) / deltaMs else null
            val unit = when {
                rate != null && rate in 0.8..1.2 -> "ms"
                rate != null && rate in 800.0..1200.0 -> "us"
                rate != null -> null // frozen, reset, or an unknown clock unit
                else -> anchor?.unit
            }
            val cameraMs = when (unit) { "ms" -> raw.toDouble(); "us" -> raw / 1000.0; else -> null }
            val ratePpm = when {
                rate == null || unit == null -> null
                unit == "ms" -> (rate - 1.0) * 1e6
                else -> (rate / 1000.0 - 1.0) * 1e6
            }
            return CameraClockDiagnostic(before, after, raw, unit,
                cameraMs?.minus(before.epochMs + rtt / 2),
                unit?.let { rtt / 2 + if (it == "ms") 0.5 else 0.0005 },
                if (unit == null) "unverified" else "measured", ratePpm)
        }
    }
}
