package org.lumiax.shell.lumia

import org.lumiax.emulator.hardware.VirtualDeviceProfile
import org.lumiax.emulator.hardware.VirtualHardwareBus
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.LumiaVirtualOs
import org.lumiax.runtime.NativeInteropBridge
import org.lumiax.runtime.VirtualHardwareService
import org.lumiax.runtime.VirtualNetworkService
import org.lumiax.runtime.VirtualNotificationService
import org.lumiax.runtime.VirtualSettingsService
import org.lumiax.runtime.VirtualStorageService
import org.lumiax.vfs.VirtualFileSystem
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Hierarchical virtual Windows Phone registry (`HKLM`, `HKCU`) used by system
 * services and guest applications expecting registry-backed configuration.
 */
class VirtualRegistry {
    private val store = LinkedHashMap<String, MutableMap<String, Any>>()

    init {
        // Default Windows Phone 8.1 Lumia 930 keys
        setValue("HKLM\\SYSTEM\\Platform\\DeviceTargetingInfo", "PhoneManufacturer", "NOKIA")
        setValue("HKLM\\SYSTEM\\Platform\\DeviceTargetingInfo", "PhoneManufacturerModelName", "RM-1045")
        setValue("HKLM\\SYSTEM\\Platform\\DeviceTargetingInfo", "PhoneHardwareVariant", "Lumia 930")
        setValue("HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", "CurrentVersion", "8.10")
        setValue("HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", "CurrentBuild", "14219")
        setValue("HKCU\\ControlPanel\\Themes", "ThemeMode", "Dark")
        setValue("HKCU\\ControlPanel\\Themes", "AccentColor", "#FF1BA1E2")
    }

    @Synchronized
    fun setValue(keyPath: String, valueName: String, value: Any) {
        val normKey = normalizeKey(keyPath)
        store.getOrPut(normKey) { LinkedHashMap() }[valueName] = value
    }

    @Synchronized
    fun getValue(keyPath: String, valueName: String): Any? =
        store[normalizeKey(keyPath)]?.get(valueName)

    @Synchronized
    fun getString(keyPath: String, valueName: String, default: String = ""): String =
        getValue(keyPath, valueName)?.toString() ?: default

    @Synchronized
    fun deleteValue(keyPath: String, valueName: String): Boolean =
        store[normalizeKey(keyPath)]?.remove(valueName) != null

    @Synchronized
    fun listKeys(prefix: String = ""): List<String> {
        val norm = normalizeKey(prefix)
        return store.keys.filter { norm.isEmpty() || it.startsWith(norm, ignoreCase = true) }.sorted()
    }

    private fun normalizeKey(raw: String): String =
        raw.replace('/', '\\').trim('\\').uppercase()
}

data class SystemSettings(
    val locale: String = "en-US",
    val darkTheme: Boolean = true,
    val accentColorArgb: Long = 0xFF1BA1E2L,
    val screenWidthPx: Int = 1080,
    val screenHeightPx: Int = 1920,
    val timeZoneId: String = "UTC",
)

data class ShellNotification(
    val id: String,
    val appId: String,
    val title: String,
    val body: String,
    val timestampMillis: Long = System.currentTimeMillis(),
)

data class LiveTileState(
    val appId: String,
    val title: String,
    val count: Int = 0,
    val backTitle: String? = null,
    val backContent: String? = null,
)

/**
 * Unified Windows Phone 8.1 system environment implementing [LumiaVirtualOs]
 * and providing the virtual registry, system settings, device identity,
 * toast/tile notifications, hardware sensors, network configuration, and
 * sandboxed storage roots.
 */
