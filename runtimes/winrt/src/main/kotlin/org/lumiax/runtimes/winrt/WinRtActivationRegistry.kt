package org.lumiax.runtimes.winrt

import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtime.LumiaVirtualOs
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Lightweight projection of WinRT `Windows.Foundation.IAsyncOperation<T>`.
 */
class WinRtAsyncOperation<T> private constructor(
    val status: Status,
    private val resultValue: T?,
    val error: Throwable? = null,
) {
    enum class Status { COMPLETED, ERROR }

    fun getResults(): T {
        if (error != null) throw error
        @Suppress("UNCHECKED_CAST")
        return resultValue as T
    }

    fun onCompleted(callback: (WinRtAsyncOperation<T>) -> Unit): WinRtAsyncOperation<T> {
        callback(this)
        return this
    }

    companion object {
        fun <T> completed(value: T): WinRtAsyncOperation<T> =
            WinRtAsyncOperation(Status.COMPLETED, value, null)

        fun <T> failed(error: Throwable): WinRtAsyncOperation<T> =
            WinRtAsyncOperation(Status.ERROR, null, error)
    }
}

/**
 * Lightweight projection object returned when activating a registered
 * Windows Phone 8.1 WinRT class.
 */
data class WinRtProjectedObject(
    val runtimeClassName: String,
    val properties: MutableMap<String, Any?> = LinkedHashMap(),
    val methods: MutableMap<String, (List<Any?>) -> Any?> = LinkedHashMap(),
) {
    fun invoke(methodName: String, args: List<Any?> = emptyList()): Any? =
        methods[methodName]?.invoke(args)
}

/**
 * Phase 8 foundation: tracks Windows Runtime (WinRT 8.1) activatable classes,
 * provides core OS-backed projections via [LumiaVirtualOs], and records
 * structured diagnostics whenever an application requests an unimplemented
 * WinRT runtime class.
 */
