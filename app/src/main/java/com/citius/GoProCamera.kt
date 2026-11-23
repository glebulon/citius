package com.citius

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone

internal class GoProCamera(
    private val protocolForWifi: () -> Hero7Protocol,
    private val onChanged: (CameraState) -> Unit
) : RecordingCamera {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val requests = Mutex()
    private var poll: Job? = null
    private var protocol: Hero7Control? = null
    private var bleFactory: (suspend () -> Hero7Control)? = null
    private var cancelScan: (() -> Unit)? = null
    val transport get() = if (bleFactory == null) "Wi-Fi" else "Bluetooth"
    var cameraId: String? = null
        private set
    override var timing: CameraTimingSink? = null
    var traceTiming: CameraTimingSink? = null
    var events: ((String) -> Unit)? = null
    override var state = CameraState()
        private set

    private fun publish(next: CameraState) {
        if (state == next) return
        state = next
        onChanged(next)
    }

    private fun stopScan() {
        cancelScan?.invoke()
        cancelScan = null
    }

    fun scan(
        startScan: ((List<GoProDevice>) -> Unit, (Throwable) -> Unit) -> (() -> Unit),
        onFinished: (List<GoProDevice>) -> Unit
    ) {
        check(!state.connected && !state.busy && !state.scanning) { "Camera is busy" }
        publish(CameraState(scanning = true, status = "Scanning for GoPro cameras (Bluetooth)..."))
        cancelScan = startScan({ devices ->
            cancelScan = null
            publish(CameraState(scanning = false, status = "Found ${devices.size} GoPro camera(s)"))
            onFinished(devices)
        }, { error ->
            cancelScan = null
            publish(CameraState(scanning = false, status = "GoPro scan failed: ${error.message}"))
        })
    }

    private suspend fun link(): Hero7Control {
        protocol?.let { existing ->
            if (bleFactory != null || existing === protocolForWifi()) return existing
        }
        val factory = bleFactory
        val client = if (factory == null) protocolForWifi() else factory()
        if (protocol === client) return client
        try {
            val id = client.identify()
            check(cameraId == null || id == cameraId) { "Reconnect the original HERO7 Black" }
            cameraId = id
            protocol = client
            return client
        } catch (e: Exception) {
            client.close()
            throw e
        }
    }

    fun connect(expectedId: String?, ble: (suspend () -> Hero7Control)? = null) {
        check(!state.connected && !state.busy)
        stopScan()
        cameraId = expectedId
        bleFactory = ble
        publish(CameraState(busy = true, wifi = ble == null, status = "Connecting to HERO7 over $transport"))
        poll = scope.launch {
            try {
                val (client, status) = requests.withLock {
                    val c = link()
                    c to c.status()
                }
                val initialClockStatus = if (status.idle) "Synchronizing phone time…"
                    else "Clock unchanged while camera is recording"
                val connectedState = observed(status, CameraState(connected = true, name = "GoPro HERO7 Black",
                    wifi = ble == null, clockStatus = initialClockStatus))
                events?.invoke("HERO7 $transport connected ($cameraId): ${connectedState.status}")
                publish(connectedState)
                if (status.idle) requests.withLock { syncPhoneClockLocked(client, "connect") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                forgetLink()
                events?.invoke("HERO7 $transport connection failed: ${e.message}")
                publish(CameraState(status = "GoPro connection failed: ${e.message}"))
                return@launch
            }
            while (isActive) {
                delay(1500)
                if (commandActive) continue
                requests.withLock {
                    try {
                        val status = link().status()
                        if (!commandActive) publish(observed(status, state))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        forgetLink()
                        if (!commandActive) {
                            if (!state.linkLost) events?.invoke("HERO7 $transport link lost: ${e.message}")
                            publish(state.copy(busy = false, linkLost = true, status = "Link lost: ${e.message}"))
                        }
                    }
                }
            }
        }
    }

    private fun observed(s: Hero7Protocol.Status, prior: CameraState): CameraState {
        // A fresh HTTP reply can establish a physical Stop. An ambiguous shutter
        // request still needs positive confirmation before we can issue another Start.
        val uncertain = !s.encoding && prior.captureUncertain
        return prior.copy(recording = s.encoding, busy = s.busy && !s.encoding,
            linkLost = false, captureUncertain = uncertain, status = when {
                s.encoding -> "Recording"
                s.busy -> "Camera processing"
                uncertain -> "Camera idle; Stop confirmation needed"
                else -> "Idle"
            })
    }

    private var commandActive = false
    override fun startRecording(onStarted: () -> Unit, afterAttempt: () -> Unit) =
        capture(true, onStarted, afterAttempt)
    override fun stopRecording(after: () -> Unit) = capture(false, {}, after)

    private fun capture(start: Boolean, onStarted: () -> Unit, settled: () -> Unit) {
        check(state.connected && !commandActive)
        commandActive = true
        publish(state.copy(busy = true, status = if (start) "Starting recording" else "Stopping recording"))
        scope.launch {
            var before = PhoneStamp.now()
            var after: PhoneStamp? = null
            var failure: Exception? = null
            var shutterSent = false
            try {
                requests.withLock {
                    val client = link()
                    if (start) {
                        val current = client.status()
                        check(current.idle) { "GoPro is already recording or processing" }
                        if (!current.normalVideo) {
                            client.selectVideo()
                            awaitStatus(client) { it.normalVideo && it.idle }
                        }
                        // Refresh local time before starting; a failed clock sync must not prevent recording.
                        syncPhoneClockLocked(client, "before_recording")
                    }
                    before = PhoneStamp.now()
                    shutterSent = true
                    client.shutter(start)
                    after = PhoneStamp.now()
                    awaitStatus(client) { if (start) it.encoding && it.normalVideo else it.idle }
                }
                if (start) onStarted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e
                forgetLink()
            } finally {
                if (isActive) {
                    val action = if (start) "startCapture" else "stopCapture"
                    val end = after ?: PhoneStamp.now()
                    val detail = "HERO7 $transport; shutterSent=$shutterSent; stateConfirmed=${failure == null}"
                    events?.invoke("$action ($detail)" + (failure?.let { ": ${it.message}" } ?: ""))
                    timing?.record(action, before, end, failure, detail)
                    traceTiming?.record(action, before, end, failure, detail)
                    commandActive = false
                    publish(if (failure == null) state.copy(busy = false, linkLost = false, recording = start,
                        captureUncertain = false, status = if (start) "Recording" else "Idle; stop confirmed")
                    else state.copy(busy = false, linkLost = true, captureUncertain = state.captureUncertain || shutterSent,
                        status = "GoPro command unconfirmed: ${failure.message}"))
                    settled()
                }
            }
        }
    }

    private suspend fun syncPhoneClockLocked(client: Hero7Control, phase: String): Boolean {
        val before = PhoneStamp.now()
        val zone = ZoneId.systemDefault()
        val tzOffsetMs = TimeZone.getTimeZone(zone).getOffset(before.epochMs)
        val request = CameraClockRequest.fromPhone(before.epochMs, tzOffsetMs)
        val detail = "${request.logDetail(phase)}; camera_clock_domain=local_no_tz"
        return try {
            client.writeLocalDateTime(Hero7DateTime.fromEpochMs(before.epochMs, zone))
            val after = PhoneStamp.now()
            timing?.record("setLocalTime", before, after, null, detail)
            traceTiming?.record("setLocalTime", before, after, null, detail)
            events?.invoke("setLocalTime ($detail)")
            publish(state.copy(clockStatus = "Phone time sent (1 s local API); frame sync unverified"))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val after = PhoneStamp.now()
            timing?.record("setLocalTime", before, after, e, detail)
            traceTiming?.record("setLocalTime", before, after, e, detail)
            events?.invoke("setLocalTime failed ($detail): ${e.message}")
            publish(state.copy(clockStatus = "Phone clock sync failed: ${e.message}"))
            false
        }
    }

    override fun checkClock() {
        check(state.connected && !commandActive) { "Connect the GoPro first" }
        scope.launch {
            requests.withLock {
                val before = PhoneStamp.now()
                try {
                    val zone = ZoneId.systemDefault()
                    val cameraTime = link().readLocalDateTime()
                    val after = PhoneStamp.now()
                    val rttMs = (after.elapsedNs - before.elapsedNs) / 1e6
                    val phoneMidMs = before.epochMs + rttMs / 2.0
                    val deltaSec = (cameraTime.toEpochMs(zone) - phoneMidMs) / 1000.0
                    val summary = String.format(
                        Locale.US,
                        "Camera local clock Δ = %+.2f s (1 s API, rtt %.0f ms)",
                        deltaSec, rttMs
                    )
                    events?.invoke("HERO7 clock check: $summary")
                    publish(state.copy(clockStatus = summary))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    publish(state.copy(clockStatus = "Clock check failed: ${e.message}"))
                }
            }
        }
    }

    override fun synchronizeClock() {
        check(state.connected && state.controlAvailable && !state.recording && !commandActive) {
            "Confirm the GoPro is idle before setting its clock"
        }
        scope.launch {
            requests.withLock {
                val client = link()
                val current = client.status()
                check(current.idle) { "Stop recording before setting camera time" }
                syncPhoneClockLocked(client, "diagnostic")
            }
        }
    }

    private suspend fun awaitStatus(client: Hero7Control, accept: (Hero7Protocol.Status) -> Boolean) {
        val confirmed = withTimeoutOrNull(6000) {
            do { delay(250) } while (!accept(client.status()))
            true
        }
        check(confirmed == true) { "Timed out waiting for GoPro status" }
    }

    private fun forgetLink() {
        protocol?.close()
        protocol = null
    }

    override fun disconnect() {
        check(!state.busy && !state.recording && !state.captureUncertain) { "Confirm the GoPro is idle before disconnecting" }
        stopScan()
        poll?.cancel()
        forgetLink()
        cameraId = null
        publish(CameraState(status = "Disconnected"))
    }

    fun close() {
        stopScan()
        scope.cancel()
        forgetLink()
    }
}

/** Route only camera requests through Wi-Fi, even when mobile data is the default. */
internal class Hero7Wifi(private val networks: ConnectivityManager) {
    private var network: Network? = null
    private var protocol: Hero7Protocol? = null

    private fun wifiNetwork(): Network {
        val address = InetAddress.getByAddress(byteArrayOf(10, 5, 5, 9))
        @Suppress("DEPRECATION")
        return networks.allNetworks.firstOrNull { candidate ->
            networks.getNetworkCapabilities(candidate)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                networks.getLinkProperties(candidate)?.routes.orEmpty().any {
                    !it.isDefaultRoute && it.destination.contains(address)
                }
        } ?: error("Join the HERO7 Wi-Fi in Android settings")
    }

    private fun open(wifi: Network, url: String, timeoutMs: Int = 2000): HttpURLConnection =
        (wifi.openConnection(URL(url), Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            useCaches = false
            instanceFollowRedirects = false
        }

    fun fetchText(url: String, timeoutMs: Int = 4000): String {
        val connection = open(wifiNetwork(), url, timeoutMs)
        return try {
            check(connection.responseCode in 200..299) { "GoPro HTTP ${connection.responseCode}" }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    fun pullLatestClip(destDir: java.io.File): java.io.File {
        val wifi = wifiNetwork()
        destDir.mkdirs()
        val statusJson = fetchText("http://10.5.5.9/gp/gpControl/status", 4000)
        java.io.File(destDir, "gopro-status.json").writeText(statusJson)
        val mediaJson = runCatching { fetchText("http://10.5.5.9:8080/gp/gpMediaList", 5000) }
            .getOrElse { fetchText("http://10.5.5.9/gp/gpMediaList", 5000) }
        java.io.File(destDir, "gopro-media.json").writeText(mediaJson)
        val media = org.json.JSONObject(mediaJson).getJSONArray("media")
        var folder = ""
        var name = ""
        var mod = -1L
        for (i in 0 until media.length()) {
            val dirObj = media.getJSONObject(i)
            val d = dirObj.optString("d")
            val files = dirObj.optJSONArray("fs") ?: continue
            for (j in 0 until files.length()) {
                val f = files.getJSONObject(j)
                val n = f.optString("n")
                val m = f.optLong("mod", 0L)
                if (n.endsWith(".MP4", ignoreCase = true) && m >= mod) {
                    mod = m
                    folder = d
                    name = n
                }
            }
        }
        check(name.isNotEmpty()) { "No MP4 found on GoPro SD card" }
        val target = java.io.File(destDir, name)
        val connection = runCatching {
            open(wifi, "http://10.5.5.9:8080/videos/DCIM/$folder/$name", 15_000).also {
                check(it.responseCode in 200..299) { "GoPro media HTTP ${it.responseCode}" }
            }
        }.getOrElse {
            open(wifi, "http://10.5.5.9/videos/DCIM/$folder/$name", 15_000).also {
                check(it.responseCode in 200..299) { "GoPro media HTTP ${it.responseCode}" }
            }
        }
        try {
            connection.inputStream.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
        }
        return target
    }

    fun client(): Hero7Protocol {
        val wifi = wifiNetwork()
        protocol?.takeIf { network == wifi }?.let { return it }
        val client = Hero7Protocol { path ->
            withContext(Dispatchers.IO) {
                val connection = open(wifi, "http://10.5.5.9/gp/gpControl$path", 2000)
                try {
                    check(connection.responseCode in 200..299) { "GoPro HTTP ${connection.responseCode}" }
                    connection.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    connection.disconnect()
                }
            }
        }
        network = wifi
        protocol = client
        return client
    }
}
