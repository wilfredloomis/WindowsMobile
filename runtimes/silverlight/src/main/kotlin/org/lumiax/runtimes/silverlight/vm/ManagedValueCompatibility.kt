package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliTypeTag

internal fun managedFault(typeName: String): Nothing =
    throw SilverlightExecutionException(typeName, ManagedObject(typeName))

/** Immutable component count matters: 4.2 and 4.2.0 are distinct .NET Versions. */
internal data class GuestVersion(private val parts: List<Int>) {
    val major: Int get() = parts[0]
    val minor: Int get() = parts[1]
    val build: Int get() = parts.getOrElse(2) { -1 }
    val revision: Int get() = parts.getOrElse(3) { -1 }
    override fun toString(): String = parts.joinToString(".")

    companion object {
        fun create(args: List<Any?>): GuestVersion {
            if (args.isEmpty()) return GuestVersion(listOf(0, 0))
            if (args.size == 1) return parse(args[0])
            if (args.size !in 2..4 || args.any { it !is Int }) managedFault("System.ArgumentException")
            return GuestVersion(args.map { (it as Int).also { n ->
                if (n < 0) managedFault("System.ArgumentOutOfRangeException")
            } })
        }

        fun parse(input: Any?): GuestVersion {
            if (input == null) managedFault("System.ArgumentNullException")
            if (input !is String) managedFault("System.ArgumentException")
            if (input.count { it == '.' } !in 1..3) managedFault("System.ArgumentException")
            return GuestVersion(input.split('.').map {
                val value = parseSigned(it, Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                if (value < 0) managedFault("System.ArgumentOutOfRangeException")
                value
            })
        }
    }
}

private val signedInteger = Regex("[+-]?[0-9]+")
private fun parseSigned(input: String, min: Long, max: Long): Long {
    val text = input.trim()
    if (!signedInteger.matches(text)) managedFault("System.FormatException")
    val value = text.toLongOrNull() ?: managedFault("System.OverflowException")
    if (value !in min..max) managedFault("System.OverflowException")
    return value
}

internal fun versionObject(version: GuestVersion) = ManagedObject("System.Version").apply {
    setGuestVersion(version)
}

internal fun ManagedObject.setGuestVersion(version: GuestVersion) {
    hostState["version"] = version
    hostState["stringValue"] = version.toString()
}

/** CLI uses Int stack slots for 8/16/32-bit types and Long for 64-bit types. */
internal enum class GuestEnumStorage(val clrName: String, val width: Int, val signed: Boolean) {
    I1("System.SByte", 8, true), U1("System.Byte", 8, false),
    I2("System.Int16", 16, true), U2("System.UInt16", 16, false),
    I4("System.Int32", 32, true), U4("System.UInt32", 32, false),
    I8("System.Int64", 64, true), U8("System.UInt64", 64, false);

    fun stackValue(bits: Long): Number = when (this) {
        I1 -> bits.toByte().toInt()
        U1 -> bits.toInt() and 0xff
        I2 -> bits.toShort().toInt()
        U2 -> bits.toInt() and 0xffff
        I4, U4 -> bits.toInt()
        I8, U8 -> bits
    }

    fun parseNumber(text: String): Long {
        if (signed) {
            val min = if (width == 64) Long.MIN_VALUE else -(1L shl (width - 1))
            val max = if (width == 64) Long.MAX_VALUE else (1L shl (width - 1)) - 1
            return parseSigned(text, min, max)
        }
        val digits = text.removePrefix("+")
        val magnitude = if (digits.startsWith('-') && digits.drop(1).all { it == '0' }) 0uL
            else digits.toULongOrNull() ?: managedFault("System.OverflowException")
        if (width != 64 && magnitude >= (1uL shl width)) managedFault("System.OverflowException")
        return magnitude.toLong()
    }

