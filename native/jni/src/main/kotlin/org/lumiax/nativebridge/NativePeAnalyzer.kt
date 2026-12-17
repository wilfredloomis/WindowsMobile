package org.lumiax.nativebridge

import org.lumiax.packages.binary.AssemblyReference
import org.lumiax.packages.binary.NativeBinaryAnalyzer
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine

/** Binding to liblumiax_native. */
internal object NativePe {
    init {
        System.loadLibrary("lumiax_native")
    }

    /** Returns `[status, machine type, flags]`; see the constants in [NativePeAnalyzer]. */
    external fun scan(data: ByteArray, offset: Int, length: Int): IntArray

    /** The status code the native engine returns for a fully parsed image. */
    external fun statusOk(): Int

    /** Returns `[status, detail_if_not_ok, "name|version"...]` from the CLI metadata root. */
    external fun assemblyReferences(data: ByteArray, offset: Int, length: Int): Array<String>

    /** Device W^X probe: true only if anonymous RWX memory can be allocated and executed. */
    external fun canExecuteAllocatedMemory(): Boolean
}

/**
 * Reads PE headers and CLI assembly references through the native engine. When
 * liblumiax_native cannot be loaded (for example on a non-ARM64 device)
 * [isAvailable] is false and no binary facts are reported, so callers must not
 * treat that as "no binaries".
 */
class NativePeAnalyzer : NativeBinaryAnalyzer {
    private val FLAGS_IS_DLL = 1
    private val FLAGS_MANAGED = 2
    private val FLAGS_IL_ONLY = 4
    private val FLAGS_REQUIRES_32_BIT = 8
    private val FLAGS_RESOURCE_ONLY = 16

    /** True when the native engine is loaded and returns its own status codes. */
    val isAvailable: Boolean = try {
        NativePe.statusOk() == STATUS_OK
    } catch (e: LinkageError) {
        // UnsatisfiedLinkError on the first failed load, NoClassDefFoundError on any later one.
        false
    }

    /** Probes whether the host OS permits anonymous RWX code execution (Phase 5 JIT vs interpreter probe). */
    fun canExecuteAllocatedMemory(): Boolean =
        if (isAvailable) NativePe.canExecuteAllocatedMemory() else false

    override fun analyze(bytes: ByteArray, path: String): NativeBinaryInfo? {
        if (!isAvailable || bytes.isEmpty()) return null
        val result = NativePe.scan(bytes, 0, bytes.size)
        val status = result[SLOT_STATUS]
        val flags = result[SLOT_FLAGS]
        val isManaged = flags and FLAGS_MANAGED != 0
        // A non-PE file (placeholder resource, text) is not a binary image. A managed image
        // with a clipped CLR header still counts, because it cannot be native code.
        if (!isManaged && status != STATUS_OK) return null
        val (references, metadataProblem) = if (isManaged) readReferences(bytes) else emptyList<AssemblyReference>() to null
        return NativeBinaryInfo(
            path = path,
            machine = PeMachine.fromMachineType(result[SLOT_MACHINE]),
            isManaged = isManaged,
            ilOnly = flags and FLAGS_IL_ONLY != 0,
            requires32Bit = flags and FLAGS_REQUIRES_32_BIT != 0,
            isDll = flags and FLAGS_IS_DLL != 0,
            assemblyReferences = references,
            metadataProblem = metadataProblem,
            isResourceOnly = flags and FLAGS_RESOURCE_ONLY != 0,
        )
    }

    private fun readReferences(bytes: ByteArray): Pair<List<AssemblyReference>, String?> {
        val raw = NativePe.assemblyReferences(bytes, 0, bytes.size)
        val status = raw.firstOrNull() ?: return emptyList<AssemblyReference>() to "CLI metadata returned no status"
        return when (status) {
            METADATA_OK -> {
                val parsed = raw.drop(1).mapNotNull { entry ->
                    val separator = entry.lastIndexOf('|')
                    if (separator <= 0) {
                        entry.takeIf { it.isNotBlank() }?.let { AssemblyReference(it, "") }
                    } else {
                        AssemblyReference(
                            name = entry.substring(0, separator),
                            version = entry.substring(separator + 1),
                        )
                    }
                }
                parsed to null
            }
            METADATA_NOT_MANAGED -> emptyList<AssemblyReference>() to null
            else -> {
                val detail = raw.getOrNull(1)?.takeIf { it.isNotBlank() }
                    ?: "CLI metadata could not be read ($status)"
                emptyList<AssemblyReference>() to detail
            }
        }
    }

    private companion object {
        const val SLOT_STATUS = 0
        const val SLOT_MACHINE = 1
        const val SLOT_FLAGS = 2

        /** lumiax::pe::Status::Ok */
        const val STATUS_OK = 0

        const val METADATA_OK = "Ok"
        const val METADATA_NOT_MANAGED = "NotManaged"
    }
}
