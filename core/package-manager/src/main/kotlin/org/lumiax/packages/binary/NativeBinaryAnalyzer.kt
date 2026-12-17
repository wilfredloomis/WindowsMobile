package org.lumiax.packages.binary

/** PE/COFF machine types relevant to Windows Phone packages. */
enum class PeMachine(val machineType: Int) {
    X86(0x014c),
    ARM(0x01c0),
    ARM64(0xaa64),
    X64(0x8664),
    UNKNOWN(-1);

    companion object {
        fun fromMachineType(value: Int): PeMachine = when (value) {
            0x01c0, 0x01c2, 0x01c4 -> ARM // ARM, Thumb, and Windows Phone 8/8.1 ARMNT (Thumb-2)
            else -> entries.firstOrNull { it.machineType == value } ?: UNKNOWN
        }
    }
}

/** One row of an assembly's AssemblyRef table: an assembly it was compiled against. */
data class AssemblyReference(val name: String, val version: String)

/** Facts read from the PE headers and CLI metadata of one DLL or EXE inside a package. */
data class NativeBinaryInfo(
    val path: String,
    val machine: PeMachine,
    val isManaged: Boolean,
    val ilOnly: Boolean,
    val requires32Bit: Boolean,
    val isDll: Boolean,
    /** Assemblies referenced by a managed image; empty when none or when none could be read. */
    val assemblyReferences: List<AssemblyReference> = emptyList(),
    /** Why [assemblyReferences] could not be read, when the image is managed and its metadata was unreadable. */
    val metadataProblem: String? = null,
    /** True for `/NOENTRY` Win32 resource-only DLLs (such as `AppResLib.dll`) that carry `.rsrc` data and no executable code. */
    val isResourceOnly: Boolean = false,
)

/**
 * Reads PE/COFF headers. Only the leading part of the image is required.
 *
 * The implementation is the native engine (native/jni); inspection on the JVM
 * uses [Unavailable], which reports no binary facts.
 */
interface NativeBinaryAnalyzer {
    /** Returns the PE header facts of the image, or null when the bytes are not a PE image. */
    fun analyze(bytes: ByteArray, path: String): NativeBinaryInfo?

    object Unavailable : NativeBinaryAnalyzer {
        override fun analyze(bytes: ByteArray, path: String): NativeBinaryInfo? = null
    }
}