    companion object {
        fun forType(type: org.lumiax.runtimes.silverlight.clr.CliTypeDef): GuestEnumStorage? {
            if (type.baseTypeFullName != "System.Enum") return null
            val name = type.fields.singleOrNull { !it.isStatic && it.name == "value__" }?.typeTag?.typeName
            return entries.firstOrNull { it.clrName == name }
        }
    }
}

// Exact names only. A vendor prefix is not evidence that a library belongs to the OS.
private val knownFrameworkAssemblyNames = setOf(
    "mscorlib", "system", "system.core", "system.windows", "system.net", "system.xml",
    "system.xml.linq", "system.data.linq", "system.runtime.serialization", "system.runtime.windowsruntime",
    "microsoft.phone", "microsoft.phone.interop", "windows",
)

internal data class FrameworkEnumSpec(
    val declaringAssembly: String,
    val storage: GuestEnumStorage,
    val constants: Map<String, Long>,
)

/**
 * Documented public Windows Phone Silverlight 8.1 framework enums.
 * Unmodeled or desktop-only framework enums (such as `System.ConsoleColor`) are
 * intentionally absent so `Enum.Parse` continues to report the bounded framework
 * gap instead of fabricating values.
 */
internal val knownSilverlightFrameworkEnums: Map<String, FrameworkEnumSpec> = mapOf(
    "System.Windows.FlowDirection" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("LeftToRight" to 0L, "RightToLeft" to 1L),
    ),
    "System.Windows.Visibility" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Visible" to 0L, "Collapsed" to 1L),
    ),
    "System.Windows.TextAlignment" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Center" to 0L, "Left" to 1L, "Right" to 2L, "Justify" to 3L),
    ),
    "System.Windows.Controls.Orientation" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Vertical" to 0L, "Horizontal" to 1L),
    ),
    "System.Windows.HorizontalAlignment" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Left" to 0L, "Center" to 1L, "Right" to 2L, "Stretch" to 3L),
    ),
    "System.Windows.VerticalAlignment" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Top" to 0L, "Center" to 1L, "Bottom" to 2L, "Stretch" to 3L),
    ),
    "Microsoft.Phone.Controls.SupportedPageOrientation" to FrameworkEnumSpec(
        declaringAssembly = "microsoft.phone",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Portrait" to 1L, "Landscape" to 2L, "PortraitOrLandscape" to 3L),
    ),
    "Microsoft.Phone.Controls.PageOrientation" to FrameworkEnumSpec(
        declaringAssembly = "microsoft.phone",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "None" to 0L,
            "Portrait" to 1L,
            "Landscape" to 2L,
            "PortraitUp" to 5L,
            "PortraitDown" to 9L,
            "LandscapeLeft" to 18L,
            "LandscapeRight" to 34L,
        ),
    ),
    "System.UriKind" to FrameworkEnumSpec(
        declaringAssembly = "system",
        storage = GuestEnumStorage.I4,
        constants = mapOf("RelativeOrAbsolute" to 0L, "Absolute" to 1L, "Relative" to 2L),
    ),
    "System.DayOfWeek" to FrameworkEnumSpec(
        declaringAssembly = "mscorlib",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "Sunday" to 0L,
            "Monday" to 1L,
            "Tuesday" to 2L,
            "Wednesday" to 3L,
            "Thursday" to 4L,
            "Friday" to 5L,
            "Saturday" to 6L,
        ),
    ),
    "System.StringComparison" to FrameworkEnumSpec(
        declaringAssembly = "mscorlib",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "CurrentCulture" to 0L,
            "CurrentCultureIgnoreCase" to 1L,
            "InvariantCulture" to 2L,
            "InvariantCultureIgnoreCase" to 3L,
            "Ordinal" to 4L,
            "OrdinalIgnoreCase" to 5L,
        ),
    ),
    "System.StringSplitOptions" to FrameworkEnumSpec(
        declaringAssembly = "mscorlib",
        storage = GuestEnumStorage.I4,
        constants = mapOf("None" to 0L, "RemoveEmptyEntries" to 1L),
    ),
    "System.ComponentModel.EditorBrowsableState" to FrameworkEnumSpec(
        declaringAssembly = "system",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Always" to 0L, "Never" to 1L, "Advanced" to 2L),
    ),
    "System.Windows.Navigation.NavigationMode" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("New" to 0L, "Back" to 1L, "Forward" to 2L, "Refresh" to 3L),
    ),
    "System.Windows.Input.Key" to FrameworkEnumSpec(
        declaringAssembly = "system.windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "None" to 0L,
            "Back" to 1L,
            "Tab" to 2L,
            "Enter" to 3L,
            "Shift" to 4L,
            "Ctrl" to 5L,
            "Alt" to 6L,
            "Escape" to 8L,
            "Space" to 9L,
            "Left" to 14L,
            "Up" to 15L,
            "Right" to 16L,
            "Down" to 17L,
            "Delete" to 19L,
            "Unknown" to 255L,
        ),
    ),
    "Microsoft.Phone.Tasks.TaskResult" to FrameworkEnumSpec(
        declaringAssembly = "microsoft.phone",
        storage = GuestEnumStorage.I4,
        constants = mapOf("None" to 0L, "OK" to 1L, "Cancel" to 2L),
    ),
    "System.Xml.Linq.SaveOptions" to FrameworkEnumSpec(
        declaringAssembly = "system.xml.linq",
        storage = GuestEnumStorage.I4,
        constants = mapOf("None" to 0L, "DisableFormatting" to 1L, "OmitDuplicateNamespaces" to 2L),
    ),
    "Windows.Networking.Sockets.SocketProtectionLevel" to FrameworkEnumSpec(
        declaringAssembly = "windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "PlainSocket" to 0L,
            "Ssl" to 1L,
            "SslAllowNullEncryption" to 2L,
            "BluetoothEncryptionAllowNullAuthentication" to 3L,
            "BluetoothEncryptionWithAuthentication" to 4L,
            "Ssl3AllowWeakEncryption" to 5L,
            "Tls10" to 6L,
            "Tls11" to 7L,
            "Tls12" to 8L,
        ),
    ),
    "Windows.Storage.Streams.InputStreamOptions" to FrameworkEnumSpec(
        declaringAssembly = "windows",
        storage = GuestEnumStorage.U4,
        constants = mapOf("None" to 0L, "Partial" to 1L, "ReadAhead" to 2L),
    ),
    "Windows.Devices.Geolocation.PositionAccuracy" to FrameworkEnumSpec(
        declaringAssembly = "windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf("Default" to 0L, "High" to 1L),
    ),
    "Windows.Devices.Geolocation.PositionStatus" to FrameworkEnumSpec(
        declaringAssembly = "windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "Ready" to 0L,
            "Initializing" to 1L,
            "NoData" to 2L,
            "Disabled" to 3L,
            "NotInitialized" to 4L,
            "NotAvailable" to 5L,
        ),
    ),
    "Windows.Web.Http.HttpStatusCode" to FrameworkEnumSpec(
        declaringAssembly = "windows",
        storage = GuestEnumStorage.I4,
        constants = mapOf(
            "None" to 0L,
            "Ok" to 200L,
            "Created" to 201L,
            "Accepted" to 202L,
            "NoContent" to 204L,
            "BadRequest" to 400L,
            "Unauthorized" to 401L,
            "Forbidden" to 403L,
            "NotFound" to 404L,
            "InternalServerError" to 500L,
        ),
    ),
)

