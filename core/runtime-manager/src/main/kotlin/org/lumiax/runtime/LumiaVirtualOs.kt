package org.lumiax.runtime

/**
 * Unified guest operating-system service contract shared across Silverlight,
 * WinRT, and Native ARM runtimes.
 *
 * Instead of each runtime implementing isolated storage, network, hardware,
 * settings, and notification stubs, every runtime consumes this virtual
 * Windows Phone OS facade backed by a single Android host environment.
 */
interface VirtualStorageService {
    fun appDataRoot(appId: String): String
    fun exists(path: String): Boolean
    fun readBytes(path: String): ByteArray?
    fun writeBytes(path: String, data: ByteArray)
    fun delete(path: String): Boolean
}

interface VirtualNetworkService {
    val isConnected: Boolean
    val networkType: String
    fun canAccessNetwork(capabilities: Set<String>): Boolean
}

interface VirtualHardwareService {
    val deviceManufacturer: String
    val deviceModel: String
    val osVersion: String
    val batteryLevelPercent: Int
    fun readSensor(sensorName: String): Map<String, Double>
}

interface VirtualSettingsService {
    fun getSetting(key: String): String?
    fun putSetting(key: String, value: String)
    fun readRegistry(hive: String, subKey: String, valueName: String): String?
    fun writeRegistry(hive: String, subKey: String, valueName: String, value: String)
}

interface VirtualNotificationService {
    fun postToast(appId: String, title: String, body: String)
    fun updatePrimaryTile(appId: String, title: String, count: Int)
}

/**
 * Top-level unified Windows Phone virtual OS facade passed to runtimes.
 */
interface LumiaVirtualOs {
    val storage: VirtualStorageService
    val network: VirtualNetworkService
    val hardware: VirtualHardwareService
    val settings: VirtualSettingsService
    val notifications: VirtualNotificationService
    val interopBridge: NativeInteropBridge
    val diagnostics: CompatibilityDiagnosticsCollector
}

/**
 * In-memory default implementation of [LumiaVirtualOs] suitable for headless
 * tests, the Compatibility Lab sandbox, and runtime bootstrapping.
 */
class DefaultLumiaVirtualOs(
    override val diagnostics: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
    override val interopBridge: NativeInteropBridge = NativeInteropBridge(diagnostics),
) : LumiaVirtualOs {

    private val files = LinkedHashMap<String, ByteArray>()
    private val settingsMap = LinkedHashMap<String, String>()
    private val registryMap = LinkedHashMap<String, String>()
    private val toasts = ArrayList<Triple<String, String, String>>()
    private val tiles = LinkedHashMap<String, Pair<String, Int>>()

    override val storage: VirtualStorageService = object : VirtualStorageService {
        override fun appDataRoot(appId: String): String = "/appdata/$appId"
        override fun exists(path: String): Boolean = synchronized(files) { files.containsKey(path) }
        override fun readBytes(path: String): ByteArray? = synchronized(files) { files[path]?.copyOf() }
        override fun writeBytes(path: String, data: ByteArray) {
            synchronized(files) { files[path] = data.copyOf() }
        }
        override fun delete(path: String): Boolean = synchronized(files) { files.remove(path) != null }
    }

    override val network: VirtualNetworkService = object : VirtualNetworkService {
        override val isConnected: Boolean = true
        override val networkType: String = "WiFi"
        override fun canAccessNetwork(capabilities: Set<String>): Boolean =
            capabilities.any {
                it.equals("ID_CAP_NETWORKING", ignoreCase = true) ||
                    it.equals("internetClient", ignoreCase = true) ||
                    it.equals("internetClientServer", ignoreCase = true)
            }
    }

    override val hardware: VirtualHardwareService = object : VirtualHardwareService {
        override val deviceManufacturer: String = "Nokia"
        override val deviceModel: String = "Lumia 930 (Virtual)"
        override val osVersion: String = "8.10.14219.341"
        override val batteryLevelPercent: Int = 85
        override fun readSensor(sensorName: String): Map<String, Double> = when (sensorName.lowercase()) {
            "accelerometer" -> mapOf("x" to 0.0, "y" to 0.0, "z" to -1.0)
            "gyroscope" -> mapOf("x" to 0.0, "y" to 0.0, "z" to 0.0)
            "compass" -> mapOf("heading" to 0.0)
            else -> {
                diagnostics.record(
                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "Sensor::$sensorName",
                    detail = "Requested virtual hardware sensor is not simulated",
                    severity = DiagnosticSeverity.WARNING,
                )
                emptyMap()
            }
        }
    }

    override val settings: VirtualSettingsService = object : VirtualSettingsService {
        override fun getSetting(key: String): String? = synchronized(settingsMap) { settingsMap[key] }
        override fun putSetting(key: String, value: String) {
            synchronized(settingsMap) { settingsMap[key] = value }
        }
        override fun readRegistry(hive: String, subKey: String, valueName: String): String? =
            synchronized(registryMap) { registryMap["${hive.uppercase()}\\$subKey\\$valueName"] }
        override fun writeRegistry(hive: String, subKey: String, valueName: String, value: String) {
            synchronized(registryMap) { registryMap["${hive.uppercase()}\\$subKey\\$valueName"] = value }
        }
    }

    override val notifications: VirtualNotificationService = object : VirtualNotificationService {
        override fun postToast(appId: String, title: String, body: String) {
            synchronized(toasts) { toasts.add(Triple(appId, title, body)) }
        }
        override fun updatePrimaryTile(appId: String, title: String, count: Int) {
            synchronized(tiles) { tiles[appId] = title to count }
        }
    }

    fun postedToasts(): List<Triple<String, String, String>> = synchronized(toasts) { toasts.toList() }
    fun tileState(appId: String): Pair<String, Int>? = synchronized(tiles) { tiles[appId] }
}
