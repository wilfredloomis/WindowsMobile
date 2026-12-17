package org.lumiax.compat

import org.lumiax.packages.FrameworkType

/** Implementation state of one API area. States that can execute are added only when code backs them. */
enum class SupportStatus(val displayName: String, val canExecute: Boolean) {
    NOT_IMPLEMENTED("Not implemented", canExecute = false),
    PARTIAL("Partial (MVP subset)", canExecute = true),
}

/** One group of a framework's API surface, such as "IsolatedStorage" or "Async operations". */
data class ApiArea(
    val framework: FrameworkType,
    val name: String,
    val status: SupportStatus,
    /** Milestone that will implement the area, when one is scheduled. */
    val plannedPhase: String?,
)

/** Source of truth for which Windows Phone APIs LumiaX implements and which virtual devices capabilities need. */
interface ApiCompatibilityDatabase {
    fun areas(framework: FrameworkType): List<ApiArea>

    /** Name of the virtual device a manifest capability depends on, or null when it needs none. */
    fun deviceForCapability(capability: String): String?
}

/**
 * Version 0.1 of the database: it records the API areas of each Windows Phone
 * 8.1 application model and their milestone. Every area is not implemented;
 * entries change state only when a compatibility layer with tests exists.
 */
class DefaultApiCompatibilityDatabase : ApiCompatibilityDatabase {
    private val areas = listOf(
        ApiArea(FrameworkType.SILVERLIGHT, "Application lifecycle", SupportStatus.PARTIAL, "Phase 5"),
        ApiArea(FrameworkType.SILVERLIGHT, "XAML", SupportStatus.PARTIAL, "Phase 6"),
        ApiArea(FrameworkType.SILVERLIGHT, "Navigation", SupportStatus.PARTIAL, "Phase 5"),
        ApiArea(FrameworkType.SILVERLIGHT, "Dispatcher", SupportStatus.PARTIAL, "Phase 5"),
        ApiArea(FrameworkType.SILVERLIGHT, "IsolatedStorage", SupportStatus.PARTIAL, "Phase 5"),
        ApiArea(FrameworkType.SILVERLIGHT, "Application resources", SupportStatus.PARTIAL, "Phase 5"),
        ApiArea(FrameworkType.SILVERLIGHT, "Basic controls", SupportStatus.PARTIAL, "Phase 6"),
        ApiArea(FrameworkType.SILVERLIGHT, "Networking APIs", SupportStatus.PARTIAL, "Phase 7"),
        ApiArea(FrameworkType.SILVERLIGHT, "Windows Phone .NET API", SupportStatus.PARTIAL, "Phase 7"),
        ApiArea(FrameworkType.WINRT, "Application lifecycle", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "Storage APIs", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "XAML", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "Networking", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "Async operations", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "Device information", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.WINRT, "Notifications", SupportStatus.NOT_IMPLEMENTED, "Phase 8"),
        ApiArea(FrameworkType.XNA, "XNA game runtime", SupportStatus.NOT_IMPLEMENTED, null),
        ApiArea(FrameworkType.SILVERLIGHT_XNA, "XNA game runtime", SupportStatus.NOT_IMPLEMENTED, null),
        ApiArea(FrameworkType.NATIVE, "ARM instruction execution", SupportStatus.PARTIAL, "Phase 9"),
        ApiArea(FrameworkType.NATIVE, "Windows API translation", SupportStatus.NOT_IMPLEMENTED, "Phase 9"),
    )

    private val capabilityDevices = mapOf(
        // Windows Phone Silverlight capabilities (WMAppManifest.xml)
        "ID_CAP_NETWORKING" to "Network",
        "ID_CAP_LOCATION" to "GPS",
        "ID_CAP_SENSORS" to "Accelerometer",
        "ID_CAP_MICROPHONE" to "Audio",
        "ID_CAP_ISV_CAMERA" to "Camera",
        "ID_CAP_MEDIALIB_AUDIO" to "Storage",
        "ID_CAP_MEDIALIB_PLAYBACK" to "Storage",
        "ID_CAP_MEDIALIB_PHOTO" to "Storage",
        "ID_CAP_PUSH_NOTIFICATION" to "Network",
        // Windows Phone 8.1 WinRT capabilities (AppxManifest.xml)
        "internetClient" to "Network",
        "internetClientServer" to "Network",
        "privateNetworkClientServer" to "Network",
        "location" to "GPS",
        "webcam" to "Camera",
        "microphone" to "Audio",
        "picturesLibrary" to "Storage",
        "musicLibrary" to "Storage",
        "videosLibrary" to "Storage",
        "removableStorage" to "Storage",
    )

    override fun areas(framework: FrameworkType): List<ApiArea> = areas.filter { it.framework == framework }

    override fun deviceForCapability(capability: String): String? = capabilityDevices[capability]
}