internal class GuestEnumBox(
    val assembly: CliAssembly?,
    val storage: GuestEnumStorage,
    var value: Number,
    val scopeAssemblyName: String? = assembly?.assemblyName,
)

internal fun boxGuestEnum(
    assembly: CliAssembly?,
    typeName: String,
    storage: GuestEnumStorage,
    bits: Long,
    scopeAssemblyName: String? = assembly?.assemblyName,
) = ManagedObject(typeName).apply {
    hostState["guestEnum"] = GuestEnumBox(assembly, storage, storage.stackValue(bits), scopeAssemblyName)
}

internal fun parseGuestEnum(assemblies: CliAssemblySet, args: List<Any?>, signature: List<CliTypeTag>?): HostCallResult {
    val expected = listOf("System.Type", "System.String", "System.Boolean").take(args.size)
    val overload = when {
        args.size !in 2..3 || (signature != null && signature.map { it.typeName } != expected) -> "other signature"
        args.size == 2 -> "(Type, String)"
        else -> "(Type, String, Boolean)"
    }
    fun gap(reason: String) = HostCallResult(false, missingCallDetail = "Enum.Parse $overload: $reason")
    if (overload == "other signature") return gap("unsupported overload")
    val (typeValue, rawInput) = args
    if (typeValue == null || rawInput == null) managedFault("System.ArgumentNullException")
    val typeObject = (typeValue as? ManagedObject)?.takeIf { it.typeFullName == "System.Type" }
        ?: managedFault("System.ArgumentException")
    val typeName = typeObject.hostState["stringValue"] as? String ?: managedFault("System.ArgumentException")
    if (typeObject.hostState["typeTokenUnresolved"] == true) return gap("type token could not be resolved")
    val scope = (typeObject.hostState["typeAssembly"] as? CliAssembly)?.takeIf { it in assemblies.assemblies }
    // A TypeRef is assembly-scoped: when the referenced assembly is known, bind against it (CLR semantics)
    // instead of searching every loaded assembly, and say when that assembly was never loaded.
    val scopeAssemblyName = typeObject.hostState["typeScopeAssembly"] as? String
    val scopedAssemblies = when {
        scope != null -> listOf(scope)
        scopeAssemblyName != null -> assemblies.assemblies.filter { it.assemblyName.equals(scopeAssemblyName, ignoreCase = true) }
        else -> assemblies.assemblies
    }
    if (scopeAssemblyName != null && scopedAssemblies.size > 1) return gap("ambiguous enum type metadata")
    val candidates = scopedAssemblies.mapNotNull { asm ->
        asm.typesByFullName[typeName]?.let { asm to it }
    }
    if (candidates.isEmpty()) {
        val frameworkEnum = knownSilverlightFrameworkEnums[typeName]?.takeIf { spec ->
            scope == null && scopedAssemblies.isEmpty() &&
                (scopeAssemblyName == null || scopeAssemblyName.equals(spec.declaringAssembly, ignoreCase = true))
        }
        if (frameworkEnum != null) {
            val text = (rawInput as? String ?: managedFault("System.ArgumentException")).trim()
            if (text.isEmpty()) managedFault("System.ArgumentException")
            val ignoreCase = if (args.size == 2) false else when (val flag = args[2]) {
                is Boolean -> flag
                is Int -> flag != 0
                else -> managedFault("System.ArgumentException")
            }
            val number = if (signedInteger.matches(text)) frameworkEnum.storage.parseNumber(text) else {
                var value = 0L
                for (name in text.split(',')) {
                    val trimmed = name.trim()
                    val hit = frameworkEnum.constants.entries.firstOrNull { it.key.equals(trimmed, ignoreCase) }
                        ?: managedFault("System.ArgumentException")
                    value = value or hit.value
                }
                value
            }
            return HostCallResult(
                true,
                boxGuestEnum(
                    assembly = null,
                    typeName = typeName,
                    storage = frameworkEnum.storage,
                    bits = number,
                    scopeAssemblyName = scopeAssemblyName ?: frameworkEnum.declaringAssembly,
                ),
            )
        }
        val reason = when {
            scopeAssemblyName != null && scopedAssemblies.isEmpty() && scopeAssemblyName.lowercase() in knownFrameworkAssemblyNames ->
                "type references an unavailable framework assembly"
            scopeAssemblyName != null && scopedAssemblies.isEmpty() ->
                "type references an unloaded assembly"
            else -> "enum type metadata unavailable"
        }
        return gap(reason)
    }
    if (candidates.size != 1) return gap("ambiguous enum type metadata")
    val (asm, type) = candidates.single()
    if (type.baseTypeFullName != "System.Enum") managedFault("System.ArgumentException")
    val storage = GuestEnumStorage.forType(type) ?: return gap("unsupported enum backing type")
    val text = (rawInput as? String ?: managedFault("System.ArgumentException")).trim()
    if (text.isEmpty()) managedFault("System.ArgumentException")
    val ignoreCase = if (args.size == 2) false else when (val flag = args[2]) {
        is Boolean -> flag
        is Int -> flag != 0
        else -> managedFault("System.ArgumentException")
    }
    val number = if (signedInteger.matches(text)) storage.parseNumber(text) else {
        val symbols = type.fields.filter { it.isStatic && it.isLiteral }
        var value = 0L
        for (name in text.split(',')) {
            val field = symbols.firstOrNull { it.name.equals(name.trim(), ignoreCase) }
            value = value or ((field?.constantValue as? Number)?.toLong() ?: managedFault("System.ArgumentException"))
        }
        value
    }
    return HostCallResult(true, boxGuestEnum(asm, typeName, storage, number))
}

