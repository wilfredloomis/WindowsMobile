package org.lumiax.compat.lab

import org.lumiax.emulator.cpu.arm.ArmVfpUnit
import org.lumiax.runtimes.native.pe.NativePeImage

enum class ArmIsaMode {
    THUMB16,
    THUMB32,
    ARM32,
}

data class UnsupportedArmInstruction(
    val sectionName: String,
    val rva: Int,
    val encoding: Int,
    val isaMode: ArmIsaMode,
    val category: String,
) {
    val hexEncoding: String
        get() = when (isaMode) {
            ArmIsaMode.THUMB16 -> "0x" + (encoding and 0xFFFF).toString(16).uppercase().padStart(4, '0')
            ArmIsaMode.THUMB32, ArmIsaMode.ARM32 -> "0x" + encoding.toUInt().toString(16).uppercase().padStart(8, '0')
        }

    val hexRva: String
        get() = "0x" + rva.toUInt().toString(16).uppercase().padStart(8, '0')
}

data class ArmInstructionScanReport(
    val moduleName: String,
    val machine: Int,
    val totalInstructionsScanned: Int,
    val supportedCount: Int,
    val unsupportedCount: Int,
    val unsupportedInstructions: List<UnsupportedArmInstruction>,
) {
    val hasUnsupportedInstructions: Boolean get() = unsupportedCount > 0
}

/**
 * Static ARMv7-A / Thumb / Thumb-2 instruction scanner for native Windows Phone
 * PE32/ARMNT executable sections. Identifies instructions outside LumiaX's
 * implemented [org.lumiax.emulator.cpu.arm.ArmCpu] + [ArmVfpUnit] (VFPv3 + NEON)
 * subset — using the exact decoder support predicates in [ArmVfpUnit] so implemented
 * NEON instructions are never misreported and unimplemented ones are never hidden.
 */
object ArmInstructionScanner {

    private const val MACHINE_ARMNT = 0x01C4

    fun scanImage(
        moduleName: String,
        image: NativePeImage,
        maxFindings: Int = 64,
    ): ArmInstructionScanReport {
        val findings = ArrayList<UnsupportedArmInstruction>()
        var total = 0
        var unsupported = 0
        // Windows Phone 8.1 ARMNT (0x01C4) is exclusively Thumb-2; generic ARM (0x01C0)
        // defaults to Thumb if entryPointRva has LSB=1 or section starts with Thumb prologues.
        val scanAsThumb = image.machine == MACHINE_ARMNT || (image.entryPointRva and 1) != 0

        for (sec in image.sections) {
            if (!sec.isExecutable && !sec.containsCode) continue
            val codeLength = minOf(sec.rawSize, sec.virtualSize.takeIf { it > 0 } ?: sec.rawSize)
            if (codeLength <= 0 || sec.rawOffset < 0 || sec.rawOffset >= image.bytes.size) continue
            val endOffset = minOf(sec.rawOffset + codeLength, image.bytes.size)

            if (scanAsThumb) {
                var off = sec.rawOffset
                while (off + 1 < endOffset) {
                    val rva = sec.virtualAddress + (off - sec.rawOffset)
                    val hw1 = readU16Le(image.bytes, off)
                    if (hw1 == 0xBEEF && off + 3 < endOffset && readU16Le(image.bytes, off + 2) == 0xDEAD) {
                        off += 4 // 0xDEADBEEF literal-pool / debug-fill constant, not instructions
                        continue
                    }
                    if (isThumb32Prefix(hw1) && off + 3 < endOffset) {
                        val hw2 = readU16Le(image.bytes, off + 2)
                        val word = (hw1 shl 16) or hw2
                        total++
                        val issue = classifyThumb32(hw1, hw2)
                        if (issue != null) {
                            unsupported++
                            if (findings.size < maxFindings) {
                                findings += UnsupportedArmInstruction(sec.name, rva, word, ArmIsaMode.THUMB32, issue)
                            }
                        }
                        off += 4
                    } else {
                        total++
                        val issue = classifyThumb16(hw1)
                        if (issue != null) {
                            unsupported++
                            if (findings.size < maxFindings) {
                                findings += UnsupportedArmInstruction(sec.name, rva, hw1, ArmIsaMode.THUMB16, issue)
                            }
                        }
                        off += 2
                    }
                }
            } else {
                var off = sec.rawOffset
                while (off + 3 < endOffset) {
                    val rva = sec.virtualAddress + (off - sec.rawOffset)
                    val word = readU32Le(image.bytes, off)
                    total++
                    val issue = classifyArm32(word)
                    if (issue != null) {
                        unsupported++
                        if (findings.size < maxFindings) {
                            findings += UnsupportedArmInstruction(sec.name, rva, word, ArmIsaMode.ARM32, issue)
                        }
                    }
                    off += 4
                }
            }
        }

        return ArmInstructionScanReport(
            moduleName = moduleName,
            machine = image.machine,
            totalInstructionsScanned = total,
            supportedCount = (total - unsupported).coerceAtLeast(0),
            unsupportedCount = unsupported,
            unsupportedInstructions = findings,
        )
    }

