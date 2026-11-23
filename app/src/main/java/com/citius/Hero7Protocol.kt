package com.citius

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

internal data class Hero7DateTime(
    val year: Int,
    val month: Int,
    val day: Int,
    val hour: Int,
    val minute: Int,
    val second: Int
) {
    init {
        LocalDateTime.of(year, month, day, hour, minute, second)
        require(year in 2000..2099) { "HERO7 year out of range: $year" }
    }

    fun toEpochMs(zone: ZoneId = ZoneId.systemDefault()): Long =
        ZonedDateTime.of(year, month, day, hour, minute, second, 0, zone).toInstant().toEpochMilli()

    fun toHexPercent(): String = String.format(
        Locale.US,
        "%%%02x%%%02x%%%02x%%%02x%%%02x%%%02x",
        year - 2000, month, day, hour, minute, second
    )

    companion object {
        fun fromEpochMs(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): Hero7DateTime {
            val zdt = Instant.ofEpochSecond(Math.floorDiv(epochMs, 1000L)).atZone(zone)
            return Hero7DateTime(zdt.year, zdt.monthValue, zdt.dayOfMonth, zdt.hour, zdt.minute, zdt.second)
        }

        fun parseHexPercent(raw: String): Hero7DateTime {
            val parts = raw.trim().removePrefix("%").split('%')
            require(parts.size == 6 && parts.all { it.length in 1..2 }) { "Invalid GoPro date_time: $raw" }
            val nums = parts.map { it.toInt(16) }
            return Hero7DateTime(2000 + nums[0], nums[1], nums[2], nums[3], nums[4], nums[5])
        }
    }
}

internal interface Hero7Control {
    suspend fun identify(): String
    suspend fun status(): Hero7Protocol.Status
    suspend fun selectVideo()
    suspend fun shutter(start: Boolean)
    suspend fun readLocalDateTime(): Hero7DateTime = error("GoPro clock read unavailable")
    suspend fun writeLocalDateTime(value: Hero7DateTime): Unit = error("GoPro clock write unavailable")
    fun close() {}
}

/** Legacy gpControl over the camera AP. Paths are relative to /gp/gpControl. */
internal class Hero7Protocol(private val get: suspend (String) -> String) : Hero7Control {
    data class Status(val encoding: Boolean, val busy: Boolean, val mode: Int, val subMode: Int) {
        val normalVideo get() = mode == 0 && subMode == 0
        val idle get() = !encoding && !busy
    }

    override suspend fun identify(): String {
        val info = JSONObject(get("")).getJSONObject("info")
        return hero7CameraIdentity(info.getString("model_name"), info.optString("serial_number"), info.optString("ap_mac"))
    }

    override suspend fun status(): Status {
        val data = JSONObject(get("/status")).getJSONObject("status")
        fun flag(id: String) = when (data.get(id).toString()) {
            "1" -> true
            "0" -> false
            else -> error("Invalid GoPro status $id")
        }
        return Status(flag("10"), flag("8"), data.getInt("43"), data.getInt("44"))
    }

    override suspend fun selectVideo() { get("/command/sub_mode?mode=0&sub_mode=0") }
    override suspend fun shutter(start: Boolean) { get("/command/shutter?p=" + if (start) "1" else "0") }

    override suspend fun readLocalDateTime(): Hero7DateTime {
        val data = JSONObject(get("/status")).getJSONObject("status")
        return Hero7DateTime.parseHexPercent(data.getString("40"))
    }

    override suspend fun writeLocalDateTime(value: Hero7DateTime) {
        get("/command/setup/date_time?p=${value.toHexPercent()}")
    }
}