class WindowsPhoneSystemEnvironment(
    val vfs: VirtualFileSystem? = null,
    val hardwareBus: VirtualHardwareBus = VirtualHardwareBus(),
    val registry: VirtualRegistry = VirtualRegistry(),
    var systemSettings: SystemSettings = SystemSettings(),
    override val diagnostics: CompatibilityDiagnosticsCollector = CompatibilityDiagnosticsCollector(),
    override val interopBridge: NativeInteropBridge = NativeInteropBridge(diagnostics),
) : LumiaVirtualOs {
    val deviceProfile: VirtualDeviceProfile get() = hardwareBus.deviceProfile

    private val notificationsList = CopyOnWriteArrayList<ShellNotification>()
    var onToastPosted: ((ShellNotification) -> Unit)? = null
    private val liveTiles = LinkedHashMap<String, LiveTileState>()
    private val customSettings = LinkedHashMap<String, String>()
    private val fallbackFiles = LinkedHashMap<String, ByteArray>()

    override val storage: VirtualStorageService = object : VirtualStorageService {
        override fun appDataRoot(appId: String): String = ensureAppStorageRoots(appId).localFolder
        override fun exists(path: String): Boolean =
            vfs?.exists(path) ?: synchronized(fallbackFiles) { fallbackFiles.containsKey(path) }
        override fun readBytes(path: String): ByteArray? =
            if (vfs != null) runCatching { if (vfs.exists(path)) vfs.read(path) else null }.getOrNull()
            else synchronized(fallbackFiles) { fallbackFiles[path]?.copyOf() }
        override fun writeBytes(path: String, data: ByteArray) {
            if (vfs != null) vfs.write(path, data)
            else synchronized(fallbackFiles) { fallbackFiles[path] = data.copyOf() }
        }
        override fun delete(path: String): Boolean =
            if (vfs != null) runCatching { vfs.delete(path); true }.getOrDefault(false)
            else synchronized(fallbackFiles) { fallbackFiles.remove(path) != null }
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
        override val deviceManufacturer: String get() = deviceProfile.manufacturer
        override val deviceModel: String get() = deviceProfile.deviceName
        override val osVersion: String get() = registry.getString("HKLM\\SOFTWARE\\Microsoft\\Windows NT\\CurrentVersion", "CurrentVersion", "8.10")
        override val batteryLevelPercent: Int = 85
        override fun readSensor(sensorName: String): Map<String, Double> = when (sensorName.lowercase()) {
            "accelerometer" -> mapOf("x" to 0.0, "y" to 0.0, "z" to -1.0)
            "gyroscope" -> mapOf("x" to 0.0, "y" to 0.0, "z" to 0.0)
            "compass" -> mapOf("heading" to 0.0)
            else -> {
                diagnostics.record(
                    category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
                    symbol = "Sensor::$sensorName",
                    detail = "Sensor not simulated by VirtualHardwareBus",
                    severity = DiagnosticSeverity.WARNING,
                )
                emptyMap()
            }
        }
    }

    override val settings: VirtualSettingsService = object : VirtualSettingsService {
        override fun getSetting(key: String): String? = synchronized(customSettings) {
            when (key) {
                "locale" -> this@WindowsPhoneSystemEnvironment.systemSettings.locale
                "theme" -> if (this@WindowsPhoneSystemEnvironment.systemSettings.darkTheme) "Dark" else "Light"
                "timeZone" -> this@WindowsPhoneSystemEnvironment.systemSettings.timeZoneId
                else -> customSettings[key]
            }
        }
        override fun putSetting(key: String, value: String) {
            synchronized(customSettings) { customSettings[key] = value }
        }
        override fun readRegistry(hive: String, subKey: String, valueName: String): String? =
            registry.getValue("$hive\\$subKey", valueName)?.toString()
        override fun writeRegistry(hive: String, subKey: String, valueName: String, value: String) {
            registry.setValue("$hive\\$subKey", valueName, value)
        }
    }

    override val notifications: VirtualNotificationService = object : VirtualNotificationService {
        override fun postToast(appId: String, title: String, body: String) {
            this@WindowsPhoneSystemEnvironment.postToast(appId, title, body)
        }
        override fun updatePrimaryTile(appId: String, title: String, count: Int) {
            updateLiveTile(LiveTileState(appId = appId, title = title, count = count))
        }
    }

    fun postToast(appId: String, title: String, body: String): ShellNotification {
        val item = ShellNotification(
            id = "toast-${notificationsList.size + 1}",
            appId = appId,
            title = title,
            body = body,
        )
        notificationsList.add(item)
        onToastPosted?.invoke(item)
        return item
    }

    fun recentNotifications(): List<ShellNotification> = notificationsList.toList()

    fun clearNotifications() {
        notificationsList.clear()
    }

    @Synchronized
    fun updateLiveTile(tile: LiveTileState) {
        liveTiles[tile.appId] = tile
    }

    @Synchronized
    fun getLiveTile(appId: String): LiveTileState? = liveTiles[appId]

    /** Ensures standard Windows Phone application data directories exist in VFS. */
    fun ensureAppStorageRoots(productId: String): AppStorageRoots {
        val safeId = productId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
        val base = "appdata/$safeId"
        val local = "$base/LocalState"
        val roaming = "$base/RoamingState"
        val temp = "$base/TempState"
        vfs?.apply {
            mkdirs(local)
            mkdirs(roaming)
            mkdirs(temp)
        }
        return AppStorageRoots(localFolder = local, roamingFolder = roaming, tempFolder = temp)
    }

    data class AppStorageRoots(
        val localFolder: String,
        val roamingFolder: String,
        val tempFolder: String,
    )
}