    /** Direct raw-byte scanner for unit testing or isolated code buffers. */
    fun scanRawThumbBuffer(
        moduleName: String,
        sectionName: String,
        baseRva: Int,
        code: ByteArray,
        maxFindings: Int = 64,
    ): ArmInstructionScanReport {
        val findings = ArrayList<UnsupportedArmInstruction>()
        var total = 0
        var unsupported = 0
        var off = 0
        while (off + 1 < code.size) {
            val rva = baseRva + off
            val hw1 = readU16Le(code, off)
            if (hw1 == 0xBEEF && off + 3 < code.size && readU16Le(code, off + 2) == 0xDEAD) {
                off += 4 // 0xDEADBEEF literal-pool / debug-fill constant, not instructions
                continue
            }
            if (isThumb32Prefix(hw1) && off + 3 < code.size) {
                val hw2 = readU16Le(code, off + 2)
                val word = (hw1 shl 16) or hw2
                total++
                val issue = classifyThumb32(hw1, hw2)
                if (issue != null) {
                    unsupported++
                    if (findings.size < maxFindings) {
                        findings += UnsupportedArmInstruction(sectionName, rva, word, ArmIsaMode.THUMB32, issue)
                    }
                }
                off += 4
            } else {
                total++
                val issue = classifyThumb16(hw1)
                if (issue != null) {
                    unsupported++
                    if (findings.size < maxFindings) {
                        findings += UnsupportedArmInstruction(sectionName, rva, hw1, ArmIsaMode.THUMB16, issue)
                    }
                }
                off += 2
            }
        }
        return ArmInstructionScanReport(
            moduleName = moduleName,
            machine = MACHINE_ARMNT,
            totalInstructionsScanned = total,
            supportedCount = (total - unsupported).coerceAtLeast(0),
            unsupportedCount = unsupported,
            unsupportedInstructions = findings,
        )
    }

    private fun isThumb32Prefix(hw1: Int): Boolean {
        val top5 = (hw1 ushr 11) and 0x1F
        return top5 == 0x1D || top5 == 0x1E || top5 == 0x1F
    }

    private fun classifyThumb16(hw1: Int): String? = when {
        hw1 == 0xDEFE || hw1 == 0xDEF9 -> null // MSVC ARMNT __debugbreak / __fastfail trap
        (hw1 and 0xFF00) == 0xDE00 -> "Thumb-16 permanently undefined (UDF)"
        (hw1 and 0xFF00) == 0xBE00 -> "Thumb-16 software breakpoint (BKPT)"
        (hw1 and 0xFFF7) == 0xB650 -> "Thumb-16 endianness switch (SETEND)"
        (hw1 and 0xFFE8) == 0xB660 -> "Thumb-16 privileged processor state change (CPS)"
        else -> null
    }

