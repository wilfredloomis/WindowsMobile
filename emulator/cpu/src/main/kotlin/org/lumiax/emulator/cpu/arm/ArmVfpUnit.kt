package org.lumiax.emulator.cpu.arm

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * VFPv3-D32 scalar floating-point and ARMv7-A NEON (Advanced SIMD) execution unit
 * for [ArmCpu] (coprocessors cp10/cp11 and Advanced SIMD encodings).
 *
 * Models:
 * - 32 single-precision registers (`S0`–`S31`), aliasing `D0`–`D15` (`sRegs[2n]` low, `sRegs[2n+1]` high)
 * - 32 double-precision registers (`D0`–`D31`), where `D16`–`D31` are stored in [dHighRegs]
 * - 16 quad-word NEON registers (`Q0`–`Q15`), where `Qn` aliases `D[2n]` (low 64 bits) and `D[2n+1]` (high 64 bits)
 * - `FPSCR` condition flags (`N`, `Z`, `C`, `V`) and rounding/status state
 */
class ArmVfpUnit {
    val sRegs = IntArray(32)
    val dHighRegs = LongArray(16)
    var fpscr: Int = 0

    fun reset() {
        sRegs.fill(0)
        dHighRegs.fill(0L)
        fpscr = 0
    }

    fun readS(index: Int): Float = Float.fromBits(sRegs[index and 31])

    fun writeS(index: Int, value: Float) {
        sRegs[index and 31] = value.toRawBits()
    }

    fun readSBits(index: Int): Int = sRegs[index and 31]

    fun writeSBits(index: Int, bits: Int) {
        sRegs[index and 31] = bits
    }

    fun readDBits(index: Int): Long {
        val d = index and 31
        return if (d < 16) {
            val lo = sRegs[d * 2].toLong() and 0xFFFFFFFFL
            val hi = sRegs[d * 2 + 1].toLong() and 0xFFFFFFFFL
            (hi shl 32) or lo
        } else {
            dHighRegs[d - 16]
        }
    }

    fun writeDBits(index: Int, bits: Long) {
        val d = index and 31
        if (d < 16) {
            sRegs[d * 2] = bits.toInt()
            sRegs[d * 2 + 1] = (bits ushr 32).toInt()
        } else {
            dHighRegs[d - 16] = bits
        }
    }

    fun readD(index: Int): Double = Double.fromBits(readDBits(index))

    fun writeD(index: Int, value: Double) = writeDBits(index, value.toRawBits())

    /**
     * Attempts to execute a VFP instruction (`cp10` or `cp11`) encoded in either
     * A32 or T32 (which share identical bit positions 27..0 for VFP instructions).
     * Returns `true` if handled, `false` otherwise.
     */
    fun tryExecute(cpu: ArmCpu, address: Int, instruction: Int): Boolean {
        val cp = (instruction ushr 8) and 0xF
        if (cp != 10 && cp != 11) return false
        val isDouble = (cp == 11)
        val top3 = (instruction ushr 25) and 0x7

        // 1. VMOV between 2 ARM core regs and a D register (cp11) or 2 S registers (cp10):
        // xxxx 1100 010 op Rt2 Rt 101 sz 00 M 1 Vm
        if ((instruction and 0x0FE00ED0) == 0x0C400A10) {
            val toArm = (instruction and (1 shl 20)) != 0
            val rt2 = (instruction ushr 16) and 0xF
            val rt = (instruction ushr 12) and 0xF
            val m = (instruction ushr 5) and 1
            val vmRaw = instruction and 0xF
            if (isDouble) {
                val dn = (m shl 4) or vmRaw
                if (toArm) {
                    val bits = readDBits(dn)
                    cpu.writeReg(rt, bits.toInt())
                    cpu.writeReg(rt2, (bits ushr 32).toInt())
                } else {
                    val lo = cpu.readReg(rt).toLong() and 0xFFFFFFFFL
                    val hi = cpu.readReg(rt2).toLong() and 0xFFFFFFFFL
                    writeDBits(dn, (hi shl 32) or lo)
                }
            } else {
                val sm = (vmRaw shl 1) or m
                if (toArm) {
                    cpu.writeReg(rt, sRegs[sm and 31])
                    cpu.writeReg(rt2, sRegs[(sm + 1) and 31])
                } else {
                    sRegs[sm and 31] = cpu.readReg(rt)
                    sRegs[(sm + 1) and 31] = cpu.readReg(rt2)
                }
            }
            return true
        }

        // 2. VLDR / VSTR: bits[27:25] == 0b110, P=1, W=0 -> (bits[27:24] == 0xD, bit[21] == 0)
        // Encoding: xxxx 1101 U D 0 L Rn Vd 101 sz imm8
        if ((instruction and 0x0F300E00) == 0x0D100A00 || (instruction and 0x0F300E00) == 0x0D000A00) {
            executeVldrVstr(cpu, instruction, isDouble)
            return true
        }

        // 3. VLDM / VSTM / VPUSH / VPOP: bits[27:25] == 0b110 (excluding P=1,W=0 VLDR/VSTR and P=0,U=0,W=0 64-bit VMOV)
        if (top3 == 0x6) {
            val p = (instruction ushr 24) and 1
            val u = (instruction ushr 23) and 1
            val w = (instruction ushr 21) and 1
            if (!(p == 0 && u == 0 && w == 0) && !(p == 1 && w == 0)) {
                executeVldmVstm(cpu, instruction, isDouble)
                return true
            }
        }

        // 4. Coprocessor register transfers (bits[27:24] == 0xE, bit[4] == 1): VMOV (ARM<->S / ARM<->D scalar), VDUP (ARM core reg), VMRS, VMSR
        if ((instruction and 0x0F000010) == 0x0E000010) {
            val op1 = (instruction ushr 21) and 0x7
            val l = (instruction ushr 20) and 1
            val vn = (instruction ushr 16) and 0xF
            val rt = (instruction ushr 12) and 0xF
            val n = (instruction ushr 7) and 1
            val opc2 = (instruction ushr 5) and 0x3

            // VMRS / VMSR (op1 == 0b111, vn == 0b0001 for FPSCR)
            if (op1 == 0x7 && vn == 0x1 && cp == 10) {
                if (l == 1) { // VMRS
                    if (rt == 15) {
                        cpu.cpsr = (cpu.cpsr and 0x0FFFFFFF) or (fpscr and 0xF0000000.toInt())
                    } else {
                        cpu.writeReg(rt, fpscr)
                    }
                } else { // VMSR
                    fpscr = cpu.readReg(rt)
                }
                return true
            }

            // VMOV between ARM core register Rt and single-precision register Sn (op1 == 0, cp == 10)
            if (op1 == 0 && cp == 10) {
                val sn = (vn shl 1) or n
                if (l == 1) {
                    cpu.writeReg(rt, sRegs[sn])
                } else {
                    sRegs[sn] = cpu.readReg(rt)
                }
                return true
            }

            if (cp == 11) {
                // VDUP (ARM core register): xxxx 1110 1 B Q 0 Vd Rt 1011 D 0 E 1 0000
                if (l == 0 && (op1 and 0x4) == 0x4 && (opc2 and 0x2) == 0 && (instruction and 0xF) == 0) {
                    val bBit = (instruction ushr 22) and 1
                    val qBit = (instruction ushr 21) and 1
                    val eBit = (instruction ushr 5) and 1
                    val esize = when {
                        bBit == 1 && eBit == 0 -> 8
                        bBit == 0 && eBit == 1 -> 16
                        bBit == 0 && eBit == 0 -> 32
                        else -> return false
                    }
                    val dn = (n shl 4) or vn
                    val vdBase = if (qBit == 1) (dn and 0x1E) else dn
                    val numD = if (qBit == 1) 2 else 1
                    val mask = (1L shl esize) - 1L
                    val elem = cpu.readReg(rt).toLong() and mask
                    var replicated = 0L
                    var pos = 0
                    while (pos < 64) {
                        replicated = replicated or (elem shl pos)
                        pos += esize
                    }
                    for (k in 0 until numD) writeDBits(vdBase + k, replicated)
                    return true
                }

                // VMOV between ARM core register Rt and 32-bit/16-bit/8-bit scalar lane in Dn (cp == 11)
                val dn = (n shl 4) or vn
                val cur = readDBits(dn)
                if ((op1 and 0x6) == 0x0 && opc2 == 0) {
                    // VMOV.32 Dn[lane], Rt or Rt, Dn[lane] (lane = op1 & 1)
                    val lane = op1 and 1
                    val shift = lane * 32
                    if (l == 1) {
                        cpu.writeReg(rt, (cur ushr shift).toInt())
                    } else {
                        val v = cpu.readReg(rt).toLong() and 0xFFFFFFFFL
                        val mask = 0xFFFFFFFFL shl shift
                        writeDBits(dn, (cur and mask.inv()) or (v shl shift))
                    }
                    return true
                }
                if ((op1 and 0x4) == 0x4) {
                    // VMOV.8 (byte lane)
                    val lane = ((op1 and 3) shl 1) or (opc2 and 1)
                    val shift = lane * 8
                    if (l == 1) {
                        val b = ((cur ushr shift) and 0xFFL).toInt()
                        val signed = (instruction and (1 shl 23)) == 0
                        cpu.writeReg(rt, if (signed) b.toByte().toInt() else b)
                    } else {
                        val v = cpu.readReg(rt).toLong() and 0xFFL
                        val mask = 0xFFL shl shift
                        writeDBits(dn, (cur and mask.inv()) or (v shl shift))
                    }
                    return true
                }
                if ((op1 and 0x4) == 0x0 && (opc2 and 1) == 1) {
                    // VMOV.16 (halfword lane)
                    val lane = ((op1 and 1) shl 1) or ((opc2 ushr 1) and 1)
                    val shift = lane * 16
                    if (l == 1) {
                        val h = ((cur ushr shift) and 0xFFFFL).toInt()
                        val signed = (instruction and (1 shl 23)) == 0
                        cpu.writeReg(rt, if (signed) h.toShort().toInt() else h)
                    } else {
                        val v = cpu.readReg(rt).toLong() and 0xFFFFL
                        val mask = 0xFFFFL shl shift
                        writeDBits(dn, (cur and mask.inv()) or (v shl shift))
                    }
                    return true
                }
            }
            return false
        }

        // 5. VFP Data Processing (bits[27:24] == 0xE, bit[4] == 0)
        if (top3 == 0x7 && (instruction and 0x01000010) == 0x00000000) {
            return executeDataProcessing(instruction, isDouble)
        }

        return false
    }

