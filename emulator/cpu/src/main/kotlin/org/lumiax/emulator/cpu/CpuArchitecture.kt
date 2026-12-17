package org.lumiax.emulator.cpu

/**
 * Instruction-set architecture of a Windows Phone binary image or package.
 *
 * Windows Phone 8.1 devices are ARMv7 (ARM 32-bit); applications may also carry
 * processor-neutral managed IL. This module owns architecture knowledge only.
 * ARM instruction execution (Phase 9) is not implemented here yet.
 */
enum class CpuArchitecture(val displayName: String) {
    ARM("ARM (32-bit)"),
    ARM64("ARM64"),
    X86("x86"),
    X64("x64"),
    ANY_CPU("Any CPU (managed IL)"),
    MIXED("Mixed"),
    UNKNOWN("Unknown");

    companion object {
        /** Maps an APPX `ProcessorArchitecture` manifest value. */
        fun fromManifestValue(value: String?): CpuArchitecture? = when (value?.trim()?.lowercase()) {
            "arm" -> ARM
            "arm64" -> ARM64
            "x86" -> X86
            "x64" -> X64
            "neutral" -> ANY_CPU
            else -> null
        }
    }
}