    private fun classifyThumb32(hw1: Int, hw2: Int): String? {
        val word = (hw1 shl 16) or hw2
        // NEON / Advanced SIMD data processing (0xEFxx / 0xFFxx) and element load/store (0xF9xx)
        if ((hw1 and 0xEF00) == 0xEF00) {
            return if (ArmVfpUnit.isNeonSupported(word)) null else "Thumb-2 unimplemented NEON / Advanced SIMD instruction"
        }
        if ((hw1 and 0xFF10) == 0xF900) {
            return if (ArmVfpUnit.isNeonLoadStoreSupported(word)) null else "Thumb-2 unimplemented NEON element load/store (VLDn/VSTn)"
        }
        // Permanently undefined (UDF.W): 1111 0111 1111 xxxx | 1010 xxxx xxxx xxxx
        if ((hw1 and 0xFFF0) == 0xF7F0 && (hw2 and 0xF000) == 0xA000) {
            return "Thumb-2 permanently undefined (UDF.W)"
        }
        // Secure Monitor Call (SMC): 1111 0111 1111 xxxx | 1000 xxxx xxxx xxxx
        if ((hw1 and 0xFFF0) == 0xF7F0 && (hw2 and 0xF000) == 0x8000) {
            return "Thumb-2 privileged Secure Monitor Call (SMC)"
        }
        // Hypervisor Call (HVC): 1111 0111 1110 xxxx | 1000 xxxx xxxx xxxx
        if ((hw1 and 0xFFF0) == 0xF7E0 && (hw2 and 0xF000) == 0x8000) {
            return "Thumb-2 privileged Hypervisor Call (HVC)"
        }
        // Coprocessor / VFP space: hw1 = 111x 11xx xxxx xxxx (0xEC00..0xEEFF, 0xFC00..0xFEFF)
        if ((hw1 and 0xEC00) == 0xEC00 && (hw1 and 0x0F00) != 0x0F00) {
            val cp = (hw2 ushr 8) and 0xF
            if (cp == 10 || cp == 11) {
                return null // VFPv3 scalar floating-point & VDUP core-reg are implemented by ArmVfpUnit
            }
            // CP15 TPIDRURW / TPIDRURO (TLS thread-environment pointer) is supported
            val crn = hw1 and 0xF
            val crm = hw2 and 0xF
            if (cp == 15 && crn == 13 && crm == 0) {
                return null
            }
            return "Thumb-2 unmodeled coprocessor CP$cp instruction"
        }
        return null
    }

    private fun classifyArm32(word: Int): String? {
        val cond = (word ushr 28) and 0xF
        if (cond == 0xF) {
            val op1 = (word ushr 24) and 0xF
            if (op1 == 0x2 || op1 == 0x3) {
                return if (ArmVfpUnit.isNeonSupported(word)) null else "ARM32 unimplemented NEON / Advanced SIMD instruction"
            }
            if (op1 == 0x4) {
                return if (ArmVfpUnit.isNeonLoadStoreSupported(word)) null else "ARM32 unimplemented NEON element load/store (VLDn/VSTn)"
            }
            if (op1 == 0x1 && (word and 0x00FF0000) == 0x00010000) {
                return "ARM32 privileged CPS/SETEND instruction"
            }
        }
        if ((word and 0x0FFFFFF0) == 0x01600070) {
            return "ARM32 privileged Secure Monitor Call (SMC)"
        }
        if ((word and 0x0FF000F0) == 0x07F000F0) {
            return "ARM32 permanently undefined (UDF)"
        }
        if ((word and 0x0E000000) == 0x0C000000 || (word and 0x0F000000) == 0x0E000000) {
            val cp = (word ushr 8) and 0xF
            if (cp != 10 && cp != 11) {
                val crn = (word ushr 16) and 0xF
                val crm = word and 0xF
                if (!(cp == 15 && crn == 13 && crm == 0)) {
                    return "ARM32 unmodeled coprocessor CP$cp instruction"
                }
            }
        }
        return null
    }

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
