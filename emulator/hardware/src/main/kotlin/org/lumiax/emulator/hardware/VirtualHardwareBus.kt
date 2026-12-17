package org.lumiax.emulator.hardware

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets

class CapabilityDeniedException(
    val requiredCapability: String,
    message: String = "Manifest does not declare required capability: $requiredCapability",
) : SecurityException(message)

data class HttpResponseData(
    val statusCode: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    val isSuccess: Boolean get() = statusCode in 200..299
    fun bodyText(): String = String(body, StandardCharsets.UTF_8)
}

fun interface HttpTransport {
    fun execute(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResponseData
}

object UrlConnectionHttpTransport : HttpTransport {
    private const val MAX_BODY_BYTES = 4 * 1024 * 1024
    const val WP81_USER_AGENT =
        "Mozilla/5.0 (Mobile; Windows Phone 8.1; ARM; Trident/7.0; Touch; rv:11.0; IEMobile/11.0; NOKIA; Lumia 930)"

    override fun execute(method: String, url: String, headers: Map<String, String>, body: ByteArray?): HttpResponseData {
        val parsed = URI.create(url.trim())
        val scheme = parsed.scheme?.lowercase()
        require(scheme == "http" || scheme == "https") { "Unsupported URI scheme: $scheme" }
        val conn = (parsed.toURL().openConnection() as HttpURLConnection).apply {
            requestMethod = method.uppercase()
            connectTimeout = 8_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", WP81_USER_AGENT)
            for ((k, v) in headers) setRequestProperty(k, v)
        }
        return try {
            if (body != null && body.isNotEmpty()) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val payload = ByteArrayOutputStream()
            if (stream != null) {
                stream.use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (payload.size() < MAX_BODY_BYTES) {
                        val n = input.read(buf, 0, minOf(buf.size, MAX_BODY_BYTES - payload.size()))
                        if (n < 0) break
                        payload.write(buf, 0, n)
                    }
                }
            }
            val respHeaders = LinkedHashMap<String, String>()
            for ((k, values) in conn.headerFields) {
                if (k != null && !values.isNullOrEmpty()) respHeaders[k] = values.joinToString(", ")
            }
            HttpResponseData(statusCode = code, body = payload.toByteArray(), headers = respHeaders)
        } finally {
            conn.disconnect()
        }
    }
}

data class VirtualLocationReading(
    val latitude: Double = 47.6423,
    val longitude: Double = -122.1369,
    val altitudeMeters: Double = 120.0,
    val accuracyMeters: Double = 15.0,
)

data class VirtualAccelerometerReading(
    val x: Double = 0.0,
    val y: Double = -1.0,
    val z: Double = 0.0,
)

enum class MediaPlaybackState {
    STOPPED,
    PLAYING,
    PAUSED,
}

data class VirtualDeviceProfile(
    val deviceName: String = "Lumia 930",
    val manufacturer: String = "NOKIA",
    val osVersion: String = "8.10.14219.341",
    val totalMemoryBytes: Long = 2_147_483_648L,
    val appMemoryLimitBytes: Long = 398_458_880L,
)

/**
 * Phase 10 Virtual Hardware Abstraction Bus. Mediates network, GPS, sensors,
 * vibration, clipboard, media state, and device identity behind Windows Phone
 * 8.1 manifest capability checks.
 */
class VirtualHardwareBus(
    var networkEnabled: Boolean = true,
    var location: VirtualLocationReading = VirtualLocationReading(),
    var accelerometer: VirtualAccelerometerReading = VirtualAccelerometerReading(),
    val deviceProfile: VirtualDeviceProfile = VirtualDeviceProfile(),
    private val httpTransport: HttpTransport = UrlConnectionHttpTransport,
) {
    var clipboardText: String = ""
    var lastVibrationMillis: Long = 0L
        private set
    var mediaUri: String? = null
        private set
    var mediaState: MediaPlaybackState = MediaPlaybackState.STOPPED
        private set

    fun isNetworkAvailable(declaredCapabilities: Set<String>): Boolean =
        networkEnabled && hasAnyCapability(declaredCapabilities, NETWORK_CAPABILITIES)

    fun httpRequest(
        declaredCapabilities: Set<String>,
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
    ): HttpResponseData {
        requireCapability(declaredCapabilities, NETWORK_CAPABILITIES, "ID_CAP_NETWORKING")
        check(networkEnabled) { "Virtual network interface is offline" }
        return httpTransport.execute(method, url, headers, body)
    }

    fun readLocation(declaredCapabilities: Set<String>): VirtualLocationReading {
        requireCapability(declaredCapabilities, LOCATION_CAPABILITIES, "ID_CAP_LOCATION")
        return location
    }

    fun readAccelerometer(declaredCapabilities: Set<String>): VirtualAccelerometerReading {
        requireCapability(declaredCapabilities, SENSOR_CAPABILITIES, "ID_CAP_SENSORS")
        return accelerometer
    }

    fun vibrate(durationMillis: Long) {
        lastVibrationMillis = durationMillis.coerceIn(0L, 5_000L)
    }

    fun controlMedia(uri: String?, state: MediaPlaybackState) {
        if (uri != null) mediaUri = uri
        mediaState = state
    }

    private fun hasAnyCapability(declared: Set<String>, accepted: Set<String>): Boolean =
        declared.any { cap -> accepted.any { it.equals(cap, ignoreCase = true) } }

    private fun requireCapability(declared: Set<String>, accepted: Set<String>, label: String) {
        if (!hasAnyCapability(declared, accepted)) {
            throw CapabilityDeniedException(label)
        }
    }

    companion object {
        val NETWORK_CAPABILITIES = setOf(
            "ID_CAP_NETWORKING",
            "internetClient",
            "internetClientServer",
            "privateNetworkClientServer",
        )
        val LOCATION_CAPABILITIES = setOf("ID_CAP_LOCATION", "location")
        val SENSOR_CAPABILITIES = setOf("ID_CAP_SENSORS")
    }
}