internal fun managedToInt16(args: List<Any?>, signature: List<CliTypeTag>?): HostCallResult {
    if (args.size != 1) return HostCallResult(false) // no culture/provider/number-base overloads
    val v = if (args[0] is ManagedSlotRef) (args[0] as ManagedSlotRef).get() else args[0]
    val type = signature?.singleOrNull()
    val value = when (v) {
        null -> 0L
        is Boolean -> if (v) 1L else 0L
        is Char -> v.code.toLong()
        is String -> parseSigned(v, Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong())
        is Byte, is Short, is Int, is Long -> when (type?.typeName) {
            "System.UInt32" -> (v as Number).toInt().toUInt().toLong()
            "System.UInt64" -> {
                val magnitude = (v as Number).toLong().toULong()
                if (magnitude > Short.MAX_VALUE.toULong()) managedFault("System.OverflowException")
                magnitude.toLong()
            }
            "System.Char" -> (v as Number).toInt().toChar().code.toLong()
            "System.Boolean" -> if ((v as Number).toInt() == 0) 0 else 1
            else -> (v as Number).toLong()
        }
        is Float, is Double -> {
            val rounded = kotlin.math.round((v as Number).toDouble())
            if (!rounded.isFinite() || rounded < Short.MIN_VALUE || rounded > Short.MAX_VALUE) {
                managedFault("System.OverflowException")
            }
            rounded.toLong()
        }
        is ManagedObject -> {
            val box = v.hostState["guestEnum"] as? GuestEnumBox ?: managedFault("System.InvalidCastException")
            when (box.storage) {
                GuestEnumStorage.U4 -> box.value.toInt().toUInt().toLong()
                GuestEnumStorage.U8 -> {
                    val magnitude = box.value.toLong().toULong()
                    if (magnitude > Short.MAX_VALUE.toULong()) managedFault("System.OverflowException")
                    magnitude.toLong()
                }
                else -> box.value.toLong()
            }
        }
        else -> managedFault("System.InvalidCastException")
    }
    if (value !in Short.MIN_VALUE.toLong()..Short.MAX_VALUE.toLong()) managedFault("System.OverflowException")
    return HostCallResult(true, value.toInt())
}
