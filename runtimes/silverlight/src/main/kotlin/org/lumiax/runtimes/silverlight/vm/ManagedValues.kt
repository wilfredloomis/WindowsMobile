package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliFieldDef
import org.lumiax.runtimes.silverlight.clr.CliMethodDef
import org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind
import org.lumiax.runtimes.silverlight.clr.CliTypeDef
import org.lumiax.runtimes.silverlight.clr.CliTypeTag
import org.lumiax.runtimes.silverlight.clr.DotNetResourceReader
import org.lumiax.runtimes.silverlight.xaml.XamlNode

class SilverlightExecutionException(
    message: String,
    val guestException: Any? = null,
) : RuntimeException(message)

/** Addressable storage slot used by CIL `ldflda`, `ldsflda`, `ldloca`, `ldarga`, and `ldelema`. */
interface ManagedSlotRef {
    val slotTypeName: String?
    fun get(): Any?
    fun set(value: Any?)
}

/** Heap object instance in the Silverlight managed runtime. */
class ManagedObject(
    val typeFullName: String,
    var visualNode: XamlNode? = null,
) {
    val fields: MutableMap<String, Any?> = LinkedHashMap()
    val hostState: MutableMap<String, Any?> = LinkedHashMap()

    override fun toString(): String =
        (hostState["stringValue"] as? String) ?: typeFullName
}

data class ManagedMethodPointer(
    val assembly: CliAssembly,
    val method: CliMethodDef,
)

data class ManagedDelegate(
    val target: Any?,
    val pointer: ManagedMethodPointer?,
    val invocationList: List<Pair<Any?, ManagedMethodPointer>> =
        if (pointer != null) listOf(target to pointer) else emptyList(),
)

/** Managed array wrapper supporting element access and `ldelema` references. */
class ManagedArray(val elementTypeName: String, size: Int, defaultElement: () -> Any? = { null }) {
    val elements: Array<Any?> = Array(size) { defaultElement() }
    val length: Int get() = elements.size
}

/** `System.Collections.IEnumerator` / `IEnumerator<T>` cursor over a managed collection. */
class ManagedEnumerator(val values: List<Any?>) {
    private var index = -1
    val current: Any? get() = values.getOrNull(index)

    fun moveNext(): Boolean {
        index++
        return index < values.size
    }

    fun reset() {
        index = -1
    }
}

/** Multi-assembly domain for an installed Windows Phone Silverlight package. */
class CliAssemblySet(
    val primary: CliAssembly?,
    val assemblies: List<CliAssembly>,
) {
    val localizedStrings: Map<String, String> by lazy {
        val merged = LinkedHashMap<String, String>()
        for (asm in assemblies) {
            for ((k, v) in asm.stringResources) {
                merged.putIfAbsent(k.lowercase(), v)
            }
        }
        merged
    }

    fun findType(fullName: String): Pair<CliAssembly, CliTypeDef>? {
        if (primary != null) {
            primary.findType(fullName)?.let { return primary to it }
        }
        for (asm in assemblies) {
            if (asm === primary) continue
            asm.findType(fullName)?.let { return asm to it }
        }
        return null
    }

    fun findMethod(
        typeFullName: String,
        methodName: String,
        paramCount: Int? = null,
    ): Pair<CliAssembly, CliMethodDef>? {
        var currentType: String? = typeFullName
        var depth = 0
        while (!currentType.isNullOrEmpty() && depth < 12) {
            val foundType = findType(currentType) ?: break
            val (asm, td) = foundType
            val method = td.methods.firstOrNull {
                it.name == methodName && (paramCount == null || it.paramCount == paramCount)
            } ?: td.methods.firstOrNull { it.name.equals(methodName, ignoreCase = true) && (paramCount == null || it.paramCount == paramCount) }
            if (method != null) return asm to method
            currentType = td.baseTypeFullName
            depth++
        }
        return null
    }

    fun collectInstanceFields(typeFullName: String): List<CliFieldDef> {
        val result = ArrayList<CliFieldDef>()
        var current: String? = typeFullName
        var depth = 0
        while (!current.isNullOrEmpty() && depth < 12) {
            val (_, td) = findType(current) ?: break
            for (field in td.fields) {
                if (!field.isStatic) result += field
            }
            current = td.baseTypeFullName
            depth++
        }
        return result
    }

    /** Looks up an embedded XAML document across loaded assemblies (supporting `/Assembly;component/Path.xaml`). */
    fun findEmbeddedXaml(rawUriOrPath: String): String? {
        val clean = rawUriOrPath.substringBefore('?').replace('\\', '/').trim()
        val compMarker = ";component/"
        val compIdx = clean.indexOf(compMarker, ignoreCase = true)
        val requestedAssembly: String?
        val relativePath: String
        fun normalizeRelPath(raw: String): String {
            val parts = ArrayDeque<String>()
            for (seg in raw.trimStart('/').split('/')) {
                when {
                    seg.isEmpty() || seg == "." -> Unit
                    seg == ".." -> if (parts.isNotEmpty()) parts.removeLast()
                    else -> parts.addLast(seg.lowercase())
                }
            }
            return parts.joinToString("/")
        }
        if (compIdx >= 0) {
            requestedAssembly = clean.substring(0, compIdx).trimStart('/')
            relativePath = normalizeRelPath(clean.substring(compIdx + compMarker.length))
        } else {
            requestedAssembly = null
            relativePath = normalizeRelPath(clean)
        }

        val candidates = if (requestedAssembly != null) {
            assemblies.filter { it.assemblyName.equals(requestedAssembly, ignoreCase = true) } +
                assemblies.filterNot { it.assemblyName.equals(requestedAssembly, ignoreCase = true) }
        } else {
            listOfNotNull(primary) + assemblies.filter { it !== primary }
        }

        for (asm in candidates) {
            val direct = asm.xamlAndComponentResources[relativePath]
                ?: asm.xamlAndComponentResources.entries.firstOrNull {
                    it.key.equals(relativePath, ignoreCase = true) ||
                        it.key.endsWith("/$relativePath", ignoreCase = true)
                }?.value
            if (direct != null) {
                return DotNetResourceReader.decodeText(direct)
            }
        }
        return null
    }

    companion object {
        fun defaultValueFor(tag: CliTypeTag): Any? = when (tag.kind) {
            CliPrimitiveKind.BOOLEAN -> 0
            CliPrimitiveKind.CHAR -> 0
            CliPrimitiveKind.INT32 -> 0
            CliPrimitiveKind.INT64 -> 0L
            CliPrimitiveKind.FLOAT32, CliPrimitiveKind.FLOAT64 -> 0.0
            CliPrimitiveKind.VALUE_TYPE -> {
                when (tag.typeName) {
                    "System.Int32", "System.UInt32", "System.Int16", "System.UInt16", "System.Byte", "System.SByte", "System.Boolean", "System.Char" -> 0
                    "System.Int64", "System.UInt64" -> 0L
                    "System.Double", "System.Single" -> 0.0
                    else -> ManagedObject(tag.typeName ?: "System.ValueType")
                }
            }
            else -> null
        }
    }
}
