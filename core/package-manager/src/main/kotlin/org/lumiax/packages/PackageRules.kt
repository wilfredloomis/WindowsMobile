package org.lumiax.packages

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine

internal object FrameworkResolver {
    /** Maps a manifest `RuntimeType` ("Silverlight", "XNA", "Silverlight+XNA") to a framework. */
    fun fromRuntimeType(runtimeType: String?): FrameworkType? {
        val value = runtimeType?.trim()?.lowercase() ?: return null
        val silverlight = value.contains("silverlight")
        val xna = value.contains("xna")
        return when {
            silverlight && xna -> FrameworkType.SILVERLIGHT_XNA
            silverlight -> FrameworkType.SILVERLIGHT
            xna -> FrameworkType.XNA
            else -> null
        }
    }
}

internal object ArchitectureResolver {
    /**
     * Native images decide the architecture, because they must execute on the CPU.
     * A package holding only managed IL runs on any architecture unless its
     * assemblies were compiled 32-bit-only.
     */
    fun resolve(binaries: List<NativeBinaryInfo>, manifestHint: String?): CpuArchitecture {
        val native = binaries.filter { !it.isManaged && !it.isResourceOnly }
        if (native.isNotEmpty()) {
            val machines = native.map { it.machine }.toSet()
            return if (machines.size == 1) machines.single().toArchitecture() else CpuArchitecture.MIXED
        }
        val managed = binaries.filter { it.isManaged }
        if (managed.isNotEmpty()) {
            return if (managed.any { it.requires32Bit }) CpuArchitecture.X86 else CpuArchitecture.ANY_CPU
        }
        return CpuArchitecture.fromManifestValue(manifestHint) ?: CpuArchitecture.UNKNOWN
    }

    private fun PeMachine.toArchitecture(): CpuArchitecture = when (this) {
        PeMachine.X86 -> CpuArchitecture.X86
        PeMachine.ARM -> CpuArchitecture.ARM
        PeMachine.ARM64 -> CpuArchitecture.ARM64
        PeMachine.X64 -> CpuArchitecture.X64
        PeMachine.UNKNOWN -> CpuArchitecture.UNKNOWN
    }

    /** Windows 8.x appx manifests version the OS as 6.3.x; Windows 10 as 10.0.x. */
    fun platformLabel(osMinVersion: String?): String? {
        val value = osMinVersion?.trim() ?: return null
        return when {
            value.startsWith("6.3") -> "Windows Phone 8.1"
            value.startsWith("10.0") -> "Windows 10"
            else -> value
        }
    }
}