    /**
     * Executes ARMv7-A NEON / Advanced SIMD data-processing instructions:
     * Thumb-2 `0xEFxx`/`0xFFxx` (bit 28 = U) or ARM32 `0xF2xx`/`0xF3xx` (bit 24 = U).
     */
    fun tryExecuteNeon(cpu: ArmCpu, address: Int, instruction: Int): Boolean {
        val isThumbEncoding = ((instruction ushr 24) and 0xEF) == 0xEF
        val u = if (isThumbEncoding) (instruction ushr 28) and 1 else (instruction ushr 24) and 1
        val dBit = (instruction ushr 22) and 1
        val size = (instruction ushr 20) and 0x3
        val vnRaw = (instruction ushr 16) and 0xF
        val vdRaw = (instruction ushr 12) and 0xF
        val opc = (instruction ushr 8) and 0xF
        val nBit = (instruction ushr 7) and 1
        val qBit = (instruction ushr 6) and 1
        val mBit = (instruction ushr 5) and 1
        val bit4 = (instruction ushr 4) and 1
        val vmRaw = instruction and 0xF

        val vd = (dBit shl 4) or vdRaw
        val vn = (nBit shl 4) or vnRaw
        val vm = (mBit shl 4) or vmRaw
        val numD = if (qBit == 1) 2 else 1
        val vdBase = if (qBit == 1) (vd and 0x1E) else vd
        val vnBase = if (qBit == 1) (vn and 0x1E) else vn
        val vmBase = if (qBit == 1) (vm and 0x1E) else vm

        // 1. One register and a modified immediate: bit[23]==1, bit[21:19]==000, bit[7]==0, bit[4]==1
        if ((instruction and 0x00B80090) == 0x00800010) {
            val i = u
            val imm3 = (instruction ushr 16) and 0x7
            val imm4 = instruction and 0xF
            val cmode = opc
            val op = mBit
            val imm8 = (i shl 7) or (imm3 shl 4) or imm4
            val imm64 = expandNeonModifiedImm(op, cmode, imm8)
            for (k in 0 until numD) {
                val cur = readDBits(vdBase + k)
                val out = when {
                    op == 0 && (cmode and 0x1) == 1 && (cmode < 0xC) -> cur or imm64 // VORR imm
                    op == 1 && (cmode and 0x1) == 1 && (cmode < 0xC) -> cur and imm64.inv() // VBIC imm
                    op == 1 && cmode != 0xE -> imm64.inv() // VMVN imm
                    else -> imm64 // VMOV imm
                }
                writeDBits(vdBase + k, out)
            }
            return true
        }

        // 2. Two registers and a shift amount: bit[23]==1, bit[4]==1, (L==1 || imm6[5:3] != 0)
        if ((instruction and 0x00800010) == 0x00800010 && (instruction and 0x00380080) != 0) {
            return executeNeonShiftImm(instruction, u, vd, vm, qBit)
        }

        // 3. Three registers of the same length: bit[23]==0
        if ((instruction and 0x00800000) == 0) {
            // VHADD (opc==0, bit4==0) / VQADD (opc==0, bit4==1)
            if (opc == 0x0) {
                val unsigned = (u == 1)
                if (bit4 == 0 && size < 3) {
                    val esize = 8 shl size
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneHalvingAddSub(readDBits(vnBase + k), readDBits(vmBase + k), esize, isSub = false, unsigned = unsigned))
                    }
                    return true
                }
                if (bit4 == 1) {
                    val esize = 8 shl size
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneSaturatingAddSub(readDBits(vnBase + k), readDBits(vmBase + k), esize, isSub = false, unsigned = unsigned))
                    }
                    return true
                }
            }

            // Bitwise logical operations (opc == 0b0001, bit4 == 1): VAND, VBIC, VORR/VMOV, VORN, VEOR, VBSL, VBIT, VBIF
            if (opc == 0x1 && bit4 == 1) {
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val d = readDBits(vdBase + k)
                    val out = if (u == 0) {
                        when (size) {
                            0 -> a and b // VAND
                            1 -> a and b.inv() // VBIC
                            2 -> a or b // VORR (VMOV when vn==vm)
                            else -> a or b.inv() // VORN
                        }
                    } else {
                        when (size) {
                            0 -> a xor b // VEOR
                            1 -> (a and d) or (b and d.inv()) // VBSL
                            2 -> (a and b) or (d and b.inv()) // VBIT
                            else -> (d and b) or (a and b.inv()) // VBIF
                        }
                    }
                    writeDBits(vdBase + k, out)
                }
                return true
            }

            // VHSUB (opc==2, bit4==0) / VQSUB (opc==2, bit4==1)
            if (opc == 0x2) {
                val unsigned = (u == 1)
                if (bit4 == 0 && size < 3) {
                    val esize = 8 shl size
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneHalvingAddSub(readDBits(vnBase + k), readDBits(vmBase + k), esize, isSub = true, unsigned = unsigned))
                    }
                    return true
                }
                if (bit4 == 1) {
                    val esize = 8 shl size
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneSaturatingAddSub(readDBits(vnBase + k), readDBits(vmBase + k), esize, isSub = true, unsigned = unsigned))
                    }
                    return true
                }
            }

            // VCGT (opc==3, bit4==0) / VCGE (opc==3, bit4==1) integer
            if (opc == 0x3 && size < 3) {
                val esize = 8 shl size
                val isGe = (bit4 == 1)
                val unsigned = (u == 1)
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneCmpIntSignedness(readDBits(vnBase + k), readDBits(vmBase + k), esize, isGe, unsigned))
                }
                return true
            }

            // VSHL (register): opc==4, bit4==0
            if (opc == 0x4 && bit4 == 0) {
                val esize = 8 shl size
                val unsigned = (u == 1)
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneVarShift(readDBits(vmBase + k), readDBits(vnBase + k), esize, unsigned))
                }
                return true
            }

            // VMIN / VMAX integer (opc == 0b0110, size < 3)
            if (opc == 0x6 && size < 3) {
                val esize = 8 shl size
                val isMin = (bit4 == 1)
                val unsigned = (u == 1)
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneMinMaxInt(readDBits(vnBase + k), readDBits(vmBase + k), esize, isMin, unsigned))
                }
                return true
            }

            // VABD integer (opc == 0b0111, bit4 == 0, size < 3)
            if (opc == 0x7 && bit4 == 0 && size < 3) {
                val esize = 8 shl size
                val unsigned = (u == 1)
                val signShift = 64 - esize
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneOpInt(readDBits(vnBase + k), readDBits(vmBase + k), esize) { x, y ->
                        if (unsigned) {
                            if (x >= y) x - y else y - x
                        } else {
                            val xs = (x shl signShift) shr signShift
                            val ys = (y shl signShift) shr signShift
                            abs(xs - ys)
                        }
                    })
                }
                return true
            }

            // VADD / VSUB integer (opc == 0b1000, bit4 == 0): u=0 -> VADD, u=1 -> VSUB
            if (opc == 0x8 && bit4 == 0) {
                val esize = 8 shl size
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneOpInt(readDBits(vnBase + k), readDBits(vmBase + k), esize) { x, y ->
                        if (u == 0) x + y else x - y
                    })
                }
                return true
            }

            // VTST (opc == 0b1000, bit4 == 1, u == 0) / VCEQ integer (u == 1)
            if (opc == 0x8 && bit4 == 1 && size < 3) {
                val esize = 8 shl size
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneCmpInt(readDBits(vnBase + k), readDBits(vmBase + k), esize) { x, y ->
                        if (u == 1) x == y else (x and y) != 0L
                    })
                }
                return true
            }

            // VMUL integer (opc == 0b1001, bit4 == 1, u == 0) or VMLA / VMLS (opc == 0b1001, bit4 == 0)
            if (opc == 0x9 && size < 3) {
                val esize = 8 shl size
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val acc = readDBits(vdBase + k)
                    val out = if (bit4 == 1) {
                        laneOpInt(a, b, esize) { x, y -> x * y }
                    } else {
                        laneOpInt3(acc, a, b, esize) { c, x, y -> if (u == 0) c + x * y else c - x * y }
                    }
                    writeDBits(vdBase + k, out)
                }
                return true
            }

            // VPADD integer (opc == 0b1011, bit4 == 1, u == 0, q == 0, size < 3)
            if (opc == 0xB && bit4 == 1 && u == 0 && qBit == 0 && size < 3) {
                val esize = 8 shl size
                writeDBits(vd, pairwiseAddInt(readDBits(vn), readDBits(vm), esize))
                return true
            }

            // VADD.F32 / VSUB.F32 (opc == 0b1101, bit4 == 0, u == 0, size in {0, 2})
            if (opc == 0xD && bit4 == 0 && u == 0 && (size == 0 || size == 2)) {
                val isSub = (size == 2)
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val loA = Float.fromBits(a.toInt())
                    val hiA = Float.fromBits((a ushr 32).toInt())
                    val loB = Float.fromBits(b.toInt())
                    val hiB = Float.fromBits((b ushr 32).toInt())
                    val loR = (if (isSub) loA - loB else loA + loB).toRawBits().toLong() and 0xFFFFFFFFL
                    val hiR = (if (isSub) hiA - hiB else hiA + hiB).toRawBits().toLong() and 0xFFFFFFFFL
                    writeDBits(vdBase + k, (hiR shl 32) or loR)
                }
                return true
            }

            // VPADD.F32 (opc == 0b1101, bit4 == 0, u == 1, size == 0, q == 0)
            if (opc == 0xD && bit4 == 0 && u == 1 && size == 0 && qBit == 0) {
                val a = readDBits(vn)
                val b = readDBits(vm)
                val lo = (Float.fromBits(a.toInt()) + Float.fromBits((a ushr 32).toInt())).toRawBits().toLong() and 0xFFFFFFFFL
                val hi = (Float.fromBits(b.toInt()) + Float.fromBits((b ushr 32).toInt())).toRawBits().toLong() and 0xFFFFFFFFL
                writeDBits(vd, (hi shl 32) or lo)
                return true
            }

            // VMUL.F32 (opc == 0b1101, bit4 == 1, u == 1, size == 0) / VMLA.F32 / VMLS.F32 (u == 0, bit4 == 1)
            if (opc == 0xD && bit4 == 1 && (size == 0 || size == 2)) {
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val acc = readDBits(vdBase + k)
                    val loA = Float.fromBits(a.toInt())
                    val hiA = Float.fromBits((a ushr 32).toInt())
                    val loB = Float.fromBits(b.toInt())
                    val hiB = Float.fromBits((b ushr 32).toInt())
                    val loC = Float.fromBits(acc.toInt())
                    val hiC = Float.fromBits((acc ushr 32).toInt())
                    val (loR, hiR) = if (u == 1 && size == 0) {
                        (loA * loB) to (hiA * hiB)
                    } else if (size == 0) {
                        (loC + loA * loB) to (hiC + hiA * hiB)
                    } else {
                        (loC - loA * loB) to (hiC - hiA * hiB)
                    }
                    val loBits = loR.toRawBits().toLong() and 0xFFFFFFFFL
                    val hiBits = hiR.toRawBits().toLong() and 0xFFFFFFFFL
                    writeDBits(vdBase + k, (hiBits shl 32) or loBits)
                }
                return true
            }

            // VCEQ.F32 (u=0, size=0) / VCGE.F32 (u=1, size=0) / VCGT.F32 (u=1, size=2): opc==0xE, bit4==0
            if (opc == 0xE && bit4 == 0 && ((u == 0 && size == 0) || (u == 1 && (size == 0 || size == 2)))) {
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val loA = Float.fromBits(a.toInt())
                    val hiA = Float.fromBits((a ushr 32).toInt())
                    val loB = Float.fromBits(b.toInt())
                    val hiB = Float.fromBits((b ushr 32).toInt())
                    val loPass = when {
                        u == 0 -> loA == loB
                        size == 0 -> loA >= loB
                        else -> loA > loB
                    }
                    val hiPass = when {
                        u == 0 -> hiA == hiB
                        size == 0 -> hiA >= hiB
                        else -> hiA > hiB
                    }
                    val loBits = if (loPass) 0xFFFFFFFFL else 0L
                    val hiBits = if (hiPass) 0xFFFFFFFFL else 0L
                    writeDBits(vdBase + k, (hiBits shl 32) or loBits)
                }
                return true
            }

            // VMAX.F32 (size=0) / VMIN.F32 (size=2): opc==0xF, bit4==0, u==0
            if (opc == 0xF && bit4 == 0 && u == 0 && (size == 0 || size == 2)) {
                val isMin = (size == 2)
                for (k in 0 until numD) {
                    val a = readDBits(vnBase + k)
                    val b = readDBits(vmBase + k)
                    val loA = Float.fromBits(a.toInt())
                    val hiA = Float.fromBits((a ushr 32).toInt())
                    val loB = Float.fromBits(b.toInt())
                    val hiB = Float.fromBits((b ushr 32).toInt())
                    val loR = (if (isMin) min(loA, loB) else max(loA, loB)).toRawBits().toLong() and 0xFFFFFFFFL
                    val hiR = (if (isMin) min(hiA, hiB) else max(hiA, hiB)).toRawBits().toLong() and 0xFFFFFFFFL
                    writeDBits(vdBase + k, (hiR shl 32) or loR)
                }
                return true
            }
        }

        // 4. VEXT: bit[23]==1, bits[21:20]==0b11, bit[4]==0, u==0
        if ((instruction and 0x00B00010) == 0x00B00000 && u == 0) {
            val imm4 = opc
            val totalBytes = if (qBit == 1) 16 else 8
            if (imm4 >= totalBytes) return false
            val combined = ByteArray(totalBytes * 2)
            for (k in 0 until numD) {
                val va = readDBits(vnBase + k)
                val vb = readDBits(vmBase + k)
                for (i in 0 until 8) {
                    combined[k * 8 + i] = ((va ushr (i * 8)) and 0xFFL).toByte()
                    combined[totalBytes + k * 8 + i] = ((vb ushr (i * 8)) and 0xFFL).toByte()
                }
            }
            for (k in 0 until numD) {
                var out = 0L
                for (i in 0 until 8) {
                    val byteVal = combined[imm4 + k * 8 + i].toLong() and 0xFFL
                    out = out or (byteVal shl (i * 8))
                }
                writeDBits(vdBase + k, out)
            }
            return true
        }

        // 5. VDUP (scalar): bit[23]==1, bit[21:20]==0b11, bit[11:7]==0b11000, bit[4]==0, u==1
        if ((instruction and 0x00B00F90) == 0x00B00C00 && u == 1) {
            val imm4 = (instruction ushr 16) and 0xF
            val (esize, laneIdx) = when {
                (imm4 and 1) == 1 -> 8 to (imm4 ushr 1)
                (imm4 and 3) == 2 -> 16 to (imm4 ushr 2)
                (imm4 and 7) == 4 -> 32 to (imm4 ushr 3)
                else -> return false
            }
            val src = readDBits(vm)
            val mask = (1L shl esize) - 1L
            val lane = (src ushr (laneIdx * esize)) and mask
            var replicated = 0L
            var pos = 0
            while (pos < 64) {
                replicated = replicated or (lane shl pos)
                pos += esize
            }
            for (k in 0 until numD) writeDBits(vdBase + k, replicated)
            return true
        }

        // 6. 2-register miscellaneous: bit[23]==1, bit[21:20]==0b11, bit[4]==0, u==1
        if ((instruction and 0x00B00010) == 0x00B00000 && u == 1) {
            return executeNeonTwoRegMisc(instruction, vd, vm, qBit)
        }

        return false
    }

    private fun executeNeonShiftImm(instruction: Int, u: Int, vd: Int, vm: Int, qBit: Int): Boolean {
        val lBit = (instruction ushr 7) and 1
        val imm6 = (instruction ushr 16) and 0x3F
        val opc = (instruction ushr 8) and 0xF
        val (esize, leftAmt) = decodeNeonShiftImm(lBit, imm6) ?: return false
        val rightAmt = esize - leftAmt
        val numD = if (qBit == 1) 2 else 1
        val vdBase = if (qBit == 1) (vd and 0x1E) else vd
        val vmBase = if (qBit == 1) (vm and 0x1E) else vm
        val unsigned = (u == 1)
        val signShift = 64 - esize

        when (opc) {
            0x0 -> { // VSHR
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), esize) { x ->
                        if (unsigned) {
                            if (rightAmt >= 64) 0L else x ushr rightAmt
                        } else {
                            val xs = (x shl signShift) shr signShift
                            xs shr rightAmt.coerceAtMost(63)
                        }
                    })
                }
                return true
            }
            0x1 -> { // VSRA
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneOpInt(readDBits(vdBase + k), readDBits(vmBase + k), esize) { d, x ->
                        val shifted = if (unsigned) {
                            if (rightAmt >= 64) 0L else x ushr rightAmt
                        } else {
                            ((x shl signShift) shr signShift) shr rightAmt.coerceAtMost(63)
                        }
                        d + shifted
                    })
                }
                return true
            }
            0x2 -> { // VRSHR
                val roundBit = if (rightAmt > 0 && rightAmt < 64) 1L shl (rightAmt - 1) else 0L
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), esize) { x ->
                        if (unsigned) {
                            val base = if (rightAmt >= 64) 0L else x ushr rightAmt
                            val carry = if (rightAmt in 1..63 && (x and roundBit) != 0L) 1L else 0L
                            base + carry
                        } else {
                            val xs = (x shl signShift) shr signShift
                            val base = xs shr rightAmt.coerceAtMost(63)
                            val carry = if (rightAmt in 1..63 && (xs and roundBit) != 0L) 1L else 0L
                            base + carry
                        }
                    })
                }
                return true
            }
            0x4 -> { // VSRI (u==1)
                if (u != 1) return false
                val mask = if (esize == 64) -1L else (1L shl esize) - 1L
                val keepMask = if (rightAmt >= esize) mask else ((mask ushr rightAmt) shl rightAmt).inv() and mask
                val topMask = mask xor keepMask
                for (k in 0 until numD) {
                    writeDBits(vdBase + k, laneOpInt(readDBits(vdBase + k), readDBits(vmBase + k), esize) { d, x ->
                        val shifted = if (rightAmt >= 64) 0L else (x ushr rightAmt)
                        (d and topMask) or (shifted and keepMask)
                    })
                }
                return true
            }
            0x5 -> { // VSHL (u==0) / VSLI (u==1)
                if (u == 0) {
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), esize) { x ->
                            if (leftAmt >= 64) 0L else x shl leftAmt
                        })
                    }
                    return true
                } else {
                    val mask = if (esize == 64) -1L else (1L shl esize) - 1L
                    val lowMask = if (leftAmt >= esize) mask else (1L shl leftAmt) - 1L
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneOpInt(readDBits(vdBase + k), readDBits(vmBase + k), esize) { d, x ->
                            val shifted = if (leftAmt >= 64) 0L else (x shl leftAmt)
                            (d and lowMask) or (shifted and lowMask.inv())
                        })
                    }
                    return true
                }
            }
            0x8 -> { // VSHRN (u==0, q==0, lBit==0): narrow 2*esize -> esize
                if (u != 0 || qBit != 0 || lBit != 0) return false
                val srcEsize = esize * 2
                val srcMask = if (srcEsize == 64) -1L else (1L shl srcEsize) - 1L
                val dstMask = (1L shl esize) - 1L
                val qmBase = vm and 0x1E
                var out = 0L
                var outPos = 0
                for (k in 0 until 2) {
                    val srcWord = readDBits(qmBase + k)
                    var inPos = 0
                    while (inPos < 64) {
                        val elem = (srcWord ushr inPos) and srcMask
                        val narrowed = (elem ushr rightAmt) and dstMask
                        out = out or (narrowed shl outPos)
                        inPos += srcEsize
                        outPos += esize
                    }
                }
                writeDBits(vd, out)
                return true
            }
            0xA -> { // VMOVL / VSHLL (q==0, lBit==0): lengthen esize -> 2*esize
                if (qBit != 0 || lBit != 0) return false
                val dstEsize = esize * 2
                val dstMask = if (dstEsize == 64) -1L else (1L shl dstEsize) - 1L
                val srcMask = (1L shl esize) - 1L
                val qdBase = vd and 0x1E
                val srcWord = readDBits(vm)
                var loOut = 0L
                var hiOut = 0L
                var inPos = 0
                var outIdx = 0
                while (inPos < 64) {
                    val raw = (srcWord ushr inPos) and srcMask
                    val widened = if (unsigned) raw else ((raw shl signShift) shr signShift)
                    val shifted = (widened shl leftAmt) and dstMask
                    val bitPos = outIdx * dstEsize
                    if (bitPos < 64) {
                        loOut = loOut or (shifted shl bitPos)
                    } else {
                        hiOut = hiOut or (shifted shl (bitPos - 64))
                    }
                    inPos += esize
                    outIdx++
                }
                writeDBits(qdBase, loOut)
                writeDBits(qdBase + 1, hiOut)
                return true
            }
            else -> return false
        }
    }

    private fun executeNeonTwoRegMisc(instruction: Int, vd: Int, vm: Int, qBit: Int): Boolean {
        val sz = (instruction ushr 18) and 0x3
        val a = (instruction ushr 16) and 0x3
        val b = (instruction ushr 7) and 0x1F
        val numD = if (qBit == 1) 2 else 1
        val vdBase = if (qBit == 1) (vd and 0x1E) else vd
        val vmBase = if (qBit == 1) (vm and 0x1E) else vm

        when (a) {
            0x0 -> when (b) {
                0x00, 0x01, 0x02 -> { // VREV64 (b=0), VREV32 (b=1), VREV16 (b=2)
                    val esize = 8 shl sz
                    val groupSize = when (b) {
                        0x00 -> 64
                        0x01 -> 32
                        else -> 16
                    }
                    if (esize >= groupSize) return false
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, reverseLanes(readDBits(vmBase + k), esize, groupSize))
                    }
                    return true
                }
                0x09 -> { // VCLZ
                    if (sz >= 3) return false
                    val esize = 8 shl sz
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), esize) { x ->
                            val shifted = x shl (64 - esize)
                            if (shifted == 0L) esize.toLong() else java.lang.Long.numberOfLeadingZeros(shifted).toLong()
                        })
                    }
                    return true
                }
                0x0A -> { // VCNT (sz == 0)
                    if (sz != 0) return false
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), 8) { x ->
                            Integer.bitCount(x.toInt() and 0xFF).toLong()
                        })
                    }
                    return true
                }
                0x0B -> { // VMVN (sz == 0)
                    if (sz != 0) return false
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, readDBits(vmBase + k).inv())
                    }
                    return true
                }
                else -> return false
            }
            0x1 -> {
                if (b in 0x00..0x07) {
                    if (sz >= 3) return false
                    val esize = 8 shl sz
                    val signShift = 64 - esize
                    val mask = (1L shl esize) - 1L
                    for (k in 0 until numD) {
                        writeDBits(vdBase + k, laneUnaryInt(readDBits(vmBase + k), esize) { x ->
                            val xs = (x shl signShift) shr signShift
                            when (b) {
                                0x00 -> if (xs > 0L) mask else 0L // VCGT #0
                                0x01 -> if (xs >= 0L) mask else 0L // VCGE #0
                                0x02 -> if (xs == 0L) mask else 0L // VCEQ #0
                                0x03 -> if (xs <= 0L) mask else 0L // VCLE #0
                                0x04 -> if (xs < 0L) mask else 0L // VCLT #0
                                0x06 -> abs(xs) // VABS
                                0x07 -> -xs // VNEG
                                else -> return false
                            }
                        })
                    }
                    return true
                }
                if (sz == 2 && b in listOf(0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0E, 0x0F)) {
                    for (k in 0 until numD) {
                        val src = readDBits(vmBase + k)
                        val lo = Float.fromBits(src.toInt())
                        val hi = Float.fromBits((src ushr 32).toInt())
                        fun evalF(v: Float): Long = when (b) {
                            0x08 -> if (v > 0f) 0xFFFFFFFFL else 0L
                            0x09 -> if (v >= 0f) 0xFFFFFFFFL else 0L
                            0x0A -> if (v == 0f) 0xFFFFFFFFL else 0L
                            0x0B -> if (v <= 0f) 0xFFFFFFFFL else 0L
                            0x0C -> if (v < 0f) 0xFFFFFFFFL else 0L
                            0x0E -> abs(v).toRawBits().toLong() and 0xFFFFFFFFL
                            0x0F -> (-v).toRawBits().toLong() and 0xFFFFFFFFL
                            else -> 0L
                        }
                        writeDBits(vdBase + k, (evalF(hi) shl 32) or evalF(lo))
                    }
                    return true
                }
                return false
            }
            0x2 -> when (b) {
                0x00 -> { // VSWP (sz == 0)
                    if (sz != 0) return false
                    for (k in 0 until numD) {
                        val aVal = readDBits(vdBase + k)
                        val bVal = readDBits(vmBase + k)
                        writeDBits(vdBase + k, bVal)
                        writeDBits(vmBase + k, aVal)
                    }
                    return true
                }
                0x01, 0x02, 0x03 -> { // VTRN (1), VUZP (2), VZIP (3)
                    if (sz >= 3) return false
                    val esize = 8 shl sz
                    val elemsPerReg = (64 / esize) * numD
                    val mask = (1L shl esize) - 1L
                    val dElems = LongArray(elemsPerReg)
                    val mElems = LongArray(elemsPerReg)
                    val perD = 64 / esize
                    for (k in 0 until numD) {
                        val dv = readDBits(vdBase + k)
                        val mv = readDBits(vmBase + k)
                        for (i in 0 until perD) {
                            dElems[k * perD + i] = (dv ushr (i * esize)) and mask
                            mElems[k * perD + i] = (mv ushr (i * esize)) and mask
                        }
                    }
                    val outD = LongArray(elemsPerReg)
                    val outM = LongArray(elemsPerReg)
                    when (b) {
                        0x01 -> { // VTRN
                            var i = 0
                            while (i < elemsPerReg) {
                                outD[i] = dElems[i]
                                outD[i + 1] = mElems[i]
                                outM[i] = dElems[i + 1]
                                outM[i + 1] = mElems[i + 1]
                                i += 2
                            }
                        }
                        0x02 -> { // VUZP
                            val half = elemsPerReg / 2
                            for (i in 0 until half) {
                                outD[i] = dElems[i * 2]
                                outD[half + i] = mElems[i * 2]
                                outM[i] = dElems[i * 2 + 1]
                                outM[half + i] = mElems[i * 2 + 1]
                            }
                        }
                        0x03 -> { // VZIP
                            val half = elemsPerReg / 2
                            for (i in 0 until half) {
                                outD[i * 2] = dElems[i]
                                outD[i * 2 + 1] = mElems[i]
                                outM[i * 2] = dElems[half + i]
                                outM[i * 2 + 1] = mElems[half + i]
                            }
                        }
                    }
                    for (k in 0 until numD) {
                        var dv = 0L
                        var mv = 0L
                        for (i in 0 until perD) {
                            dv = dv or ((outD[k * perD + i] and mask) shl (i * esize))
                            mv = mv or ((outM[k * perD + i] and mask) shl (i * esize))
                        }
                        writeDBits(vdBase + k, dv)
                        writeDBits(vmBase + k, mv)
                    }
                    return true
                }
                0x04 -> { // VMOVN (q == 0, sz < 3)
                    if (qBit != 0 || sz >= 3) return false
                    val dstEsize = 8 shl sz
                    val srcEsize = dstEsize * 2
                    val dstMask = (1L shl dstEsize) - 1L
                    val qmBase = vm and 0x1E
                    var out = 0L
                    var outPos = 0
                    for (k in 0 until 2) {
                        val srcWord = readDBits(qmBase + k)
                        var inPos = 0
                        while (inPos < 64) {
                            val elem = (srcWord ushr inPos) and dstMask
                            out = out or (elem shl outPos)
                            inPos += srcEsize
                            outPos += dstEsize
                        }
                    }
                    writeDBits(vd, out)
                    return true
                }
                else -> return false
            }
            0x3 -> {
                if (sz == 2 && b in 0x0C..0x0F) { // VCVT f32 <-> s32/u32
                    for (k in 0 until numD) {
                        val src = readDBits(vmBase + k)
                        val loRaw = src.toInt()
                        val hiRaw = (src ushr 32).toInt()
                        fun cvt(raw: Int): Long = when (b) {
                            0x0C -> raw.toFloat().toRawBits().toLong() and 0xFFFFFFFFL // F32.S32
                            0x0D -> (raw.toLong() and 0xFFFFFFFFL).toFloat().toRawBits().toLong() and 0xFFFFFFFFL // F32.U32
                            0x0E -> {
                                val f = Float.fromBits(raw)
                                val r = if (f.isNaN()) 0 else f.toInt()
                                r.toLong() and 0xFFFFFFFFL
                            } // S32.F32
                            0x0F -> {
                                val f = Float.fromBits(raw)
                                val r = if (f.isNaN() || f <= 0f) 0L else f.toLong().coerceIn(0L, 0xFFFFFFFFL)
                                r and 0xFFFFFFFFL
                            } // U32.F32
                            else -> 0L
                        }
                        writeDBits(vdBase + k, (cvt(hiRaw) shl 32) or cvt(loRaw))
                    }
                    return true
                }
                return false
            }
            else -> return false
        }
    }

    /**
     * Executes NEON element load/store (`VLD1`/`VST1`, `VLD2`/`VST2`, `VLD4`/`VST4`,
     * single-element lane load/store, and all-lane `VLD1 {Dd[]}`, Thumb-2 `0xF900..0xF9FF`
     * or ARM32 `0xF400..0xF4FF`).
     */
    fun tryExecuteNeonLoadStore(cpu: ArmCpu, address: Int, instruction: Int): Boolean {
        val isSingle = (instruction and (1 shl 23)) != 0
        val isLoad = (instruction and (1 shl 21)) != 0
        val dBit = (instruction ushr 22) and 1
        val rn = (instruction ushr 16) and 0xF
        val vdRaw = (instruction ushr 12) and 0xF
        val rm = instruction and 0xF
        val vd = (dBit shl 4) or vdRaw
        val base = cpu.readReg(rn)

        if (isSingle) {
            val opc = (instruction ushr 8) and 0xF
            // VLD1 (single element to all lanes): isLoad && opc == 0xC
            if (isLoad && opc == 0xC) {
                val sz = (instruction ushr 6) and 0x3
                if (sz >= 3) return false
                val esize = 8 shl sz
                val ebytes = esize / 8
                val tBit = (instruction ushr 5) and 1
                val regs = if (tBit == 1) 2 else 1
                val elem = readMemElem(cpu, base, ebytes)
                var replicated = 0L
                var pos = 0
                while (pos < 64) {
                    replicated = replicated or (elem shl pos)
                    pos += esize
                }
                for (r in 0 until regs) writeDBits((vd + r) and 31, replicated)
                if (rm != 15) {
                    val inc = if (rm == 13) ebytes else cpu.readReg(rm)
                    cpu.writeReg(rn, base + inc)
                }
                return true
            }

            // VLD1 / VST1 (single element to/from one lane): opc in {0x0, 0x4, 0x8}
            val sizeCode = (instruction ushr 10) and 0x3
            val structBits = (instruction ushr 8) and 0x3
            if (structBits != 0 || sizeCode >= 3) return false
            val esize = 8 shl sizeCode
            val ebytes = esize / 8
            val indexAlign = (instruction ushr 4) and 0xF
            val lane = when (sizeCode) {
                0 -> indexAlign ushr 1
                1 -> indexAlign ushr 2
                else -> indexAlign ushr 3
            }
            val shift = lane * esize
            val mask = (1L shl esize) - 1L
            if (isLoad) {
                val elem = readMemElem(cpu, base, ebytes)
                val cur = readDBits(vd)
                writeDBits(vd, (cur and (mask shl shift).inv()) or ((elem and mask) shl shift))
            } else {
                val elem = (readDBits(vd) ushr shift) and mask
                writeMemElem(cpu, base, ebytes, elem)
            }
            if (rm != 15) {
                val inc = if (rm == 13) ebytes else cpu.readReg(rm)
                cpu.writeReg(rn, base + inc)
            }
            return true
        }

        val type = (instruction ushr 8) and 0xF
        val sz = (instruction ushr 6) and 0x3

        // VLD1 / VST1 multiple structures: type 0x7 (1 reg), 0xA (2 regs), 0x6 (3 regs), 0x2 (4 regs)
        val vld1Regs = when (type) {
            0x7 -> 1
            0xA -> 2
            0x6 -> 3
            0x2 -> 4
            else -> 0
        }
        if (vld1Regs > 0) {
            var ptr = base
            for (r in 0 until vld1Regs) {
                val regIdx = (vd + r) and 31
                if (isLoad) {
                    val lo = cpu.memory.readU32(ptr).toLong() and 0xFFFFFFFFL
                    val hi = cpu.memory.readU32(ptr + 4).toLong() and 0xFFFFFFFFL
                    writeDBits(regIdx, (hi shl 32) or lo)
                } else {
                    val bits = readDBits(regIdx)
                    cpu.memory.writeU32(ptr, bits.toInt())
                    cpu.memory.writeU32(ptr + 4, (bits ushr 32).toInt())
                }
                ptr += 8
            }
            if (rm != 15) {
                val inc = if (rm == 13) vld1Regs * 8 else cpu.readReg(rm)
                cpu.writeReg(rn, base + inc)
            }
            return true
        }

        // VLD2 / VST2 interleaved: type 0x8 (inc=1, 2 regs), 0x9 (inc=2, 2 regs), 0x3 (4 regs)
        if ((type == 0x8 || type == 0x9 || type == 0x3) && sz < 3) {
            val esize = 8 shl sz
            val ebytes = esize / 8
            val lanesPerD = 64 / esize
            val mask = (1L shl esize) - 1L
            val incStep = if (type == 0x9) 2 else 1
            val groups = if (type == 0x3) 2 else 1
            var ptr = base
            for (g in 0 until groups) {
                val d0 = (vd + g) and 31
                val d1 = (vd + g + (if (type == 0x3) 2 else incStep)) and 31
                if (isLoad) {
                    var v0 = 0L
                    var v1 = 0L
                    for (i in 0 until lanesPerD) {
                        val e0 = readMemElem(cpu, ptr, ebytes) and mask
                        ptr += ebytes
                        val e1 = readMemElem(cpu, ptr, ebytes) and mask
                        ptr += ebytes
                        v0 = v0 or (e0 shl (i * esize))
                        v1 = v1 or (e1 shl (i * esize))
                    }
                    writeDBits(d0, v0)
                    writeDBits(d1, v1)
                } else {
                    val v0 = readDBits(d0)
                    val v1 = readDBits(d1)
                    for (i in 0 until lanesPerD) {
                        writeMemElem(cpu, ptr, ebytes, (v0 ushr (i * esize)) and mask)
                        ptr += ebytes
                        writeMemElem(cpu, ptr, ebytes, (v1 ushr (i * esize)) and mask)
                        ptr += ebytes
                    }
                }
            }
            if (rm != 15) {
                val inc = if (rm == 13) groups * 16 else cpu.readReg(rm)
                cpu.writeReg(rn, base + inc)
            }
            return true
        }

        // VLD4 / VST4 interleaved: type 0x0 (inc=1, 4 regs), 0x1 (inc=2, 4 regs)
        if ((type == 0x0 || type == 0x1) && sz < 3) {
            val esize = 8 shl sz
            val ebytes = esize / 8
            val lanesPerD = 64 / esize
            val mask = (1L shl esize) - 1L
            val step = if (type == 0x1) 2 else 1
            val dRegs = IntArray(4) { (vd + it * step) and 31 }
            var ptr = base
            if (isLoad) {
                val vals = LongArray(4)
                for (i in 0 until lanesPerD) {
                    for (r in 0 until 4) {
                        val e = readMemElem(cpu, ptr, ebytes) and mask
                        ptr += ebytes
                        vals[r] = vals[r] or (e shl (i * esize))
                    }
                }
                for (r in 0 until 4) writeDBits(dRegs[r], vals[r])
            } else {
                val vals = LongArray(4) { readDBits(dRegs[it]) }
                for (i in 0 until lanesPerD) {
                    for (r in 0 until 4) {
                        writeMemElem(cpu, ptr, ebytes, (vals[r] ushr (i * esize)) and mask)
                        ptr += ebytes
                    }
                }
            }
            if (rm != 15) {
                val inc = if (rm == 13) 32 else cpu.readReg(rm)
                cpu.writeReg(rn, base + inc)
            }
            return true
        }

        return false
    }

    private fun readMemElem(cpu: ArmCpu, addr: Int, ebytes: Int): Long = when (ebytes) {
        1 -> cpu.memory.readU8(addr).toLong() and 0xFFL
        2 -> cpu.memory.readU16(addr).toLong() and 0xFFFFL
        else -> cpu.memory.readU32(addr).toLong() and 0xFFFFFFFFL
    }

    private fun writeMemElem(cpu: ArmCpu, addr: Int, ebytes: Int, value: Long) {
        when (ebytes) {
            1 -> cpu.memory.writeU8(addr, value.toInt() and 0xFF)
            2 -> cpu.memory.writeU16(addr, value.toInt() and 0xFFFF)
            else -> cpu.memory.writeU32(addr, value.toInt())
        }
    }

    private fun executeVldrVstr(cpu: ArmCpu, instruction: Int, isDouble: Boolean) {
        val add = (instruction and (1 shl 23)) != 0
        val dBit = (instruction ushr 22) and 1
        val load = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val vdRaw = (instruction ushr 12) and 0xF
        val imm = (instruction and 0xFF) shl 2
        val base = if (rn == 15) (cpu.readReg(15) and 0xFFFFFFFC.toInt()) else cpu.readReg(rn)
        val addr = if (add) base + imm else base - imm

        if (isDouble) {
            val dn = (dBit shl 4) or vdRaw
            if (load) {
                val lo = cpu.memory.readU32(addr).toLong() and 0xFFFFFFFFL
                val hi = cpu.memory.readU32(addr + 4).toLong() and 0xFFFFFFFFL
                writeDBits(dn, (hi shl 32) or lo)
            } else {
                val bits = readDBits(dn)
                cpu.memory.writeU32(addr, bits.toInt())
                cpu.memory.writeU32(addr + 4, (bits ushr 32).toInt())
            }
        } else {
            val sn = (vdRaw shl 1) or dBit
            if (load) {
                sRegs[sn] = cpu.memory.readU32(addr)
            } else {
                cpu.memory.writeU32(addr, sRegs[sn])
            }
        }
    }

    private fun executeVldmVstm(cpu: ArmCpu, instruction: Int, isDouble: Boolean) {
        val add = (instruction and (1 shl 23)) != 0 // U=1 -> IA, U=0 -> DB
        val dBit = (instruction ushr 22) and 1
        val writeBack = (instruction and (1 shl 21)) != 0
        val load = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val vdRaw = (instruction ushr 12) and 0xF
        val imm8 = instruction and 0xFF
        val byteLen = imm8 shl 2
        val base = cpu.readReg(rn)
        var addr = if (add) base else base - byteLen
        val finalRn = if (add) base + byteLen else base - byteLen

        if (isDouble) {
            val startD = (dBit shl 4) or vdRaw
            val regCount = imm8 ushr 1
            for (i in 0 until regCount) {
                val dn = (startD + i) and 31
                if (load) {
                    val lo = cpu.memory.readU32(addr).toLong() and 0xFFFFFFFFL
                    val hi = cpu.memory.readU32(addr + 4).toLong() and 0xFFFFFFFFL
                    writeDBits(dn, (hi shl 32) or lo)
                } else {
                    val bits = readDBits(dn)
                    cpu.memory.writeU32(addr, bits.toInt())
                    cpu.memory.writeU32(addr + 4, (bits ushr 32).toInt())
                }
                addr += 8
            }
        } else {
            val startS = (vdRaw shl 1) or dBit
            for (i in 0 until imm8) {
                val sn = (startS + i) and 31
                if (load) {
                    sRegs[sn] = cpu.memory.readU32(addr)
                } else {
                    cpu.memory.writeU32(addr, sRegs[sn])
                }
                addr += 4
            }
        }
        if (writeBack) {
            cpu.writeReg(rn, finalRn)
        }
    }

    private fun executeDataProcessing(instruction: Int, isDouble: Boolean): Boolean {
        val dBit = (instruction ushr 22) and 1
        val opc1NoD = ((instruction ushr 20) and 0xB) // bits[23,21,20]
        val vnRaw = (instruction ushr 16) and 0xF
        val vdRaw = (instruction ushr 12) and 0xF
        val nBit = (instruction ushr 7) and 1
        val opc3 = (instruction ushr 6) and 1
        val mBit = (instruction ushr 5) and 1
        val vmRaw = instruction and 0xF

        val vd = if (isDouble) (dBit shl 4) or vdRaw else (vdRaw shl 1) or dBit
        val vn = if (isDouble) (nBit shl 4) or vnRaw else (vnRaw shl 1) or nBit
        val vm = if (isDouble) (mBit shl 4) or vmRaw else (vmRaw shl 1) or mBit

        // VMLA (opc1NoD == 0x0, opc3 == 0) / VMLS (opc1NoD == 0x0, opc3 == 1)
        if (opc1NoD == 0x0) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, readD(vd) + readD(vn) * readD(vm)) else writeS(vd, readS(vd) + readS(vn) * readS(vm))
            } else {
                if (isDouble) writeD(vd, readD(vd) - readD(vn) * readD(vm)) else writeS(vd, readS(vd) - readS(vn) * readS(vm))
            }
            return true
        }
        // VNMLS (opc1NoD == 0x1, opc3 == 0) / VNMLA (opc1NoD == 0x1, opc3 == 1)
        if (opc1NoD == 0x1) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, -readD(vd) + readD(vn) * readD(vm)) else writeS(vd, -readS(vd) + readS(vn) * readS(vm))
            } else {
                if (isDouble) writeD(vd, -readD(vd) - readD(vn) * readD(vm)) else writeS(vd, -readS(vd) - readS(vn) * readS(vm))
            }
            return true
        }
        // VMUL (opc1NoD == 0x2, opc3 == 0) / VNMUL (opc1NoD == 0x2, opc3 == 1)
        if (opc1NoD == 0x2) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, readD(vn) * readD(vm)) else writeS(vd, readS(vn) * readS(vm))
            } else {
                if (isDouble) writeD(vd, -(readD(vn) * readD(vm))) else writeS(vd, -(readS(vn) * readS(vm)))
            }
            return true
        }
        // VADD (opc1NoD == 0x3, opc3 == 0) / VSUB (opc1NoD == 0x3, opc3 == 1)
        if (opc1NoD == 0x3) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, readD(vn) + readD(vm)) else writeS(vd, readS(vn) + readS(vm))
            } else {
                if (isDouble) writeD(vd, readD(vn) - readD(vm)) else writeS(vd, readS(vn) - readS(vm))
            }
            return true
        }
        // VDIV (opc1NoD == 0x8, opc3 == 0)
        if (opc1NoD == 0x8 && opc3 == 0) {
            if (isDouble) writeD(vd, readD(vn) / readD(vm)) else writeS(vd, readS(vn) / readS(vm))
            return true
        }
        // VFNMA / VFNMS (opc1NoD == 0x9)
        if (opc1NoD == 0x9) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, -readD(vd) + readD(vn) * readD(vm)) else writeS(vd, -readS(vd) + readS(vn) * readS(vm))
            } else {
                if (isDouble) writeD(vd, -readD(vd) - readD(vn) * readD(vm)) else writeS(vd, -readS(vd) - readS(vn) * readS(vm))
            }
            return true
        }
        // VFMA / VFMS (opc1NoD == 0xA)
        if (opc1NoD == 0xA) {
            if (opc3 == 0) {
                if (isDouble) writeD(vd, readD(vd) + readD(vn) * readD(vm)) else writeS(vd, readS(vd) + readS(vn) * readS(vm))
            } else {
                if (isDouble) writeD(vd, readD(vd) - readD(vn) * readD(vm)) else writeS(vd, readS(vd) - readS(vn) * readS(vm))
            }
            return true
        }

        // Unary / Convert / Compare / VMOV immediate group (opc1NoD == 0b1011)
        if (opc1NoD == 0xB) {
            // VMOV (VFP immediate): bit[7:4] == 0b0000
            if ((instruction and 0xF0) == 0) {
                val imm8 = (vnRaw shl 4) or vmRaw
                if (isDouble) {
                    writeDBits(vd, vfpExpandImm64(imm8))
                } else {
                    writeSBits(vd, vfpExpandImm32(imm8))
                }
                return true
            }
            when (vnRaw) {
                0x0 -> {
                    if (opc3 == 0) { // VMOV (register)
                        if (isDouble) writeD(vd, readD(vm)) else writeS(vd, readS(vm))
                        return true
                    } else { // VABS
                        if (isDouble) writeD(vd, abs(readD(vm))) else writeS(vd, abs(readS(vm)))
                        return true
                    }
                }
                0x1 -> {
                    if (opc3 == 0) { // VNEG
                        if (isDouble) writeD(vd, -readD(vm)) else writeS(vd, -readS(vm))
                        return true
                    } else { // VSQRT
                        if (isDouble) writeD(vd, sqrt(readD(vm))) else writeS(vd, sqrt(readS(vm)))
                        return true
                    }
                }
                0x4, 0x5 -> { // VCMP / VCMPE
                    val compareZero = (vnRaw == 0x5)
                    if (isDouble) {
                        val a = readD(vd)
                        val b = if (compareZero) 0.0 else readD(vm)
                        setCompareFlags(a, b)
                    } else {
                        val a = readS(vd).toDouble()
                        val b = if (compareZero) 0.0 else readS(vm).toDouble()
                        setCompareFlags(a, b)
                    }
                    return true
                }
                0x7 -> { // VCVT between double and single
                    if (opc3 == 1) {
                        if (isDouble) {
                            val sd = (vdRaw shl 1) or dBit
                            writeS(sd, readD(vm).toFloat())
                        } else {
                            val dd = (dBit shl 4) or vdRaw
                            writeD(dd, readS(vm).toDouble())
                        }
                        return true
                    }
                }
                0x8 -> { // VCVT from integer (S32/U32) to floating-point
                    val signed = (nBit == 1)
                    val sm = (vmRaw shl 1) or mBit
                    val intBits = sRegs[sm]
                    val fVal = if (signed) intBits.toDouble() else (intBits.toLong() and 0xFFFFFFFFL).toDouble()
                    if (isDouble) writeD(vd, fVal) else writeS(vd, fVal.toFloat())
                    return true
                }
                0xC, 0xD -> { // VCVT from floating-point to integer (0xC = U32, 0xD = S32)
                    val sd = (vdRaw shl 1) or dBit
                    val fVal = if (isDouble) readD(vm) else readS(vm).toDouble()
                    val intResult = if (vnRaw == 0xD) {
                        fVal.toInt()
                    } else {
                        fVal.toLong().coerceIn(0L, 0xFFFFFFFFL).toInt()
                    }
                    sRegs[sd] = intResult
                    return true
                }
            }
        }
        return false
    }

    private fun vfpExpandImm32(imm8: Int): Int {
        val sign = (imm8 ushr 7) and 1
        val b = (imm8 ushr 6) and 1
        val notB = b xor 1
        val exp = (notB shl 7) or (if (b != 0) 0x7C else 0) or ((imm8 ushr 4) and 0x3)
        val frac = (imm8 and 0xF) shl 19
        return (sign shl 31) or (exp shl 23) or frac
    }

    private fun vfpExpandImm64(imm8: Int): Long {
        val sign = ((imm8 ushr 7) and 1).toLong()
        val b = (imm8 ushr 6) and 1
        val notB = (b xor 1).toLong()
        val exp = (notB shl 10) or (if (b != 0) 0x3FCL else 0L) or ((imm8 ushr 4) and 0x3).toLong()
        val frac = (imm8 and 0xF).toLong() shl 48
        return (sign shl 63) or (exp shl 52) or frac
    }

    private fun expandNeonModifiedImm(op: Int, cmode: Int, imm8: Int): Long {
        val b = imm8.toLong() and 0xFFL
        return when (cmode) {
            0x0, 0x1 -> (b shl 32) or b
            0x2, 0x3 -> ((b shl 8) shl 32) or (b shl 8)
            0x4, 0x5 -> ((b shl 16) shl 32) or (b shl 16)
            0x6, 0x7 -> ((b shl 24) shl 32) or (b shl 24)
            0x8, 0x9 -> (b shl 48) or (b shl 32) or (b shl 16) or b
            0xA, 0xB -> (b shl 56) or (b shl 40) or (b shl 24) or (b shl 8)
            0xC -> {
                val w = (b shl 8) or 0xFFL
                (w shl 32) or w
            }
            0xD -> {
                val w = (b shl 16) or 0xFFFFL
                (w shl 32) or w
            }
            0xE -> {
                if (op == 0) {
                    var v = 0L
                    for (i in 0 until 8) v = v or (b shl (i * 8))
                    v
                } else {
                    var v = 0L
                    for (i in 0 until 8) {
                        if (((imm8 ushr i) and 1) != 0) v = v or (0xFFL shl (i * 8))
                    }
                    v
                }
            }
            else -> {
                val w = vfpExpandImm32(imm8).toLong() and 0xFFFFFFFFL
                (w shl 32) or w
            }
        }
    }

    private inline fun laneUnaryInt(a: Long, esize: Int, fn: (Long) -> Long): Long {
        if (esize == 64) return fn(a)
        val mask = (1L shl esize) - 1L
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val x = (a ushr pos) and mask
            res = res or ((fn(x) and mask) shl pos)
            pos += esize
        }
        return res
    }

    private inline fun laneOpInt(a: Long, b: Long, esize: Int, fn: (Long, Long) -> Long): Long {
        if (esize == 64) return fn(a, b)
        val mask = (1L shl esize) - 1L
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val x = (a ushr pos) and mask
            val y = (b ushr pos) and mask
            res = res or ((fn(x, y) and mask) shl pos)
            pos += esize
        }
        return res
    }

    private inline fun laneOpInt3(c: Long, a: Long, b: Long, esize: Int, fn: (Long, Long, Long) -> Long): Long {
        val mask = (1L shl esize) - 1L
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val z = (c ushr pos) and mask
            val x = (a ushr pos) and mask
            val y = (b ushr pos) and mask
            res = res or ((fn(z, x, y) and mask) shl pos)
            pos += esize
        }
        return res
    }

    private fun laneHalvingAddSub(a: Long, b: Long, esize: Int, isSub: Boolean, unsigned: Boolean): Long {
        val mask = (1L shl esize) - 1L
        val signShift = 64 - esize
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val xu = (a ushr pos) and mask
            val yu = (b ushr pos) and mask
            val out = if (unsigned) {
                val r = if (isSub) xu - yu else xu + yu
                (r shr 1) and mask
            } else {
                val xs = (xu shl signShift) shr signShift
                val ys = (yu shl signShift) shr signShift
                val r = if (isSub) xs - ys else xs + ys
                (r shr 1) and mask
            }
            res = res or (out shl pos)
            pos += esize
        }
        return res
    }

    private fun laneSaturatingAddSub(a: Long, b: Long, esize: Int, isSub: Boolean, unsigned: Boolean): Long {
        if (esize == 64) {
            return if (unsigned) {
                if (isSub) {
                    if (java.lang.Long.compareUnsigned(a, b) < 0) 0L else a - b
                } else {
                    val sum = a + b
                    if (java.lang.Long.compareUnsigned(sum, a) < 0) -1L else sum
                }
            } else {
                val r = if (isSub) a - b else a + b
                val overflow = if (isSub) ((a xor b) and (a xor r)) < 0L else ((a xor r) and (b xor r)) < 0L
                if (!overflow) r else if (a < 0L) Long.MIN_VALUE else Long.MAX_VALUE
            }
        }
        val mask = (1L shl esize) - 1L
        val signShift = 64 - esize
        val sMin = -(1L shl (esize - 1))
        val sMax = (1L shl (esize - 1)) - 1L
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val xu = (a ushr pos) and mask
            val yu = (b ushr pos) and mask
            val sat = if (unsigned) {
                val r = if (isSub) xu - yu else xu + yu
                r.coerceIn(0L, mask)
            } else {
                val xs = (xu shl signShift) shr signShift
                val ys = (yu shl signShift) shr signShift
                val r = if (isSub) xs - ys else xs + ys
                r.coerceIn(sMin, sMax) and mask
            }
            res = res or (sat shl pos)
            pos += esize
        }
        return res
    }

    private fun laneVarShift(src: Long, shiftReg: Long, esize: Int, unsigned: Boolean): Long {
        val mask = if (esize == 64) -1L else (1L shl esize) - 1L
        val signShift = 64 - esize
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val x = (src ushr pos) and mask
            val amt = ((shiftReg ushr pos) and 0xFFL).toByte().toInt()
            val shifted = when {
                amt >= esize -> 0L
                amt >= 0 -> (x shl amt) and mask
                -amt >= esize -> if (unsigned) 0L else (((x shl signShift) shr signShift) shr 63) and mask
                else -> {
                    val r = -amt
                    if (unsigned) (x ushr r) and mask else (((x shl signShift) shr signShift) shr r) and mask
                }
            }
            res = res or (shifted shl pos)
            pos += esize
        }
        return res
    }

    private fun pairwiseAddInt(a: Long, b: Long, esize: Int): Long {
        val mask = (1L shl esize) - 1L
        val perD = 64 / esize
        val half = perD / 2
        var res = 0L
        for (i in 0 until half) {
            val x0 = (a ushr (i * 2 * esize)) and mask
            val x1 = (a ushr ((i * 2 + 1) * esize)) and mask
            val sumA = (x0 + x1) and mask
            res = res or (sumA shl (i * esize))

            val y0 = (b ushr (i * 2 * esize)) and mask
            val y1 = (b ushr ((i * 2 + 1) * esize)) and mask
            val sumB = (y0 + y1) and mask
            res = res or (sumB shl ((half + i) * esize))
        }
        return res
    }

    private fun reverseLanes(src: Long, esize: Int, groupSize: Int): Long {
        val mask = (1L shl esize) - 1L
        val lanesPerGroup = groupSize / esize
        var res = 0L
        var gStart = 0
        while (gStart < 64) {
            for (i in 0 until lanesPerGroup) {
                val lane = (src ushr (gStart + i * esize)) and mask
                val dstPos = gStart + (lanesPerGroup - 1 - i) * esize
                res = res or (lane shl dstPos)
            }
            gStart += groupSize
        }
        return res
    }

    private fun laneMinMaxInt(a: Long, b: Long, esize: Int, isMin: Boolean, unsigned: Boolean): Long {
        val mask = (1L shl esize) - 1L
        val signShift = 64 - esize
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val xu = (a ushr pos) and mask
            val yu = (b ushr pos) and mask
            val pick = if (unsigned) {
                if (isMin) min(xu, yu) else max(xu, yu)
            } else {
                val xs = (xu shl signShift) shr signShift
                val ys = (yu shl signShift) shr signShift
                (if (isMin) min(xs, ys) else max(xs, ys)) and mask
            }
            res = res or (pick shl pos)
            pos += esize
        }
        return res
    }

    private fun laneCmpIntSignedness(a: Long, b: Long, esize: Int, isGe: Boolean, unsigned: Boolean): Long {
        val mask = (1L shl esize) - 1L
        val signShift = 64 - esize
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val xu = (a ushr pos) and mask
            val yu = (b ushr pos) and mask
            val pass = if (unsigned) {
                if (isGe) xu >= yu else xu > yu
            } else {
                val xs = (xu shl signShift) shr signShift
                val ys = (yu shl signShift) shr signShift
                if (isGe) xs >= ys else xs > ys
            }
            if (pass) res = res or (mask shl pos)
            pos += esize
        }
        return res
    }

    private inline fun laneCmpInt(a: Long, b: Long, esize: Int, pred: (Long, Long) -> Boolean): Long {
        val mask = (1L shl esize) - 1L
        var res = 0L
        var pos = 0
        while (pos < 64) {
            val x = (a ushr pos) and mask
            val y = (b ushr pos) and mask
            if (pred(x, y)) res = res or (mask shl pos)
            pos += esize
        }
        return res
    }

    private fun setCompareFlags(a: Double, b: Double) {
        val nzcv = when {
            a.isNaN() || b.isNaN() -> ArmCpu.C_BIT or ArmCpu.V_BIT
            a == b -> ArmCpu.Z_BIT or ArmCpu.C_BIT
            a < b -> ArmCpu.N_BIT
            else -> ArmCpu.C_BIT
        }
        fpscr = (fpscr and 0x0FFFFFFF) or nzcv
    }

    companion object {
        internal fun decodeNeonShiftImm(lBit: Int, imm6: Int): Pair<Int, Int>? = when {
            lBit == 1 -> 64 to imm6
            (imm6 and 0x20) != 0 -> 32 to (imm6 and 0x1F)
            (imm6 and 0x10) != 0 -> 16 to (imm6 and 0x0F)
            (imm6 and 0x08) != 0 -> 8 to (imm6 and 0x07)
            else -> null
        }

        /**
         * Exact static predicate matching [tryExecuteNeon]. Used by [ArmInstructionScanner]
         * so static instruction audits accurately distinguish implemented NEON encodings
         * from genuinely unimplemented ones.
         */
        fun isNeonSupported(instruction: Int): Boolean {
            val isThumbEncoding = ((instruction ushr 24) and 0xEF) == 0xEF
            val u = if (isThumbEncoding) (instruction ushr 28) and 1 else (instruction ushr 24) and 1
            val size = (instruction ushr 20) and 0x3
            val opc = (instruction ushr 8) and 0xF
            val qBit = (instruction ushr 6) and 1
            val bit4 = (instruction ushr 4) and 1

            // 1. Modified immediate
            if ((instruction and 0x00B80090) == 0x00800010) return true

            // 2. Shift by immediate
            if ((instruction and 0x00800010) == 0x00800010 && (instruction and 0x00380080) != 0) {
                val lBit = (instruction ushr 7) and 1
                val imm6 = (instruction ushr 16) and 0x3F
                decodeNeonShiftImm(lBit, imm6) ?: return false
                return when (opc) {
                    0x0, 0x1, 0x2, 0x5 -> true
                    0x4 -> u == 1
                    0x8 -> u == 0 && qBit == 0 && lBit == 0
                    0xA -> qBit == 0 && lBit == 0
                    else -> false
                }
            }

            // 3. Three registers of the same length
            if ((instruction and 0x00800000) == 0) {
                if (opc == 0x0 && ((bit4 == 0 && size < 3) || bit4 == 1)) return true
                if (opc == 0x1 && bit4 == 1) return true
                if (opc == 0x2 && ((bit4 == 0 && size < 3) || bit4 == 1)) return true
                if (opc == 0x3 && size < 3) return true
                if (opc == 0x4 && bit4 == 0) return true
                if (opc == 0x6 && size < 3) return true
                if (opc == 0x7 && bit4 == 0 && size < 3) return true
                if (opc == 0x8 && (bit4 == 0 || size < 3)) return true
                if (opc == 0x9 && size < 3) return true
                if (opc == 0xB && bit4 == 1 && u == 0 && qBit == 0 && size < 3) return true
                if (opc == 0xD && bit4 == 0 && u == 0 && (size == 0 || size == 2)) return true
                if (opc == 0xD && bit4 == 0 && u == 1 && size == 0 && qBit == 0) return true
                if (opc == 0xD && bit4 == 1 && (size == 0 || size == 2)) return true
                if (opc == 0xE && bit4 == 0 && ((u == 0 && size == 0) || (u == 1 && (size == 0 || size == 2)))) return true
                if (opc == 0xF && bit4 == 0 && u == 0 && (size == 0 || size == 2)) return true
                return false
            }

            // 4. VEXT
            if ((instruction and 0x00B00010) == 0x00B00000 && u == 0) {
                val totalBytes = if (qBit == 1) 16 else 8
                return opc < totalBytes
            }

            // 5. VDUP (scalar)
            if ((instruction and 0x00B00F90) == 0x00B00C00 && u == 1) {
                val imm4 = (instruction ushr 16) and 0xF
                return (imm4 and 1) == 1 || (imm4 and 3) == 2 || (imm4 and 7) == 4
            }

            // 6. 2-register miscellaneous
            if ((instruction and 0x00B00010) == 0x00B00000 && u == 1) {
                val sz = (instruction ushr 18) and 0x3
                val a = (instruction ushr 16) and 0x3
                val b = (instruction ushr 7) and 0x1F
                return when (a) {
                    0x0 -> when (b) {
                        0x00 -> sz < 3
                        0x01 -> sz < 2
                        0x02 -> sz == 0
                        0x09 -> sz < 3
                        0x0A, 0x0B -> sz == 0
                        else -> false
                    }
                    0x1 -> (b in listOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x06, 0x07) && sz < 3) ||
                        (sz == 2 && b in listOf(0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0E, 0x0F))
                    0x2 -> when (b) {
                        0x00 -> sz == 0
                        0x01, 0x02, 0x03 -> sz < 3
                        0x04 -> qBit == 0 && sz < 3
                        else -> false
                    }
                    0x3 -> sz == 2 && b in 0x0C..0x0F
                    else -> false
                }
            }

            return false
        }

        /**
         * Exact static predicate matching [tryExecuteNeonLoadStore].
         */
        fun isNeonLoadStoreSupported(instruction: Int): Boolean {
            val isSingle = (instruction and (1 shl 23)) != 0
            val isLoad = (instruction and (1 shl 21)) != 0
            if (isSingle) {
                val opc = (instruction ushr 8) and 0xF
                if (isLoad && opc == 0xC) {
                    return ((instruction ushr 6) and 0x3) < 3
                }
                val sizeCode = (instruction ushr 10) and 0x3
                val structBits = (instruction ushr 8) and 0x3
                return structBits == 0 && sizeCode < 3
            }
            val type = (instruction ushr 8) and 0xF
            val sz = (instruction ushr 6) and 0x3
            if (type in setOf(0x7, 0xA, 0x6, 0x2)) return true
            if (type in setOf(0x8, 0x9, 0x3, 0x0, 0x1) && sz < 3) return true
            return false
        }
    }
}