class WinRtActivationRegistry(
    private val virtualOs: LumiaVirtualOs = DefaultLumiaVirtualOs(),
    private val diagnostics: CompatibilityDiagnosticsCollector = virtualOs.diagnostics,
) {
    fun interface WinRtFactory {
        fun activate(className: String, args: List<Any?>): Any
    }

    private val factories = LinkedHashMap<String, WinRtFactory>()

    init {
        registerCoreWp81Projections()
    }

    fun register(className: String, factory: WinRtFactory) {
        factories[className] = factory
    }

    fun isRegistered(className: String): Boolean = factories.containsKey(className)

    fun registeredClasses(): Set<String> = factories.keys.toSet()

    fun activateOrNull(className: String, args: List<Any?> = emptyList()): Any? {
        val factory = factories[className]
        if (factory != null) {
            return factory.activate(className, args)
        }
        diagnostics.record(
            category = DiagnosticCategory.UNSUPPORTED_OS_SERVICE,
            symbol = className,
            detail = "WinRT 8.1 activatable class is not implemented yet (Phase 8)",
            severity = DiagnosticSeverity.ERROR,
        )
        return null
    }

    private fun createStorageFileProjection(fullPath: String): WinRtProjectedObject {
        val cleanPath = fullPath.replace('\\', '/')
        val fileName = cleanPath.substringAfterLast('/')
        return WinRtProjectedObject(
            runtimeClassName = "Windows.Storage.StorageFile",
            properties = linkedMapOf(
                "Path" to cleanPath,
                "Name" to fileName,
            ),
            methods = linkedMapOf(
                "ReadTextAsync" to { _ ->
                    val bytes = virtualOs.storage.readBytes(cleanPath)
                    if (bytes == null) {
                        WinRtAsyncOperation.failed<String>(IllegalStateException("File not found: $cleanPath"))
                    } else {
                        WinRtAsyncOperation.completed(String(bytes, StandardCharsets.UTF_8))
                    }
                },
                "WriteTextAsync" to { callArgs ->
                    val text = callArgs.firstOrNull()?.toString() ?: ""
                    virtualOs.storage.writeBytes(cleanPath, text.toByteArray(StandardCharsets.UTF_8))
                    WinRtAsyncOperation.completed(true)
                },
                "DeleteAsync" to { _ ->
                    WinRtAsyncOperation.completed(virtualOs.storage.delete(cleanPath))
                },
            ),
        )
    }

    private fun createStorageFolderProjection(folderPath: String): WinRtProjectedObject {
        val cleanFolder = folderPath.replace('\\', '/').trimEnd('/')
        val folderName = cleanFolder.substringAfterLast('/').ifEmpty { "/" }
        return WinRtProjectedObject(
            runtimeClassName = "Windows.Storage.StorageFolder",
            properties = linkedMapOf(
                "Path" to cleanFolder,
                "Name" to folderName,
            ),
            methods = linkedMapOf(
                "CreateFileAsync" to { callArgs ->
                    val name = callArgs.firstOrNull()?.toString()?.trimStart('/', '\\')
                        ?: return@to WinRtAsyncOperation.failed<WinRtProjectedObject>(IllegalArgumentException("Missing file name"))
                    val fullPath = "$cleanFolder/$name"
                    if (!virtualOs.storage.exists(fullPath)) {
                        virtualOs.storage.writeBytes(fullPath, ByteArray(0))
                    }
                    WinRtAsyncOperation.completed(createStorageFileProjection(fullPath))
                },
                "GetFileAsync" to { callArgs ->
                    val name = callArgs.firstOrNull()?.toString()?.trimStart('/', '\\')
                        ?: return@to WinRtAsyncOperation.failed<WinRtProjectedObject>(IllegalArgumentException("Missing file name"))
                    val fullPath = "$cleanFolder/$name"
                    if (!virtualOs.storage.exists(fullPath)) {
                        WinRtAsyncOperation.failed<WinRtProjectedObject>(IllegalStateException("File not found: $fullPath"))
                    } else {
                        WinRtAsyncOperation.completed(createStorageFileProjection(fullPath))
                    }
                },
            ),
        )
    }

    private fun registerCoreWp81Projections() {
        register("Windows.Storage.ApplicationData") { _, args ->
            val appId = args.firstOrNull()?.toString() ?: "default"
            val rootPath = virtualOs.storage.appDataRoot(appId)
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.ApplicationData",
                properties = linkedMapOf(
                    "LocalFolder" to rootPath,
                    "Version" to 1,
                ),
                methods = linkedMapOf(
                    "GetLocalFolder" to { _ -> createStorageFolderProjection(rootPath) },
                    "GetSetting" to { callArgs -> callArgs.firstOrNull()?.toString()?.let { virtualOs.settings.getSetting(it) } },
                    "SetSetting" to { callArgs ->
                        val k = callArgs.getOrNull(0)?.toString()
                        val v = callArgs.getOrNull(1)?.toString()
                        if (k != null && v != null) virtualOs.settings.putSetting(k, v)
                        Unit
                    },
                ),
            )
        }

        register("Windows.Storage.StorageFolder") { _, args ->
            val path = args.firstOrNull()?.toString() ?: virtualOs.storage.appDataRoot("default")
            createStorageFolderProjection(path)
        }

        register("Windows.Storage.StorageFile") { _, args ->
            val path = args.firstOrNull()?.toString() ?: "${virtualOs.storage.appDataRoot("default")}/unnamed.dat"
            createStorageFileProjection(path)
        }

        register("Windows.Storage.FileIO") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.FileIO",
                methods = linkedMapOf(
                    "ReadTextAsync" to { callArgs ->
                        val file = callArgs.firstOrNull() as? WinRtProjectedObject
                        file?.invoke("ReadTextAsync")
                            ?: WinRtAsyncOperation.failed<String>(IllegalArgumentException("Expected StorageFile"))
                    },
                    "WriteTextAsync" to { callArgs ->
                        val file = callArgs.getOrNull(0) as? WinRtProjectedObject
                        val content = callArgs.getOrNull(1)?.toString() ?: ""
                        file?.invoke("WriteTextAsync", listOf(content))
                            ?: WinRtAsyncOperation.failed<Boolean>(IllegalArgumentException("Expected StorageFile"))
                    },
                ),
            )
        }

        register("Windows.Networking.Connectivity.NetworkInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.NetworkInformation",
                properties = linkedMapOf(
                    "IsConnected" to virtualOs.network.isConnected,
                    "NetworkType" to virtualOs.network.networkType,
                ),
            )
        }

        register("Windows.Security.ExchangeActiveSyncProvisioning.EasClientDeviceInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Security.ExchangeActiveSyncProvisioning.EasClientDeviceInformation",
                properties = linkedMapOf(
                    "SystemManufacturer" to virtualOs.hardware.deviceManufacturer,
                    "SystemProductName" to virtualOs.hardware.deviceModel,
                    "OperatingSystem" to "WINDOWS_PHONE",
                    "SystemFirmwareVersion" to virtualOs.hardware.osVersion,
                ),
            )
        }

        register("Windows.UI.Notifications.ToastNotificationManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.UI.Notifications.ToastNotificationManager",
                methods = linkedMapOf(
                    "Show" to { callArgs ->
                        val appId = callArgs.getOrNull(0)?.toString() ?: "winrt-app"
                        val title = callArgs.getOrNull(1)?.toString() ?: ""
                        val body = callArgs.getOrNull(2)?.toString() ?: ""
                        virtualOs.notifications.postToast(appId, title, body)
                        true
                    },
                ),
            )
        }

        register("Windows.Storage.Streams.DataWriter") { _, _ ->
            val out = ByteArrayOutputStream()
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.DataWriter",
                methods = linkedMapOf(
                    "WriteBytes" to { callArgs ->
                        val bytes = callArgs.firstOrNull() as? ByteArray ?: ByteArray(0)
                        out.write(bytes)
                        bytes.size
                    },
                    "WriteString" to { callArgs ->
                        val bytes = (callArgs.firstOrNull()?.toString() ?: "").toByteArray(StandardCharsets.UTF_8)
                        out.write(bytes)
                        bytes.size
                    },
                    "WriteInt32" to { callArgs ->
                        val v = (callArgs.firstOrNull() as? Number)?.toInt() ?: 0
                        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
                        out.write(buf)
                        4
                    },
                    "WriteUInt32" to { callArgs ->
                        val v = (callArgs.firstOrNull() as? Number)?.toLong() ?: 0L
                        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v.toInt()).array()
                        out.write(buf)
                        4
                    },
                    "UnstoredBufferLength" to { _ -> out.size() },
                    "DetachBuffer" to { _ ->
                        val result = out.toByteArray()
                        out.reset()
                        result
                    },
                ),
            )
        }

        register("Windows.Storage.Streams.DataReader") { _, args ->
            val bytes = args.firstOrNull() as? ByteArray ?: ByteArray(0)
            var pos = 0
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.DataReader",
                methods = linkedMapOf(
                    "UnconsumedBufferLength" to { _ -> (bytes.size - pos).coerceAtLeast(0) },
                    "ReadBytes" to { callArgs ->
                        val count = ((callArgs.firstOrNull() as? Number)?.toInt() ?: 0)
                            .coerceIn(0, (bytes.size - pos).coerceAtLeast(0))
                        val slice = bytes.copyOfRange(pos, pos + count)
                        pos += count
                        slice
                    },
                    "ReadString" to { callArgs ->
                        val count = ((callArgs.firstOrNull() as? Number)?.toInt() ?: 0)
                            .coerceIn(0, (bytes.size - pos).coerceAtLeast(0))
                        val str = String(bytes, pos, count, StandardCharsets.UTF_8)
                        pos += count
                        str
                    },
                    "ReadInt32" to { _ ->
                        if (pos + 4 > bytes.size) 0 else {
                            val v = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                            pos += 4
                            v
                        }
                    },
                    "ReadUInt32" to { _ ->
                        if (pos + 4 > bytes.size) 0L else {
                            val v = ByteBuffer.wrap(bytes, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                            pos += 4
                            v
                        }
                    },
                ),
            )
        }

        register("Windows.UI.Popups.MessageDialog") { _, args ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.UI.Popups.MessageDialog",
                properties = linkedMapOf(
                    "Content" to (args.getOrNull(0)?.toString() ?: ""),
                    "Title" to (args.getOrNull(1)?.toString() ?: ""),
                ),
            )
        }

        // Phase 3: Notifications (TileUpdateManager), Media, Hardware Sensors, Battery & Networking via LumiaVirtualOs
        register("Windows.UI.Notifications.TileUpdateManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.UI.Notifications.TileUpdateManager",
                methods = linkedMapOf(
                    "UpdatePrimaryTile" to { callArgs ->
                        val appId = callArgs.getOrNull(0)?.toString() ?: "winrt-app"
                        val title = callArgs.getOrNull(1)?.toString() ?: ""
                        val count = (callArgs.getOrNull(2) as? Number)?.toInt() ?: 0
                        virtualOs.notifications.updatePrimaryTile(appId, title, count)
                        true
                    },
                ),
            )
        }

        register("Windows.Devices.Sensors.Accelerometer") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Sensors.Accelerometer",
                methods = linkedMapOf(
                    "GetCurrentReading" to { _ -> virtualOs.hardware.readSensor("accelerometer") },
                ),
            )
        }

        register("Windows.Devices.Sensors.Gyrometer") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Sensors.Gyrometer",
                methods = linkedMapOf(
                    "GetCurrentReading" to { _ -> virtualOs.hardware.readSensor("gyroscope") },
                ),
            )
        }

        register("Windows.Devices.Sensors.Compass") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Sensors.Compass",
                methods = linkedMapOf(
                    "GetCurrentReading" to { _ -> virtualOs.hardware.readSensor("compass") },
                ),
            )
        }

        register("Windows.Phone.Devices.Power.Battery") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Devices.Power.Battery",
                properties = linkedMapOf(
                    "RemainingChargePercent" to virtualOs.hardware.batteryLevelPercent,
                ),
            )
        }

        register("Windows.Media.Playback.BackgroundMediaPlayer") { _, _ ->
            var currentUri = ""
            var state = "Closed"
            var volume = 1.0
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Playback.BackgroundMediaPlayer",
                methods = linkedMapOf(
                    "SetUriSource" to { callArgs ->
                        currentUri = callArgs.firstOrNull()?.toString() ?: ""
                        state = "Opened"
                        true
                    },
                    "Play" to { _ ->
                        if (currentUri.isEmpty()) false else { state = "Playing"; true }
                    },
                    "Pause" to { _ -> state = "Paused"; true },
                    "Stop" to { _ -> state = "Stopped"; true },
                    "GetCurrentState" to { _ -> state },
                    "GetSourceUri" to { _ -> currentUri },
                    "SetVolume" to { callArgs ->
                        volume = ((callArgs.firstOrNull() as? Number)?.toDouble() ?: 1.0).coerceIn(0.0, 1.0)
                        volume
                    },
                    "GetVolume" to { _ -> volume },
                ),
            )
        }

        register("Windows.Web.Http.HttpClient") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Web.Http.HttpClient",
                properties = linkedMapOf(
                    "IsConnected" to virtualOs.network.isConnected,
                    "NetworkType" to virtualOs.network.networkType,
                ),
                methods = linkedMapOf(
                    "CanAccessNetwork" to { callArgs ->
                        val caps = callArgs.mapNotNull { it?.toString() }.toSet()
                        virtualOs.network.isConnected && virtualOs.network.canAccessNetwork(caps)
                    },
                ),
            )
        }

        register("Windows.Graphics.Display.DisplayProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Graphics.Display.DisplayProperties",
                properties = linkedMapOf(
                    "LogicalDpi" to 160.0f,
                    "ResolutionScale" to 100,
                    "CurrentOrientation" to "Portrait",
                    "NativeOrientation" to "Portrait",
                    "AutoRotationPreferences" to "None",
                ),
            )
        }

        register("Windows.System.Launcher") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.System.Launcher",
                methods = linkedMapOf(
                    "LaunchUriAsync" to { callArgs ->
                        val uri = callArgs.firstOrNull()?.toString().orEmpty()
                        WinRtAsyncOperation.completed(uri.isNotBlank())
                    },
                ),
            )
        }

        register("Windows.Networking.Connectivity.NetworkCostType") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.NetworkCostType",
                properties = linkedMapOf(
                    "Unknown" to 0,
                    "Unrestricted" to 1,
                    "Fixed" to 2,
                    "Variable" to 3,
                ),
            )
        }

        register("Windows.Networking.Connectivity.ConnectionCost") { _, _ ->
            val unrestricted = virtualOs.network.networkType.equals("wifi", ignoreCase = true)
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.ConnectionCost",
                properties = linkedMapOf(
                    "NetworkCostType" to if (unrestricted) 1 else 2,
                    "Roaming" to false,
                    "OverDataLimit" to false,
                    "ApproachingDataLimit" to false,
                ),
            )
        }

        register("Windows.Networking.Connectivity.ConnectionProfile") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.ConnectionProfile",
                properties = linkedMapOf(
                    "ProfileName" to virtualOs.network.networkType,
                ),
                methods = linkedMapOf(
                    "GetNetworkConnectivityLevel" to { _ ->
                        if (virtualOs.network.isConnected) "InternetAccess" else "None"
                    },
                    "GetConnectionCost" to { _ ->
                        activateOrNull("Windows.Networking.Connectivity.ConnectionCost")
                    },
                ),
            )
        }

        register("Windows.ApplicationModel.Store.CurrentApp") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Store.CurrentApp",
                properties = linkedMapOf(
                    "AppId" to "00000000-0000-0000-0000-000000000000",
                    "LinkUri" to "",
                    "IsActive" to true,
                    "IsTrial" to false,
                ),
            )
        }

        register("Windows.System.MemoryManager") { _, _ ->
            val rt = Runtime.getRuntime()
            val used = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            val limit = rt.maxMemory().coerceAtLeast(256L * 1024L * 1024L)
            WinRtProjectedObject(
                runtimeClassName = "Windows.System.MemoryManager",
                properties = linkedMapOf(
                    "AppMemoryUsage" to used,
                    "AppMemoryUsageLimit" to limit,
                    "AppMemoryUsageLevel" to 0, // Low
                ),
            )
        }

        register("Windows.System.AppMemoryUsageLevel") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.System.AppMemoryUsageLevel",
                properties = linkedMapOf("Low" to 0, "Medium" to 1, "High" to 2, "OverLimit" to 3),
            )
        }

        register("Windows.ApplicationModel.PackageVersion") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.PackageVersion",
                properties = linkedMapOf("Major" to 1, "Minor" to 0, "Build" to 0, "Revision" to 0),
            )
        }

        register("Windows.ApplicationModel.PackageId") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.PackageId",
                properties = linkedMapOf(
                    "Name" to "LumiaX.App",
                    "FamilyName" to "LumiaX.App",
                    "FullName" to "LumiaX.App_1.0.0.0_arm",
                    "Version" to activateOrNull("Windows.ApplicationModel.PackageVersion"),
                ),
            )
        }

        register("Windows.ApplicationModel.Package") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Package",
                properties = linkedMapOf(
                    "Id" to activateOrNull("Windows.ApplicationModel.PackageId"),
                    "InstalledLocation" to createStorageFolderProjection("/"),
                ),
            )
        }

        register("Windows.Storage.KnownFolders") { _, _ ->
            val root = virtualOs.storage.appDataRoot("default").trimEnd('/')
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.KnownFolders",
                properties = linkedMapOf(
                    "DocumentsLibrary" to createStorageFolderProjection("$root/Documents"),
                    "PicturesLibrary" to createStorageFolderProjection("$root/Pictures"),
                    "MusicLibrary" to createStorageFolderProjection("$root/Music"),
                    "VideosLibrary" to createStorageFolderProjection("$root/Videos"),
                ),
            )
        }

        register("Windows.Storage.CreationCollisionOption") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.CreationCollisionOption",
                properties = linkedMapOf(
                    "GenerateUniqueName" to 0,
                    "ReplaceExisting" to 1,
                    "FailIfExists" to 2,
                    "OpenIfExists" to 3,
                ),
            )
        }

        register("Windows.Storage.StorageItemTypes") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.StorageItemTypes",
                properties = linkedMapOf("None" to 0, "File" to 1, "Folder" to 2),
            )
        }

        register("Windows.Networking.Connectivity.NetworkConnectivityLevel") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.NetworkConnectivityLevel",
                properties = linkedMapOf(
                    "None" to 0,
                    "LocalAccess" to 1,
                    "ConstrainedInternetAccess" to 2,
                    "InternetAccess" to 3,
                ),
            )
        }

        register("Windows.UI.Core.CoreWindow") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.UI.Core.CoreWindow",
                properties = linkedMapOf("Visible" to true, "BoundsWidth" to 480f, "BoundsHeight" to 800f),
            )
        }

        register("Windows.Networking.HostName") { _, args ->
            val raw = args.firstOrNull()?.toString().orEmpty()
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.HostName",
                properties = linkedMapOf(
                    "RawName" to raw,
                    "CanonicalName" to raw,
                    "DisplayName" to raw,
                ),
            )
        }

        register("Windows.Networking.Connectivity.NetworkAdapter") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Connectivity.NetworkAdapter",
                properties = linkedMapOf(
                    "NetworkAdapterId" to "00000000-0000-0000-0000-000000000001",
                    "IanaInterfaceType" to 71, // IEEE 802.11 Wi-Fi
                    "InboundMaxBitsPerSecond" to 54_000_000L,
                    "OutboundMaxBitsPerSecond" to 54_000_000L,
                ),
            )
        }

        register("Windows.Networking.Sockets.StreamSocketInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Sockets.StreamSocketInformation",
                properties = linkedMapOf(
                    "LocalAddress" to activateOrNull("Windows.Networking.HostName", listOf("127.0.0.1")),
                    "LocalPort" to "0",
                    "RemoteAddress" to activateOrNull("Windows.Networking.HostName", listOf("")),
                    "RemotePort" to "0",
                ),
            )
        }

        register("Windows.Networking.Sockets.StreamSocket") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Sockets.StreamSocket",
                properties = linkedMapOf(
                    "Information" to activateOrNull("Windows.Networking.Sockets.StreamSocketInformation"),
                ),
                methods = linkedMapOf(
                    "ConnectAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }

        register("Windows.Networking.Sockets.StreamSocketListener") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Sockets.StreamSocketListener",
                methods = linkedMapOf(
                    "BindServiceNameAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }

        register("Windows.Storage.Streams.DataReaderLoadOperation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.DataReaderLoadOperation",
                methods = linkedMapOf("GetResults" to { _ -> 0 }),
            )
        }

        register("Windows.Storage.Streams.DataWriterStoreOperation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.DataWriterStoreOperation",
                methods = linkedMapOf("GetResults" to { _ -> 0 }),
            )
        }

        register("Windows.Storage.Streams.InputStreamOptions") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.InputStreamOptions",
                properties = linkedMapOf("None" to 0, "Partial" to 1, "ReadAhead" to 2),
            )
        }

        register("Windows.Networking.Proximity.PeerInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Proximity.PeerInformation",
                properties = linkedMapOf("DisplayName" to "", "ServiceName" to ""),
            )
        }

        register("Windows.Networking.Proximity.PeerFinder") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Proximity.PeerFinder",
                properties = linkedMapOf(
                    "AllowBluetooth" to false,
                    "AllowInfrastructure" to false,
                    "AllowWiFiDirect" to false,
                    "DisplayName" to "LumiaX",
                ),
                methods = linkedMapOf(
                    "Start" to { _ -> Unit },
                    "Stop" to { _ -> Unit },
                    "FindAllPeersAsync" to { _ -> WinRtAsyncOperation.completed(emptyList<Any>()) },
                ),
            )
        }

        register("Windows.Networking.Proximity.TriggeredConnectState") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Networking.Proximity.TriggeredConnectState",
                properties = linkedMapOf(
                    "PeerFound" to 0,
                    "Listening" to 1,
                    "Connecting" to 2,
                    "Completed" to 3,
                    "Canceled" to 4,
                    "Failed" to 5,
                ),
            )
        }

        register("Windows.Phone.System.UserProfile.LockScreenRequestResult") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.System.UserProfile.LockScreenRequestResult",
                properties = linkedMapOf("Denied" to 0, "Granted" to 1),
            )
        }

        register("Windows.Phone.System.UserProfile.LockScreenManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.System.UserProfile.LockScreenManager",
                properties = linkedMapOf("IsProvidedByCurrentApplication" to false),
                methods = linkedMapOf("RequestAccessAsync" to { _ -> WinRtAsyncOperation.completed(0) }),
            )
        }

        register("Windows.Phone.System.UserProfile.LockScreen") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.System.UserProfile.LockScreen",
                methods = linkedMapOf(
                    "GetImageUri" to { _ -> "" },
                    "SetImageUri" to { _ -> Unit },
                ),
            )
        }

        register("Windows.Phone.Media.Capture.CameraSensorLocation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraSensorLocation",
                properties = linkedMapOf("Back" to 0, "Front" to 1),
            )
        }

        register("Windows.Phone.Media.Capture.FlashState") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.FlashState",
                properties = linkedMapOf("Off" to 0, "On" to 1, "Auto" to 2, "RedEyeReduction" to 3),
            )
        }

        register("Windows.Phone.Media.Capture.CameraFocusStatus") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraFocusStatus",
                properties = linkedMapOf("NotLocked" to 0, "Locked" to 1),
            )
        }

        register("Windows.Phone.Media.Capture.PhotoCaptureDevice") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.PhotoCaptureDevice",
                properties = linkedMapOf(
                    "AvailableSensorLocations" to listOf(0, 1),
                    "SensorLocation" to 0,
                    "IsFocusSupported" to true,
                    "IsFlashSupported" to true,
                    "CaptureResolution" to "1280x720",
                    "PreviewResolution" to "640x480",
                ),
                methods = linkedMapOf(
                    "OpenAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "GetAvailableCaptureResolutions" to { _ -> emptyList<Any>() },
                    "IsFocusSupported" to { _ -> true },
                    "IsFlashSupported" to { _ -> true },
                    "GetSupportedPropertyRange" to { _ ->
                        WinRtProjectedObject(
                            runtimeClassName = "Windows.Phone.Media.Capture.CameraCapturePropertyRange",
                            properties = linkedMapOf("Min" to 0, "Max" to 1000, "Step" to 1, "Default" to 0),
                        )
                    },
                    "GetProperty" to { _ -> 0 },
                    "SetProperty" to { _ -> Unit },
                    "FocusAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }

        register("Windows.Phone.Speech.VoiceCommands.VoiceCommandService") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.VoiceCommands.VoiceCommandService",
                properties = linkedMapOf("InstalledCommandSets" to emptyMap<String, Any>()),
                methods = linkedMapOf("InstallCommandSetsFromFileAsync" to { _ -> WinRtAsyncOperation.completed(Unit) }),
            )
        }

        register("Windows.Devices.Geolocation.Geocoordinate") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Geolocation.Geocoordinate",
                properties = linkedMapOf(
                    "Latitude" to 0.0,
                    "Longitude" to 0.0,
                    "Accuracy" to 100.0,
                    "Altitude" to 0.0,
                ),
            )
        }

        register("Windows.UI.ViewManagement.InputPane") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.UI.ViewManagement.InputPane",
                properties = linkedMapOf("OccludedRectHeight" to 0f),
                methods = linkedMapOf("TryShow" to { true }, "TryHide" to { true }),
            )
        }

        // --- Store & Deployment ---
        register("Windows.ApplicationModel.Store.ListingInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Store.ListingInformation",
                properties = linkedMapOf(
                    "CurrentMarket" to "en-US",
                    "Description" to "",
                    "FormattedPrice" to "$0.00",
                    "Name" to "",
                    "ProductListings" to emptyMap<String, Any>(),
                ),
            )
        }
        register("Windows.ApplicationModel.Store.LicenseInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Store.LicenseInformation",
                properties = linkedMapOf(
                    "IsActive" to true,
                    "IsTrial" to false,
                    "ProductLicenses" to emptyMap<String, Any>(),
                ),
            )
        }
        register("Windows.ApplicationModel.Store.ProductLicense") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Store.ProductLicense",
                properties = linkedMapOf("ProductId" to "", "IsActive" to true),
            )
        }
        register("Windows.ApplicationModel.Store.ProductListing") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Store.ProductListing",
                properties = linkedMapOf(
                    "ProductId" to "",
                    "Name" to "",
                    "FormattedPrice" to "$0.00",
                ),
            )
        }
        register("Windows.Phone.Management.Deployment.PackageInstallResult") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Management.Deployment.PackageInstallResult",
                properties = linkedMapOf("InstallState" to 0, "ProductId" to ""),
            )
        }
        register("Windows.Phone.Management.Deployment.InstallationManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Management.Deployment.InstallationManager",
                methods = linkedMapOf(
                    "FindPackages" to { emptyList<Any>() },
                    "FindPackagesForCurrentPublisher" to { emptyList<Any>() },
                ),
            )
        }

        // --- Speech Recognition (WP8.1) ---
        register("Windows.Phone.Speech.Recognition.SpeechRecognitionUIStatus") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechRecognitionUIStatus",
                properties = linkedMapOf("Succeeded" to 0, "Busy" to 1, "Cancelled" to 2, "Preempted" to 3, "PrivacyPolicyDeclined" to 4),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechPredefinedGrammar") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechPredefinedGrammar",
                properties = linkedMapOf("Dictation" to 0, "WebSearch" to 1),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechGrammar") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechGrammar",
                properties = linkedMapOf("Enabled" to true, "Probability" to 1),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechGrammarSet") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechGrammarSet",
                methods = linkedMapOf(
                    "AddGrammarFromPredefinedType" to { _ -> Unit },
                    "AddGrammarFromList" to { _ -> Unit },
                    "Clear" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechRecognitionResult") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechRecognitionResult",
                properties = linkedMapOf("Text" to "", "TextConfidence" to 0),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechRecognitionUIResult") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechRecognitionUIResult",
                properties = linkedMapOf("ResultStatus" to 2, "RecognitionResult" to null),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechRecognizer") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechRecognizer",
                methods = linkedMapOf(
                    "RecognizeAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "PreloadGrammarsAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Speech.Recognition.SpeechRecognizerUI") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Speech.Recognition.SpeechRecognizerUI",
                methods = linkedMapOf(
                    "RecognizeWithUIAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }

        // --- Activation ---
        register("Windows.ApplicationModel.Activation.ApplicationExecutionState") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.ApplicationModel.Activation.ApplicationExecutionState",
                properties = linkedMapOf(
                    "NotRunning" to 0,
                    "Running" to 1,
                    "Suspended" to 2,
                    "Terminated" to 3,
                    "ClosedByUser" to 4,
                ),
            )
        }

        // --- Media Capture, Devices & Properties ---
        register("Windows.Media.Capture.MediaStreamType") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Capture.MediaStreamType",
                properties = linkedMapOf("VideoPreview" to 0, "VideoRecord" to 1, "Audio" to 2, "Photo" to 3),
            )
        }
        register("Windows.Media.Capture.MediaCaptureInitializationSettings") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Capture.MediaCaptureInitializationSettings",
                properties = linkedMapOf("VideoDeviceId" to "", "AudioDeviceId" to "", "StreamingCaptureMode" to 0),
            )
        }
        register("Windows.Media.Capture.MediaCapture") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Capture.MediaCapture",
                methods = linkedMapOf(
                    "InitializeAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "StartPreviewAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "StopPreviewAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "CapturePhotoToStreamAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Media.Capture.MediaCapturePreviewSink") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.MediaCapturePreviewSink",
                methods = linkedMapOf("Dispose" to { _ -> Unit }),
            )
        }
        register("Windows.Media.MediaProperties.VideoEncodingProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.MediaProperties.VideoEncodingProperties",
                properties = linkedMapOf("Width" to 1280, "Height" to 720, "Subtype" to "NV12"),
            )
        }
        register("Windows.Media.MediaProperties.MediaEncodingProfile") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.MediaProperties.MediaEncodingProfile",
                methods = linkedMapOf(
                    "CreateMp4" to { _ -> WinRtProjectedObject("Windows.Media.MediaProperties.MediaEncodingProfile") },
                    "CreateJpeg" to { _ -> WinRtProjectedObject("Windows.Media.MediaProperties.MediaEncodingProfile") },
                ),
            )
        }
        register("Windows.Media.Devices.FocusMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.FocusMode",
                properties = linkedMapOf("Auto" to 0, "Single" to 1, "Continuous" to 2, "Manual" to 3),
            )
        }
        register("Windows.Media.Devices.AutoFocusRange") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.AutoFocusRange",
                properties = linkedMapOf("FullRange" to 0, "Macro" to 1, "Normal" to 2),
            )
        }
        register("Windows.Media.Devices.ManualFocusDistance") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.ManualFocusDistance",
                properties = linkedMapOf("Infinity" to 0, "Hyperfocal" to 1, "Nearest" to 2),
            )
        }
        register("Windows.Media.Devices.CaptureUse") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.CaptureUse",
                properties = linkedMapOf("None" to 0, "Photo" to 1, "Video" to 2),
            )
        }
        register("Windows.Media.Devices.FocusSettings") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.FocusSettings",
                properties = linkedMapOf("Mode" to 0, "AutoFocusRange" to 0, "DisableDriverFallback" to false),
            )
        }
        register("Windows.Media.Devices.FocusControl") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.FocusControl",
                properties = linkedMapOf("Supported" to false),
                methods = linkedMapOf(
                    "Configure" to { _ -> Unit },
                    "FocusAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                ),
            )
        }
        register("Windows.Media.Devices.FlashControl") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.FlashControl",
                properties = linkedMapOf("Supported" to false, "Enabled" to false, "Auto" to false),
            )
        }
        register("Windows.Media.Devices.VideoDeviceController") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Media.Devices.VideoDeviceController",
                properties = linkedMapOf("PrimaryUse" to 0),
                methods = linkedMapOf("GetAvailableMediaStreamProperties" to { emptyList<Any>() }),
            )
        }

        // --- Device Enumeration ---
        register("Windows.Devices.Enumeration.Panel") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Enumeration.Panel",
                properties = linkedMapOf("Unknown" to 0, "Front" to 1, "Back" to 2, "Top" to 3, "Bottom" to 4, "Left" to 5, "Right" to 6),
            )
        }
        register("Windows.Devices.Enumeration.DeviceClass") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Enumeration.DeviceClass",
                properties = linkedMapOf("All" to 0, "AudioCapture" to 1, "AudioRender" to 2, "PortableStorageDevice" to 3, "VideoCapture" to 4),
            )
        }
        register("Windows.Devices.Enumeration.EnclosureLocation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Enumeration.EnclosureLocation",
                properties = linkedMapOf("InDock" to false, "InLid" to false, "Panel" to 2),
            )
        }
        register("Windows.Devices.Enumeration.DeviceInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Enumeration.DeviceInformation",
                properties = linkedMapOf("Id" to "default-device", "Name" to "Default Device", "IsEnabled" to true),
                methods = linkedMapOf("FindAllAsync" to { _ -> WinRtAsyncOperation.completed(emptyList<Any>()) }),
            )
        }
        register("Windows.Devices.Enumeration.DeviceInformationCollection") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Enumeration.DeviceInformationCollection",
                properties = linkedMapOf("Size" to 0),
            )
        }

        // --- Storage Pickers & File Properties ---
        register("Windows.Storage.Pickers.PickerLocationId") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Pickers.PickerLocationId",
                properties = linkedMapOf("DocumentsLibrary" to 0, "ComputerFolder" to 1, "Desktop" to 2, "Downloads" to 3, "PicturesLibrary" to 6),
            )
        }
        register("Windows.Storage.Pickers.FileOpenPicker") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Pickers.FileOpenPicker",
                properties = linkedMapOf("SuggestedStartLocation" to 0, "FileTypeFilter" to mutableListOf<String>()),
                methods = linkedMapOf(
                    "PickSingleFileAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "PickSingleFileAndContinue" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Storage.Pickers.FileSavePicker") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Pickers.FileSavePicker",
                properties = linkedMapOf("SuggestedStartLocation" to 0, "SuggestedFileName" to ""),
                methods = linkedMapOf(
                    "PickSaveFileAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "PickSaveFileAndContinue" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Storage.FileProperties.BasicProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.FileProperties.BasicProperties",
                properties = linkedMapOf("Size" to 0L),
            )
        }
        register("Windows.Storage.StorageStreamTransaction") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.StorageStreamTransaction",
                methods = linkedMapOf(
                    "CommitAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }

        // --- Camera capture pipeline (Nokia PureView / Lumia Camera) ---
        register("Windows.Phone.Media.Capture.AudioVideoCaptureDevice") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.AudioVideoCaptureDevice",
                properties = linkedMapOf(
                    "AvailableSensorLocations" to listOf(0, 1),
                    "SensorLocation" to 0,
                    "CaptureSceneMode" to 0,
                    "DesiredPreviewSize" to "640x480",
                    "DesiredCaptureSize" to "1280x720",
                ),
                methods = linkedMapOf(
                    "OpenAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "GetAvailableCaptureResolutions" to { _ -> emptyList<Any>() },
                    "GetProperty" to { _ -> 0 },
                    "SetProperty" to { _ -> Unit },
                    "FocusAsync" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Media.Capture.CameraCaptureFrame") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraCaptureFrame",
                properties = linkedMapOf(
                    "Width" to 0,
                    "Height" to 0,
                    "Pitch" to 0,
                    "Format" to 0,
                    "SequenceNumber" to 0,
                    "Timestamp" to 0L,
                ),
                methods = linkedMapOf("Dispose" to { _ -> Unit }),
            )
        }
        register("Windows.Phone.Media.Capture.CameraCaptureSequence") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraCaptureSequence",
                properties = linkedMapOf("Frames" to emptyList<Any>(), "FrameCount" to 0),
                methods = linkedMapOf(
                    "StartCapture" to { _ -> WinRtAsyncOperation.completed(Unit) },
                    "StopCapture" to { _ -> Unit },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Media.Capture.CameraCapturePropertyRange") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraCapturePropertyRange",
                properties = linkedMapOf("Min" to 0, "Max" to 0, "Step" to 0, "Default" to 0),
            )
        }
        register("Windows.Phone.Media.Capture.KnownCameraGeneralProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.KnownCameraGeneralProperties",
                properties = linkedMapOf(
                    "AutoFocusRange" to "AutoFocusRange",
                    "ExposureCompensation" to "ExposureCompensation",
                    "ExposureTime" to "ExposureTime",
                    "FlashMode" to "FlashMode",
                    "FocusMode" to "FocusMode",
                    "Iso" to "Iso",
                    "ManualFocusDistance" to "ManualFocusDistance",
                    "WhiteBalance" to "WhiteBalance",
                ),
            )
        }
        register("Windows.Phone.Media.Capture.KnownCameraPhotoProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.KnownCameraPhotoProperties",
                properties = linkedMapOf(
                    "SceneMode" to "SceneMode",
                    "WhiteBalance" to "WhiteBalance",
                    "FlashMode" to "FlashMode",
                    "Iso" to "Iso",
                    "ExposureTime" to "ExposureTime",
                    "ExposureCompensation" to "ExposureCompensation",
                    "FocusMode" to "FocusMode",
                    "ManualFocusDistance" to "ManualFocusDistance",
                    "FocusIlluminationMode" to "FocusIlluminationMode",
                ),
            )
        }
        register("Windows.Phone.Media.Capture.KnownCameraAudioVideoProperties") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.KnownCameraAudioVideoProperties",
                properties = linkedMapOf(
                    "VideoTorchMode" to "VideoTorchMode",
                    "H264EncoderProfile" to "H264EncoderProfile",
                    "AudioEncoder" to "AudioEncoder",
                    "VideoEncoder" to "VideoEncoder",
                ),
            )
        }
        register("Windows.Phone.Media.Capture.AutoFocusParameters") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.AutoFocusParameters",
                properties = linkedMapOf("AutoFocusRange" to 0, "FocusMode" to 0),
            )
        }
        register("Windows.Phone.Media.Capture.AutoFocusRange") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.AutoFocusRange",
                properties = linkedMapOf("FullRange" to 0, "Macro" to 1, "Normal" to 2),
            )
        }
        register("Windows.Phone.Media.Capture.WhiteBalancePreset") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.WhiteBalancePreset",
                properties = linkedMapOf(
                    "Auto" to 0, "Cloudy" to 1, "Daylight" to 2, "Flash" to 3,
                    "Fluorescent" to 4, "Incandescent" to 5, "Tungsten" to 6, "Candlelight" to 7,
                ),
            )
        }
        register("Windows.Phone.Media.Capture.CameraSceneMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.CameraSceneMode",
                properties = linkedMapOf(
                    "Auto" to 0, "Macro" to 1, "Portrait" to 2, "Sports" to 3, "Night" to 4,
                    "Snow" to 5, "Beach" to 6, "Sunset" to 7, "Backlight" to 8,
                    "Fireworks" to 9, "Text" to 10, "Candlelight" to 11,
                ),
            )
        }
        register("Windows.Phone.Media.Capture.FocusIlluminationMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.FocusIlluminationMode",
                properties = linkedMapOf("Off" to 0, "Auto" to 1, "On" to 2),
            )
        }
        register("Windows.Phone.Media.Capture.VideoTorchMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.VideoTorchMode",
                properties = linkedMapOf("Off" to 0, "On" to 1, "Auto" to 2),
            )
        }
        register("Windows.Phone.Media.Capture.H264EncoderProfile") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Capture.H264EncoderProfile",
                properties = linkedMapOf("Baseline" to 0, "Main" to 1, "High" to 2),
            )
        }

        // --- Audio routing (album video playback) ---
        register("Windows.Phone.Media.Devices.AudioRoutingManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Devices.AudioRoutingManager",
                properties = linkedMapOf("AvailableAudioRoutingEndpoints" to 3),
                methods = linkedMapOf(
                    "GetDefault" to { _ -> WinRtProjectedObject("Windows.Phone.Media.Devices.AudioRoutingManager") },
                    "GetAvailableAudioEndpoints" to { _ -> 3 },
                    "SetAudioEndpoint" to { _ -> Unit },
                    "SetPreferredAudioEndpoint" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Phone.Media.Devices.AvailableAudioRoutingEndpoints") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Devices.AvailableAudioRoutingEndpoints",
                properties = linkedMapOf(
                    "None" to 0, "Earpiece" to 1, "Speakerphone" to 2, "Bluetooth" to 4,
                    "WiredHeadset" to 8, "WiredHeadsetMic" to 16, "UsbAudio" to 32,
                ),
            )
        }
        register("Windows.Phone.Media.Devices.AudioRoutingEndpoint") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Media.Devices.AudioRoutingEndpoint",
                properties = linkedMapOf(
                    "Earpiece" to 1, "Speakerphone" to 2, "Bluetooth" to 4,
                    "WiredHeadset" to 8, "WiredHeadsetMic" to 16, "UsbAudio" to 32,
                ),
            )
        }

        // --- Analytics / system information ---
        register("Windows.Phone.System.Analytics.HostInformation") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.System.Analytics.HostInformation",
                properties = linkedMapOf(
                    "OperatingSystemVersion" to "8.10.14234.0",
                    "DeviceName" to "Lumia",
                    "DeviceManufacturer" to "Nokia",
                    "DeviceHardwareVersion" to "1.0",
                    "DeviceFirmwareVersion" to "1.0",
                    "DeviceHardwareRevision" to "1.0",
                    "DeviceSoftwareVersion" to "8.10.14234.0",
                    "DeviceFirmwareRevision" to "1.0",
                    "DeviceId" to "lumiax-emulated-device",
                ),
            )
        }
        register("Windows.Phone.System.SystemProtection") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.System.SystemProtection",
                properties = linkedMapOf("ScreenCaptureEnabled" to true, "IsScreenCaptureEnabled" to true),
            )
        }

        // --- Storage search / thumbnails / sharing ---
        register("Windows.Storage.Search.CommonFileQuery") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Search.CommonFileQuery",
                properties = linkedMapOf(
                    "Default" to 0, "OrderByName" to 1, "OrderByTitle" to 2, "OrderByMusicProperties" to 3,
                    "OrderBySearchRank" to 4, "OrderByDate" to 5, "OrderByArtist" to 6,
                ),
            )
        }
        register("Windows.Storage.FileProperties.StorageItemThumbnail") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.FileProperties.StorageItemThumbnail",
                properties = linkedMapOf("ContentType" to "image/jpeg", "Size" to 0L, "Type" to 0),
                methods = linkedMapOf(
                    "GetInputStreamAt" to { _ -> null },
                    "FlushAsync" to { _ -> WinRtAsyncOperation.completed(true) },
                    "Dispose" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Storage.FileProperties.ThumbnailMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.FileProperties.ThumbnailMode",
                properties = linkedMapOf(
                    "PicturesView" to 0, "VideosView" to 1, "MusicView" to 2, "DocumentsView" to 3,
                    "ListView" to 4, "SingleItem" to 5, "SongsView" to 6,
                ),
            )
        }
        register("Windows.Phone.Storage.SharedAccess.SharedStorageAccessManager") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Phone.Storage.SharedAccess.SharedStorageAccessManager",
                methods = linkedMapOf(
                    "AddFile" to { args -> args.firstOrNull()?.toString().orEmpty() },
                    "GetToken" to { args -> args.firstOrNull()?.toString().orEmpty() },
                    "RedeemTokenForFileAsync" to { _ -> WinRtAsyncOperation.completed(null) },
                    "RemoveFile" to { _ -> Unit },
                ),
            )
        }
        register("Windows.Storage.NameCollisionOption") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.NameCollisionOption",
                properties = linkedMapOf("GenerateUniqueName" to 0, "ReplaceExisting" to 1, "FailIfExists" to 2),
            )
        }
        register("Windows.Storage.Streams.Buffer") { _, args ->
            val capacity = (args.firstOrNull() as? Number)?.toInt()?.coerceAtLeast(0) ?: 0
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.Streams.Buffer",
                properties = linkedMapOf("Capacity" to capacity, "Length" to 0),
                methods = linkedMapOf("SetLength" to { _ -> Unit }),
            )
        }
        register("Windows.Storage.FileAccessMode") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Storage.FileAccessMode",
                properties = linkedMapOf("Read" to 0, "ReadWrite" to 1),
            )
        }
        register("Windows.Devices.Sensors.AccelerometerReading") { _, _ ->
            WinRtProjectedObject(
                runtimeClassName = "Windows.Devices.Sensors.AccelerometerReading",
                properties = linkedMapOf(
                    "Timestamp" to 0L,
                    "AccelerationX" to 0.0,
                    "AccelerationY" to 0.0,
                    "AccelerationZ" to 0.0,
                ),
            )
        }
    }
}
