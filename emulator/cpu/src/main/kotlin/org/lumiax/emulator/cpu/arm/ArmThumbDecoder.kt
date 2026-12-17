package org.lumiax.emulator.cpu.arm

import org.lumiax.emulator.memory.GuestMemoryFaultException

/**
 * Thumb (T16) and Thumb-2 (T32) instruction decoder and executor for [ArmCpu].
 *
 * Windows Phone 8 / 8.1 native ARM binaries are compiled almost exclusively in
 * Thumb-2 mode (`IMAGE_FILE_MACHINE_ARMNT`). This decoder handles both 16-bit
 * Thumb instructions, 32-bit Thumb-2 instructions, `IT` conditional blocks,
 * T-bit interworking (`BX`/`BLX`/`POP {pc}`), and VFPv3 coprocessor encodings.
 */
internal object ArmThumbDecoder {

    fun stepThumb(cpu: ArmCpu) {
        val address = cpu.registers[15]
        val hw1 = try {
            cpu.memory.readU16(address, requireExec = true)
        } catch (e: GuestMemoryFaultException) {
            throw ArmEmulationException("Cannot fetch Thumb instruction: ${e.message}", address, 0)
        }

        val top5 = hw1 ushr 11
        val is32Bit = top5 == 0x1D || top5 == 0x1E || top5 == 0x1F
        val stepSize = if (is32Bit) 4 else 2
        val hw2 = if (is32Bit) {
            try {
                cpu.memory.readU16(address + 2, requireExec = true)
            } catch (e: GuestMemoryFaultException) {
                throw ArmEmulationException("Cannot fetch Thumb-2 second halfword: ${e.message}", address + 2, hw1)
            }
        } else {
            0
        }

        cpu.incrementInstructionCount()
        cpu.clearBranched()

        val inItBlock = cpu.inItBlock()
        val shouldExecute = !inItBlock || cpu.itConditionPassed()
        if (inItBlock) {
            cpu.advanceItState()
        }

        if (shouldExecute) {
            if (is32Bit) {
                executeThumb32(cpu, address, hw1, hw2)
            } else {
                executeThumb16(cpu, address, hw1, inItBlock)
            }
        }

        if (!cpu.wasBranched()) {
            cpu.registers[15] = address + stepSize
        }
    }

    // --- 16-bit Thumb (T16) ------------------------------------------------

    private fun executeThumb16(cpu: ArmCpu, address: Int, insn: Int, inItBlock: Boolean) {
        val setFlags = !inItBlock
        when {
            // NOP / YIELD / WFE / WFI / SEV hints (0xBF00..0xBF40, mask == 0)
            (insn and 0xFF0F) == 0xBF00 -> Unit

            // MSVC ARMNT __debugbreak (0xDEFE) / __fastfail (0xDEF9) / BKPT (0xBExx)
            insn == 0xDEFE || insn == 0xDEF9 -> {
                throw ArmEmulationException("MSVC ARMNT trap (0x${insn.toString(16)})", address, insn)
            }
            (insn and 0xFF00) == 0xBE00 -> Unit // Software breakpoint hint

            // IT block (1011 1111 firstcond mask, mask != 0)
            (insn and 0xFF00) == 0xBF00 && (insn and 0xF) != 0 -> {
                cpu.itState = insn and 0xFF
            }

            // Shift by immediate (000 op imm5 Rm Rd)
            (insn and 0xF800) in setOf(0x0000, 0x0800, 0x1000) -> {
                val op = (insn ushr 11) and 0x3
                val imm5 = (insn ushr 6) and 0x1F
                val rm = (insn ushr 3) and 0x7
                val rd = insn and 0x7
                val value = cpu.readReg(rm)
                val (res, cOut) = when (op) {
                    0 -> if (imm5 == 0) value to cpu.carry else (value shl imm5) to (((value ushr (32 - imm5)) and 1) != 0)
                    1 -> if (imm5 == 0) 0 to (value < 0) else (value ushr imm5) to (((value ushr (imm5 - 1)) and 1) != 0)
                    else -> if (imm5 == 0) (value shr 31) to (value < 0) else (value shr imm5) to (((value ushr (imm5 - 1)) and 1) != 0)
                }
                cpu.writeReg(rd, res)
                if (setFlags) {
                    cpu.negative = res < 0
                    cpu.zero = res == 0
                    cpu.carry = cOut
                }
            }

            // ADD / SUB register / 3-bit immediate (00011 opc Rn/imm3 Rn Rd)
            (insn and 0xF800) == 0x1800 -> {
                val isImm = (insn and (1 shl 10)) != 0
                val isSub = (insn and (1 shl 9)) != 0
                val rmOrImm = (insn ushr 6) and 0x7
                val rn = (insn ushr 3) and 0x7
                val rd = insn and 0x7
                val a = cpu.readReg(rn)
                val b = if (isImm) rmOrImm else cpu.readReg(rmOrImm)
                val res = if (isSub) subWithFlags(cpu, a, b, setFlags) else addWithFlags(cpu, a, b, setFlags)
                cpu.writeReg(rd, res)
            }

            // MOV / CMP / ADD / SUB immediate 8-bit (001 op Rd/Rn imm8)
            (insn and 0xE000) == 0x2000 -> {
                val op = (insn ushr 11) and 0x3
                val rd = (insn ushr 8) and 0x7
                val imm8 = insn and 0xFF
                when (op) {
                    0 -> { // MOVS
                        cpu.writeReg(rd, imm8)
                        if (setFlags) { cpu.negative = false; cpu.zero = imm8 == 0 }
                    }
                    1 -> { // CMP (always updates flags)
                        subWithFlags(cpu, cpu.readReg(rd), imm8, updateFlags = true)
                    }
                    2 -> { // ADDS
                        cpu.writeReg(rd, addWithFlags(cpu, cpu.readReg(rd), imm8, setFlags))
                    }
                    3 -> { // SUBS
                        cpu.writeReg(rd, subWithFlags(cpu, cpu.readReg(rd), imm8, setFlags))
                    }
                }
            }

            // ALU data-processing (010000 op Rm Rdn)
            (insn and 0xFC00) == 0x4000 -> {
                val op = (insn ushr 6) and 0xF
                val rm = (insn ushr 3) and 0x7
                val rd = insn and 0x7
                val a = cpu.readReg(rd)
                val b = cpu.readReg(rm)
                var res = a
                var writeBack = true
                when (op) {
                    0x0 -> res = a and b // AND
                    0x1 -> res = a xor b // EOR
                    0x2 -> { // LSL
                        val amt = b and 0xFF
                        res = if (amt >= 32) 0 else a shl amt
                    }
                    0x3 -> { // LSR
                        val amt = b and 0xFF
                        res = if (amt >= 32) 0 else a ushr amt
                    }
                    0x4 -> { // ASR
                        val amt = b and 0xFF
                        res = if (amt >= 32) a shr 31 else a shr amt
                    }
                    0x5 -> { // ADC
                        val c = if (cpu.carry) 1 else 0
                        val sum = (a.toLong() and 0xFFFFFFFFL) + (b.toLong() and 0xFFFFFFFFL) + c
                        res = sum.toInt()
                        if (setFlags) {
                            cpu.carry = sum > 0xFFFFFFFFL
                            cpu.overflow = ((a xor res) and (b xor res)) < 0
                        }
                    }
                    0x6 -> { // SBC
                        val c = if (cpu.carry) 1 else 0
                        res = a - b - (1 - c)
                        if (setFlags) {
                            cpu.carry = (a.toLong() and 0xFFFFFFFFL) >= (b.toLong() and 0xFFFFFFFFL) + (1 - c)
                            cpu.overflow = ((a xor b) and (a xor res)) < 0
                        }
                    }
                    0x7 -> { // ROR
                        val amt = b and 31
                        res = Integer.rotateRight(a, amt)
                    }
                    0x8 -> { res = a and b; writeBack = false } // TST
                    0x9 -> res = subWithFlags(cpu, 0, b, setFlags) // RSB (NEG)
                    0xA -> { subWithFlags(cpu, a, b, updateFlags = true); writeBack = false } // CMP
                    0xB -> { addWithFlags(cpu, a, b, updateFlags = true); writeBack = false } // CMN
                    0xC -> res = a or b // ORR
                    0xD -> res = a * b // MUL
                    0xE -> res = a and b.inv() // BIC
                    0xF -> res = b.inv() // MVN
                }
                if (writeBack) cpu.writeReg(rd, res)
                if (op in setOf(0x0, 0x1, 0x2, 0x3, 0x4, 0x7, 0x8, 0xC, 0xD, 0xE, 0xF) && (setFlags || op == 0x8)) {
                    cpu.negative = res < 0
                    cpu.zero = res == 0
                }
            }

            // Special data processing & BX/BLX (010001 op D Rm Rd)
            (insn and 0xFC00) == 0x4400 -> {
                val op = (insn ushr 8) and 0x3
                val rm = (insn ushr 3) and 0xF
                val rd = ((insn and 0x80) ushr 4) or (insn and 0x7)
                when (op) {
                    0 -> cpu.writeReg(rd, cpu.readReg(rd) + cpu.readReg(rm)) // ADD high
                    1 -> subWithFlags(cpu, cpu.readReg(rd), cpu.readReg(rm), updateFlags = true) // CMP high
                    2 -> cpu.writeReg(rd, cpu.readReg(rm)) // MOV high
                    3 -> { // BX / BLX
                        val link = (insn and 0x80) != 0
                        val target = cpu.readReg(rm)
                        if (link) cpu.registers[14] = (address + 2) or 1
                        cpu.branchExchangeTarget(target)
                    }
                }
            }

            // PC-relative LDR (01001 Rt imm8)
            (insn and 0xF800) == 0x4800 -> {
                val rt = (insn ushr 8) and 0x7
                val imm = (insn and 0xFF) shl 2
                val base = (address + 4) and 0xFFFFFFFC.toInt()
                cpu.writeReg(rt, cpu.memory.readU32(base + imm))
            }

            // Load/Store with register offset (0101 op Rm Rn Rt)
            (insn and 0xF000) == 0x5000 -> {
                val op = (insn ushr 9) and 0x7
                val rm = (insn ushr 6) and 0x7
                val rn = (insn ushr 3) and 0x7
                val rt = insn and 0x7
                val addr = cpu.readReg(rn) + cpu.readReg(rm)
                when (op) {
                    0 -> cpu.memory.writeU32(addr, cpu.readReg(rt)) // STR
                    1 -> cpu.memory.writeU16(addr, cpu.readReg(rt) and 0xFFFF) // STRH
                    2 -> cpu.memory.writeU8(addr, cpu.readReg(rt) and 0xFF) // STRB
                    3 -> cpu.writeReg(rt, cpu.memory.readU8(addr).toByte().toInt()) // LDRSB
                    4 -> cpu.writeReg(rt, cpu.memory.readU32(addr)) // LDR
                    5 -> cpu.writeReg(rt, cpu.memory.readU16(addr)) // LDRH
                    6 -> cpu.writeReg(rt, cpu.memory.readU8(addr)) // LDRB
                    7 -> cpu.writeReg(rt, cpu.memory.readU16(addr).toShort().toInt()) // LDRSH
                }
            }

            // Load/Store word/byte immediate offset (011 B L imm5 Rn Rt)
            (insn and 0xE000) == 0x6000 -> {
                val isByte = (insn and (1 shl 12)) != 0
                val isLoad = (insn and (1 shl 11)) != 0
                val imm5 = (insn ushr 6) and 0x1F
                val rn = (insn ushr 3) and 0x7
                val rt = insn and 0x7
                val addr = cpu.readReg(rn) + if (isByte) imm5 else (imm5 shl 2)
                if (isLoad) {
                    cpu.writeReg(rt, if (isByte) cpu.memory.readU8(addr) else cpu.memory.readU32(addr))
                } else {
                    if (isByte) cpu.memory.writeU8(addr, cpu.readReg(rt) and 0xFF)
                    else cpu.memory.writeU32(addr, cpu.readReg(rt))
                }
            }

            // Load/Store halfword immediate offset (1000 L imm5 Rn Rt)
            (insn and 0xF000) == 0x8000 -> {
                val isLoad = (insn and (1 shl 11)) != 0
                val imm = ((insn ushr 6) and 0x1F) shl 1
                val rn = (insn ushr 3) and 0x7
                val rt = insn and 0x7
                val addr = cpu.readReg(rn) + imm
                if (isLoad) cpu.writeReg(rt, cpu.memory.readU16(addr))
                else cpu.memory.writeU16(addr, cpu.readReg(rt) and 0xFFFF)
            }

            // SP-relative Load/Store (1001 L Rt imm8)
            (insn and 0xF000) == 0x9000 -> {
                val isLoad = (insn and (1 shl 11)) != 0
                val rt = (insn ushr 8) and 0x7
                val imm = (insn and 0xFF) shl 2
                val addr = cpu.readReg(13) + imm
                if (isLoad) cpu.writeReg(rt, cpu.memory.readU32(addr))
                else cpu.memory.writeU32(addr, cpu.readReg(rt))
            }

            // Generate PC/SP-relative address (1010 SP Rd imm8)
            (insn and 0xF000) == 0xA000 -> {
                val isSp = (insn and (1 shl 11)) != 0
                val rd = (insn ushr 8) and 0x7
                val imm = (insn and 0xFF) shl 2
                val base = if (isSp) cpu.readReg(13) else ((address + 4) and 0xFFFFFFFC.toInt())
                cpu.writeReg(rd, base + imm)
            }

            // ADD / SUB SP immediate (1011 0000 S imm7)
            (insn and 0xFF00) == 0xB000 -> {
                val isSub = (insn and 0x80) != 0
                val imm = (insn and 0x7F) shl 2
                cpu.registers[13] = if (isSub) cpu.registers[13] - imm else cpu.registers[13] + imm
            }

            // CBZ / CBNZ (1011 op 0 i 1 imm5 Rn)
            (insn and 0xF500) == 0xB100 -> {
                val nonZero = (insn and (1 shl 11)) != 0
                val iBit = (insn ushr 9) and 1
                val imm5 = (insn ushr 3) and 0x1F
                val rn = insn and 0x7
                val offset = (iBit shl 6) or (imm5 shl 1)
                val v = cpu.readReg(rn)
                if ((nonZero && v != 0) || (!nonZero && v == 0)) {
                    cpu.branch(address + 4 + offset)
                }
            }

            // Sign/Zero extend (1011 0010 op Rm Rd)
            (insn and 0xFF00) == 0xB200 -> {
                val op = (insn ushr 6) and 0x3
                val rm = (insn ushr 3) and 0x7
                val rd = insn and 0x7
                val v = cpu.readReg(rm)
                val res = when (op) {
                    0 -> v.toShort().toInt() // SXTH
                    1 -> v.toByte().toInt() // SXTB
                    2 -> v and 0xFFFF // UXTH
                    else -> v and 0xFF // UXTB
                }
                cpu.writeReg(rd, res)
            }

            // REV / REV16 / REVSH (1011 1010 op Rm Rd)
            (insn and 0xFF00) == 0xBA00 -> {
                val op = (insn ushr 6) and 0x3
                val rm = (insn ushr 3) and 0x7
                val rd = insn and 0x7
                val v = cpu.readReg(rm)
                val res = when (op) {
                    0 -> Integer.reverseBytes(v)
                    1 -> (((v and 0x00FF0000) shl 8) or ((v and 0xFF000000.toInt()) ushr 8) or ((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF))
                    else -> ((((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toShort().toInt())
                }
                cpu.writeReg(rd, res)
            }

            // PUSH (1011 010 M reglist)
            (insn and 0xFE00) == 0xB400 -> {
                val lr = (insn and 0x100) != 0
                val list = (insn and 0xFF) or (if (lr) (1 shl 14) else 0)
                val count = Integer.bitCount(list)
                var sp = cpu.registers[13] - 4 * count
                cpu.registers[13] = sp
                for (i in 0..14) {
                    if ((list and (1 shl i)) != 0) {
                        cpu.memory.writeU32(sp, cpu.readReg(i))
                        sp += 4
                    }
                }
            }

            // POP (1011 110 P reglist)
            (insn and 0xFE00) == 0xBC00 -> {
                val pc = (insn and 0x100) != 0
                val list = insn and 0xFF
                var sp = cpu.registers[13]
                for (i in 0..7) {
                    if ((list and (1 shl i)) != 0) {
                        cpu.registers[i] = cpu.memory.readU32(sp)
                        sp += 4
                    }
                }
                if (pc) {
                    val target = cpu.memory.readU32(sp)
                    sp += 4
                    cpu.registers[13] = sp
                    cpu.branchExchangeTarget(target)
                } else {
                    cpu.registers[13] = sp
                }
            }

            // STMIA / LDMIA (1100 L Rn reglist)
            (insn and 0xF000) == 0xC000 -> {
                val isLoad = (insn and (1 shl 11)) != 0
                val rn = (insn ushr 8) and 0x7
                val list = insn and 0xFF
                var addr = cpu.readReg(rn)
                for (i in 0..7) {
                    if ((list and (1 shl i)) != 0) {
                        if (isLoad) cpu.registers[i] = cpu.memory.readU32(addr)
                        else cpu.memory.writeU32(addr, cpu.registers[i])
                        addr += 4
                    }
                }
                if (!isLoad || (list and (1 shl rn)) == 0) {
                    cpu.registers[rn] = addr
                }
            }

            // SVC (1101 1111 imm8)
            (insn and 0xFF00) == 0xDF00 -> {
                val imm8 = insn and 0xFF
                val handler = cpu.onSupervisorCall
                    ?: throw ArmEmulationException("Unhandled Thumb supervisor call (SVC 0x${imm8.toString(16)})", address, insn)
                handler(cpu, imm8)
            }

            // Conditional branch B<cond> (1101 cond imm8)
            (insn and 0xF000) == 0xD000 -> {
                val cond = (insn ushr 8) and 0xF
                val offset = ((insn and 0xFF).toByte().toInt()) shl 1
                if (cpu.conditionPassed(cond)) {
                    cpu.branch(address + 4 + offset)
                }
            }

            // Unconditional branch B (11100 imm11)
            (insn and 0xF800) == 0xE000 -> {
                val imm11 = insn and 0x7FF
                val signed = (imm11 shl 21) shr 20 // sign-extend 11 bits, then <<1
                cpu.branch(address + 4 + signed)
            }

            else -> throw ArmEmulationException("Unsupported Thumb-16 instruction", address, insn)
        }
    }

    // --- 32-bit Thumb-2 (T32) ----------------------------------------------

    private fun executeThumb32(cpu: ArmCpu, address: Int, hw1: Int, hw2: Int) {
        val insn32 = (hw1 shl 16) or hw2

        // 1. NEON / Advanced SIMD data processing (0xEFxx / 0xFFxx) and element load/store (0xF900..0xF9FF with bit4==0)
        if ((hw1 and 0xEF00) == 0xEF00) {
            if (cpu.vfp.tryExecuteNeon(cpu, address, insn32)) return
            throw ArmEmulationException("Unsupported Thumb-2 NEON instruction", address, insn32)
        }
        if ((hw1 and 0xFF10) == 0xF900) {
            if (cpu.vfp.tryExecuteNeonLoadStore(cpu, address, insn32)) return
            throw ArmEmulationException("Unsupported Thumb-2 NEON load/store instruction", address, insn32)
        }

        // 2. VFP / Coprocessor space in Thumb-2: 0xEC00..0xEEFF and 0xFC00..0xFEFF
        if ((hw1 and 0xEC00) == 0xEC00 && (hw1 and 0x0F00) != 0x0F00) {
            val cp = (hw2 ushr 8) and 0xF
            if (cp == 10 || cp == 11) {
                if (cpu.vfp.tryExecute(cpu, address, insn32)) return
                throw ArmEmulationException("Unsupported Thumb-2 VFP instruction", address, insn32)
            }
            // CP15 (e.g. MRC p15, 0, Rt, c13, c0, 2 -> NtCurrentTeb()) and other coprocessors
            cpu.executeCoprocessor(insn32, address)
            return
        }

        // 3. Branch & miscellaneous control (hw1[15:11] == 0b11110 && hw2[15] == 1)
        if ((hw1 and 0xF800) == 0xF000 && (hw2 and 0x8000) != 0) {
            // Memory barriers & CLREX: hw1 == 0xF3BF (CLREX 0x8F2x, DSB 0x8F4x, DMB 0x8F5x, ISB 0x8F6x)
            if (hw1 == 0xF3BF) {
                if ((hw2 and 0xFFF0) == 0x8F20) cpu.clearExclusiveMonitor()
                return // DMB / DSB / ISB / CLREX
            }
            // Hints: NOP.W, YIELD.W, WFE.W, WFI.W, SEV.W, DBG (hw1 == 0xF3AF)
            if (hw1 == 0xF3AF && (hw2 and 0xF000) == 0x8000) {
                return
            }
            // MRS Rd, APSR/CPSR (hw1 == 0xF3EF, hw2[15:12] == 0x8)
            if (hw1 == 0xF3EF && (hw2 and 0xF000) == 0x8000) {
                val rd = (hw2 ushr 8) and 0xF
                val sysm = hw2 and 0xFF
                val valOut = if (sysm in 0..3) (cpu.cpsr and 0xF80F0000.toInt()) else cpu.cpsr
                cpu.writeReg(rd, valOut)
                return
            }
            // MSR APSR_nzcvq, Rn (hw1 == 0xF380|Rn, hw2[15:12] == 0x8)
            if ((hw1 and 0xFFF0) == 0xF380 && (hw2 and 0xF000) == 0x8000) {
                val rn = hw1 and 0xF
                val maskBits = (hw2 ushr 10) and 0x3
                val v = cpu.readReg(rn)
                if ((maskBits and 2) != 0) {
                    cpu.cpsr = (cpu.cpsr and 0x07FFFFFF) or (v and 0xF8000000.toInt())
                }
                if ((maskBits and 1) != 0) {
                    cpu.cpsr = (cpu.cpsr and 0xFFF0FFFF.toInt()) or (v and 0x000F0000)
                }
                return
            }

            val op1 = (hw2 ushr 12) and 0x7
            // BL / BLX / B.W
            if ((op1 and 0x5) == 0x5 || (op1 and 0x5) == 0x1 || (op1 and 0x5) == 0x4) {
                val s = (hw1 ushr 10) and 1
                val j1 = (hw2 ushr 13) and 1
                val j2 = (hw2 ushr 11) and 1
                val i1 = (j1 xor s) xor 1
                val i2 = (j2 xor s) xor 1
                val imm10 = hw1 and 0x3FF
                val imm11 = hw2 and 0x7FF
                val raw = (s shl 24) or (i1 shl 23) or (i2 shl 22) or (imm10 shl 12) or (imm11 shl 1)
                val offset = (raw shl 7) shr 7
                when {
                    (hw2 and 0xD000) == 0xD000 -> { // BL
                        cpu.registers[14] = (address + 4) or 1
                        cpu.branch(address + 4 + offset)
                        return
                    }
                    (hw2 and 0xD000) == 0xC000 -> { // BLX (immediate) -> switches to ARM
                        cpu.registers[14] = (address + 4) or 1
                        val alignedPc = (address + 4) and 0xFFFFFFFC.toInt()
                        cpu.cpsr = cpu.cpsr and ArmCpu.T_BIT.inv()
                        cpu.branch(alignedPc + (offset and 0xFFFFFFFC.toInt()))
                        return
                    }
                    (hw2 and 0xD000) == 0x9000 -> { // B.W unconditional
                        cpu.branch(address + 4 + offset)
                        return
                    }
                }
            }
            // Conditional B<cond>.W (hw2[14:12] == 0b0x0, hw1[9:6] != 111x)
            if ((hw2 and 0xD000) == 0x8000) {
                val cond = (hw1 ushr 6) and 0xF
                if (cond < 0xE) {
                    val s = (hw1 ushr 10) and 1
                    val j1 = (hw2 ushr 13) and 1
                    val j2 = (hw2 ushr 11) and 1
                    val imm6 = hw1 and 0x3F
                    val imm11 = hw2 and 0x7FF
                    val raw = (s shl 20) or (j2 shl 19) or (j1 shl 18) or (imm6 shl 12) or (imm11 shl 1)
                    val offset = (raw shl 11) shr 11
                    if (cpu.conditionPassed(cond)) {
                        cpu.branch(address + 4 + offset)
                    }
                    return
                }
            }
        }

        // 4. Load/Store Dual, Exclusive, and Table Branch (hw1[15:9] == 0b1110100, bit[6]==1 or exclusive/table)
        if ((hw1 and 0xFE00) == 0xE800) {
            val op1 = (hw1 ushr 7) and 0x3
            val op2 = (hw1 ushr 4) and 0x7
            val rn = hw1 and 0xF

            // 4a. PUSH.W / POP.W / STMDB / LDMIA (hw1[15:6] in {0xE880, 0xE890, 0xE8A0, 0xE8B0, 0xE900, 0xE910, 0xE920, 0xE930})
            if ((hw1 and 0xFFC0) == 0xE880 || (hw1 and 0xFFC0) == 0xE900) {
                val isLoad = (hw1 and (1 shl 4)) != 0
                val writeBack = (hw1 and (1 shl 5)) != 0
                val decrementBefore = (hw1 and (1 shl 8)) != 0
                val list = hw2 and 0xFFFF
                val count = Integer.bitCount(list)
                var addr = if (decrementBefore) cpu.readReg(rn) - 4 * count else cpu.readReg(rn)
                val finalRn = if (decrementBefore) addr else addr + 4 * count
                for (i in 0..15) {
                    if ((list and (1 shl i)) == 0) continue
                    if (isLoad) {
                        val v = cpu.memory.readU32(addr)
                        if (i == 15) cpu.branchExchangeTarget(v) else cpu.registers[i] = v
                    } else {
                        cpu.memory.writeU32(addr, cpu.readReg(i))
                    }
                    addr += 4
                }
                if (writeBack && (!isLoad || (list and (1 shl rn)) == 0)) {
                    cpu.registers[rn] = finalRn
                }
                return
            }

            // 4b. LDREX word (0xE850|Rn, hw2 = Rt 1111 imm8)
            if ((hw1 and 0xFFF0) == 0xE850 && (hw2 and 0x0F00) == 0x0F00) {
                val rt = (hw2 ushr 12) and 0xF
                val addr = cpu.readReg(rn) + ((hw2 and 0xFF) shl 2)
                cpu.writeReg(rt, cpu.memory.readU32(addr))
                cpu.setExclusiveMonitor(addr)
                return
            }
            // 4c. STREX word (0xE840|Rn, hw2 = Rt Rd imm8)
            if ((hw1 and 0xFFF0) == 0xE840) {
                val rt = (hw2 ushr 12) and 0xF
                val rd = (hw2 ushr 8) and 0xF
                val addr = cpu.readReg(rn) + ((hw2 and 0xFF) shl 2)
                if (cpu.checkAndClearExclusiveMonitor(addr)) {
                    cpu.memory.writeU32(addr, cpu.readReg(rt))
                    cpu.writeReg(rd, 0)
                } else {
                    cpu.writeReg(rd, 1)
                }
                return
            }
            // 4d. Table Branch (TBB / TBH) and Byte/Halfword/Doubleword Load Exclusive (0xE8D0|Rn)
            if ((hw1 and 0xFFF0) == 0xE8D0) {
                val op3 = (hw2 ushr 4) and 0xF
                val rt = (hw2 ushr 12) and 0xF
                val rt2 = (hw2 ushr 8) and 0xF
                val rm = hw2 and 0xF
                when (op3) {
                    0x0 -> { // TBB [Rn, Rm]
                        val base = if (rn == 15) (address + 4) else cpu.readReg(rn)
                        val halfwords = cpu.memory.readU8(base + cpu.readReg(rm))
                        cpu.branch(address + 4 + halfwords * 2)
                        return
                    }
                    0x1 -> { // TBH [Rn, Rm, LSL #1]
                        val base = if (rn == 15) (address + 4) else cpu.readReg(rn)
                        val halfwords = cpu.memory.readU16(base + (cpu.readReg(rm) shl 1))
                        cpu.branch(address + 4 + halfwords * 2)
                        return
                    }
                    0x4 -> { // LDREXB
                        val addr = cpu.readReg(rn)
                        cpu.writeReg(rt, cpu.memory.readU8(addr))
                        cpu.setExclusiveMonitor(addr)
                        return
                    }
                    0x5 -> { // LDREXH
                        val addr = cpu.readReg(rn)
                        cpu.writeReg(rt, cpu.memory.readU16(addr))
                        cpu.setExclusiveMonitor(addr)
                        return
                    }
                    0x7 -> { // LDREXD
                        val addr = cpu.readReg(rn)
                        cpu.writeReg(rt, cpu.memory.readU32(addr))
                        cpu.writeReg(rt2, cpu.memory.readU32(addr + 4))
                        cpu.setExclusiveMonitor(addr)
                        return
                    }
                }
            }
            // 4e. Byte/Halfword/Doubleword Store Exclusive (0xE8C0|Rn)
            if ((hw1 and 0xFFF0) == 0xE8C0) {
                val op3 = (hw2 ushr 4) and 0xF
                val rt = (hw2 ushr 12) and 0xF
                val rt2 = (hw2 ushr 8) and 0xF
                val rd = hw2 and 0xF
                val addr = cpu.readReg(rn)
                val ok = cpu.checkAndClearExclusiveMonitor(addr)
                when (op3) {
                    0x4 -> { // STREXB
                        if (ok) cpu.memory.writeU8(addr, cpu.readReg(rt) and 0xFF)
                        cpu.writeReg(rd, if (ok) 0 else 1)
                        return
                    }
                    0x5 -> { // STREXH
                        if (ok) cpu.memory.writeU16(addr, cpu.readReg(rt) and 0xFFFF)
                        cpu.writeReg(rd, if (ok) 0 else 1)
                        return
                    }
                    0x7 -> { // STREXD
                        if (ok) {
                            cpu.memory.writeU32(addr, cpu.readReg(rt))
                            cpu.memory.writeU32(addr + 4, cpu.readReg(rt2))
                        }
                        cpu.writeReg(rd, if (ok) 0 else 1)
                        return
                    }
                }
            }
            // 4f. LDRD / STRD (hw1 bit 6 == 1 -> P=bit8, U=bit7, W=bit5, L=bit4)
            if ((hw1 and 0x0040) != 0) {
                val preIndex = (hw1 and (1 shl 8)) != 0
                val add = (hw1 and (1 shl 7)) != 0
                val writeBack = (hw1 and (1 shl 5)) != 0
                val isLoad = (hw1 and (1 shl 4)) != 0
                val rt = (hw2 ushr 12) and 0xF
                val rt2 = (hw2 ushr 8) and 0xF
                val imm = (hw2 and 0xFF) shl 2
                val base = if (rn == 15) ((address + 4) and 0xFFFFFFFC.toInt()) else cpu.readReg(rn)
                val offsetAddr = if (add) base + imm else base - imm
                val addr = if (preIndex) offsetAddr else base
                if (isLoad) {
                    cpu.writeReg(rt, cpu.memory.readU32(addr))
                    cpu.writeReg(rt2, cpu.memory.readU32(addr + 4))
                } else {
                    cpu.memory.writeU32(addr, cpu.readReg(rt))
                    cpu.memory.writeU32(addr + 4, cpu.readReg(rt2))
                }
                if (writeBack && rn != 15) {
                    cpu.writeReg(rn, offsetAddr)
                }
                return
            }
        }

        // 5. Data-processing plain binary immediate (hw1[15:11] == 0b11110, bit9=1, hw2[15]==0):
        //    MOVW, MOVT, ADDW, SUBW, ADR.W, SSAT, USAT, SBFX, UBFX, BFI, BFC
        if ((hw1 and 0xFA00) == 0xF200 && (hw2 and 0x8000) == 0) {
            val op = (hw1 ushr 4) and 0x1F
            val i = (hw1 ushr 10) and 1
            val rn = hw1 and 0xF
            val imm3 = (hw2 ushr 12) and 0x7
            val rd = (hw2 ushr 8) and 0xF
            val imm8 = hw2 and 0xFF
            when (op) {
                0x04 -> { // MOVW
                    val imm16 = (rn shl 12) or (i shl 11) or (imm3 shl 8) or imm8
                    cpu.writeReg(rd, imm16)
                    return
                }
                0x0C -> { // MOVT
                    val imm16 = (rn shl 12) or (i shl 11) or (imm3 shl 8) or imm8
                    cpu.writeReg(rd, (cpu.readReg(rd) and 0xFFFF) or (imm16 shl 16))
                    return
                }
                0x00 -> { // ADDW / ADR.W (positive)
                    val imm12 = (i shl 11) or (imm3 shl 8) or imm8
                    val base = if (rn == 15) ((address + 4) and 0xFFFFFFFC.toInt()) else cpu.readReg(rn)
                    cpu.writeReg(rd, base + imm12)
                    return
                }
                0x0A -> { // SUBW / ADR.W (negative)
                    val imm12 = (i shl 11) or (imm3 shl 8) or imm8
                    val base = if (rn == 15) ((address + 4) and 0xFFFFFFFC.toInt()) else cpu.readReg(rn)
                    cpu.writeReg(rd, base - imm12)
                    return
                }
                0x14 -> { // SBFX
                    val lsb = (imm3 shl 2) or ((hw2 ushr 6) and 0x3)
                    val width = (hw2 and 0x1F) + 1
                    val shifted = cpu.readReg(rn) shl (32 - lsb - width)
                    cpu.writeReg(rd, shifted shr (32 - width))
                    return
                }
                0x1C -> { // UBFX
                    val lsb = (imm3 shl 2) or ((hw2 ushr 6) and 0x3)
                    val width = (hw2 and 0x1F) + 1
                    val mask = if (width >= 32) -1 else ((1 shl width) - 1)
                    cpu.writeReg(rd, (cpu.readReg(rn) ushr lsb) and mask)
                    return
                }
                0x16 -> { // BFC (rn == 15) / BFI
                    val lsb = (imm3 shl 2) or ((hw2 ushr 6) and 0x3)
                    val msb = hw2 and 0x1F
                    val width = (msb - lsb + 1).coerceIn(1, 32)
                    val fieldMask = if (width >= 32) -1 else ((1 shl width) - 1) shl lsb
                    val srcBits = if (rn == 15) 0 else ((cpu.readReg(rn) shl lsb) and fieldMask)
                    cpu.writeReg(rd, (cpu.readReg(rd) and fieldMask.inv()) or srcBits)
                    return
                }
                0x10, 0x12 -> { // SSAT
                    val satBits = (hw2 and 0x1F) + 1
                    val sh = (op == 0x12)
                    val shiftAmt = (imm3 shl 2) or ((hw2 ushr 6) and 0x3)
                    val raw = cpu.readReg(rn)
                    val shifted = if (sh) (if (shiftAmt == 0) raw else raw shr shiftAmt) else (raw shl shiftAmt)
                    val maxV = if (satBits >= 32) Int.MAX_VALUE else (1 shl (satBits - 1)) - 1
                    val minV = if (satBits >= 32) Int.MIN_VALUE else -(1 shl (satBits - 1))
                    cpu.writeReg(rd, shifted.coerceIn(minV, maxV))
                    return
                }
                0x18, 0x1A -> { // USAT
                    val satBits = hw2 and 0x1F
                    val sh = (op == 0x1A)
                    val shiftAmt = (imm3 shl 2) or ((hw2 ushr 6) and 0x3)
                    val raw = cpu.readReg(rn)
                    val shifted = if (sh) (if (shiftAmt == 0) raw else raw shr shiftAmt) else (raw shl shiftAmt)
                    val maxV = if (satBits >= 31) Int.MAX_VALUE else (1 shl satBits) - 1
                    cpu.writeReg(rd, shifted.coerceIn(0, maxV))
                    return
                }
            }
        }

        // 6. Data-processing modified immediate (hw1[15:11] == 0b11110, bit9=0, hw2[15]==0)
        if ((hw1 and 0xFA00) == 0xF000 && (hw2 and 0x8000) == 0) {
            val op = (hw1 ushr 5) and 0xF
            val setFlags = (hw1 and (1 shl 4)) != 0
            val rn = hw1 and 0xF
            val rd = (hw2 ushr 8) and 0xF
            val i = (hw1 ushr 10) and 1
            val imm3 = (hw2 ushr 12) and 0x7
            val imm8 = hw2 and 0xFF
            val (imm32, carryOut) = expandThumbModifiedImm((i shl 11) or (imm3 shl 8) or imm8, cpu.carry)
            executeT32Alu(cpu, op, rd, rn, cpu.readReg(rn), imm32, carryOut, setFlags)
            return
        }

        // 7. Data-processing shifted register (hw1[15:9] == 0b1110101)
        if ((hw1 and 0xFE00) == 0xEA00) {
            val op = (hw1 ushr 5) and 0xF
            val setFlags = (hw1 and (1 shl 4)) != 0
            val rn = hw1 and 0xF
            val rd = (hw2 ushr 8) and 0xF
            val rm = hw2 and 0xF
            val shiftType = (hw2 ushr 4) and 0x3
            val shiftAmt = (((hw2 ushr 12) and 0x7) shl 2) or ((hw2 ushr 6) and 0x3)
            val rmVal = cpu.readReg(rm)
            val (shifted, cOut) = when (shiftType) {
                0 -> if (shiftAmt == 0) rmVal to cpu.carry else (rmVal shl shiftAmt) to (((rmVal ushr (32 - shiftAmt)) and 1) != 0)
                1 -> if (shiftAmt == 0) 0 to (rmVal < 0) else (rmVal ushr shiftAmt) to (((rmVal ushr (shiftAmt - 1)) and 1) != 0)
                2 -> if (shiftAmt == 0) (rmVal shr 31) to (rmVal < 0) else (rmVal shr shiftAmt) to (((rmVal ushr (shiftAmt - 1)) and 1) != 0)
                else -> if (shiftAmt == 0) {
                    (((if (cpu.carry) 1 shl 31 else 0) or (rmVal ushr 1)) to ((rmVal and 1) != 0))
                } else {
                    val rot = Integer.rotateRight(rmVal, shiftAmt)
                    rot to ((rot ushr 31) != 0)
                }
            }
            executeT32Alu(cpu, op, rd, rn, cpu.readReg(rn), shifted, cOut, setFlags)
            return
        }

        // 8. Complete Load/Store Single Data Item (hw1[15:9] == 0b1111100 -> 0xF800..0xF9FF)
        if ((hw1 and 0xFE00) == 0xF800) {
            val isSigned = (hw1 and 0x0100) != 0
            val uBit = (hw1 and 0x0080) != 0
            val size = (hw1 ushr 5) and 0x3
            val isLoad = (hw1 and 0x0010) != 0
            val rn = hw1 and 0xF
            val rt = (hw2 ushr 12) and 0xF

            // Prefetch hints PLD / PLI (isLoad && rt == 15 && size != 2)
            if (isLoad && rt == 15 && size != 2) {
                return
            }

            var writeBack = false
            var writeBackAddr = 0
            val addr: Int = when {
                rn == 15 -> { // PC-relative literal load (+/- imm12)
                    val base = (address + 4) and 0xFFFFFFFC.toInt()
                    val imm12 = hw2 and 0xFFF
                    if (uBit) base + imm12 else base - imm12
                }
                uBit -> { // 12-bit positive immediate offset
                    cpu.readReg(rn) + (hw2 and 0xFFF)
                }
                (hw2 and 0x0800) != 0 -> { // 8-bit immediate (negative / pre-index / post-index / unprivileged)
                    val pBit = (hw2 and 0x0400) != 0
                    val addBit = (hw2 and 0x0200) != 0
                    val wBit = (hw2 and 0x0100) != 0
                    val imm8 = hw2 and 0xFF
                    val base = cpu.readReg(rn)
                    val offsetAddr = if (addBit) base + imm8 else base - imm8
                    writeBack = wBit
                    writeBackAddr = offsetAddr
                    if (pBit) offsetAddr else base
                }
                else -> { // Register offset: [Rn, Rm, LSL #imm2]
                    val rm = hw2 and 0xF
                    val shift = (hw2 ushr 4) and 0x3
                    cpu.readReg(rn) + (cpu.readReg(rm) shl shift)
                }
            }

            if (isLoad) {
                val value = when {
                    size == 0 && isSigned -> cpu.memory.readU8(addr).toByte().toInt()
                    size == 0 -> cpu.memory.readU8(addr)
                    size == 1 && isSigned -> cpu.memory.readU16(addr).toShort().toInt()
                    size == 1 -> cpu.memory.readU16(addr)
                    else -> cpu.memory.readU32(addr)
                }
                if (writeBack && rn != rt) cpu.writeReg(rn, writeBackAddr)
                if (rt == 15) cpu.branchExchangeTarget(value) else cpu.registers[rt] = value
            } else {
                val v = cpu.readReg(rt)
                when (size) {
                    0 -> cpu.memory.writeU8(addr, v and 0xFF)
                    1 -> cpu.memory.writeU16(addr, v and 0xFFFF)
                    else -> cpu.memory.writeU32(addr, v)
                }
                if (writeBack) cpu.writeReg(rn, writeBackAddr)
            }
            return
        }

        // 9. Data-processing (register): 0xFA00..0xFAFF (shifts, SXTH/UXTH/SXTB/UXTB/SXTAB/UXTAB/SXTAH/UXTAH, REV/REV16/RBIT/REVSH, CLZ)
        if ((hw1 and 0xFF00) == 0xFA00) {
            val op1 = (hw1 ushr 4) and 0xF
            val rn = hw1 and 0xF
            val rd = (hw2 ushr 8) and 0xF
            val op2 = (hw2 ushr 4) and 0xF
            val rm = hw2 and 0xF

            // Register-controlled shifts: LSL.W / LSR.W / ASR.W / ROR.W (op1 in 0..7, op2 == 0)
            if (op1 <= 7 && op2 == 0) {
                val setFlags = (op1 and 1) != 0
                val a = cpu.readReg(rn)
                val amt = cpu.readReg(rm) and 0xFF
                val (res, cOut) = when (op1 ushr 1) {
                    0 -> when { // LSL
                        amt == 0 -> a to cpu.carry
                        amt < 32 -> (a shl amt) to (((a ushr (32 - amt)) and 1) != 0)
                        amt == 32 -> 0 to ((a and 1) != 0)
                        else -> 0 to false
                    }
                    1 -> when { // LSR
                        amt == 0 -> a to cpu.carry
                        amt < 32 -> (a ushr amt) to (((a ushr (amt - 1)) and 1) != 0)
                        amt == 32 -> 0 to (a < 0)
                        else -> 0 to false
                    }
                    2 -> when { // ASR
                        amt == 0 -> a to cpu.carry
                        amt < 32 -> (a shr amt) to (((a ushr (amt - 1)) and 1) != 0)
                        else -> (a shr 31) to (a < 0)
                    }
                    else -> { // ROR
                        val r = amt and 31
                        if (amt == 0) a to cpu.carry
                        else if (r == 0) a to (a < 0)
                        else {
                            val rot = Integer.rotateRight(a, r)
                            rot to ((rot ushr 31) != 0)
                        }
                    }
                }
                cpu.writeReg(rd, res)
                if (setFlags) {
                    cpu.negative = res < 0
                    cpu.zero = res == 0
                    cpu.carry = cOut
                }
                return
            }

            // Sign/Zero extend (and optional add): op1 in 0..5, op2 in 8..11
            if (op1 <= 5 && (op2 and 0xC) == 0x8) {
                val rot = (op2 and 0x3) * 8
                val rotated = Integer.rotateRight(cpu.readReg(rm), rot)
                val extended = when (op1) {
                    0 -> rotated.toShort().toInt() // SXTH / SXTAH
                    1 -> rotated and 0xFFFF // UXTH / UXTAH
                    4 -> rotated.toByte().toInt() // SXTB / SXTAB
                    5 -> rotated and 0xFF // UXTB / UXTAB
                    else -> rotated
                }
                val res = if (rn == 15) extended else (cpu.readReg(rn) + extended)
                cpu.writeReg(rd, res)
                return
            }

            // REV.W, REV16.W, RBIT, REVSH.W (op1 == 0x9)
            if (op1 == 0x9) {
                val v = cpu.readReg(rm)
                val res = when (op2) {
                    0x8 -> Integer.reverseBytes(v) // REV.W
                    0x9 -> (((v and 0x00FF0000) shl 8) or ((v and 0xFF000000.toInt()) ushr 8) or ((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)) // REV16.W
                    0xA -> Integer.reverse(v) // RBIT
                    0xB -> ((((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)).toShort().toInt()) // REVSH.W
                    else -> null
                }
                if (res != null) {
                    cpu.writeReg(rd, res)
                    return
                }
            }

            // CLZ (op1 == 0xB, op2 == 0x8)
            if (op1 == 0xB && op2 == 0x8) {
                cpu.writeReg(rd, Integer.numberOfLeadingZeros(cpu.readReg(rm)))
                return
            }
        }

        // 10. Multiply, Multiply-Accumulate, Long Multiply, and Divide (hw1[15:8] == 0xFB)
        if ((hw1 and 0xFF00) == 0xFB00) {
            val op1 = (hw1 ushr 4) and 0xF
            val rn = hw1 and 0xF
            val ra = (hw2 ushr 12) and 0xF // RdLo for long multiply
            val rd = (hw2 ushr 8) and 0xF  // RdHi for long multiply
            val op2 = (hw2 ushr 4) and 0xF
            val rm = hw2 and 0xF
            when {
                op1 == 0x0 && op2 == 0x0 -> { // MUL / MLA
                    val prod = cpu.readReg(rn) * cpu.readReg(rm)
                    cpu.writeReg(rd, if (ra == 15) prod else prod + cpu.readReg(ra))
                    return
                }
                op1 == 0x0 && op2 == 0x1 -> { // MLS
                    val prod = cpu.readReg(rn) * cpu.readReg(rm)
                    cpu.writeReg(rd, cpu.readReg(ra) - prod)
                    return
                }
                op1 == 0x1 && (op2 and 0xC) == 0x0 -> { // SMULBB/BT/TB/TT / SMLABB/BT/TB/TT
                    val a = if ((op2 and 2) != 0) (cpu.readReg(rn) shr 16).toShort().toInt() else cpu.readReg(rn).toShort().toInt()
                    val b = if ((op2 and 1) != 0) (cpu.readReg(rm) shr 16).toShort().toInt() else cpu.readReg(rm).toShort().toInt()
                    val prod = a * b
                    cpu.writeReg(rd, if (ra == 15) prod else prod + cpu.readReg(ra))
                    return
                }
                op1 == 0x5 && (op2 == 0x0 || op2 == 0x1) -> { // SMMUL / SMMLA (round if op2 == 1)
                    val a = cpu.readReg(rn).toLong()
                    val b = cpu.readReg(rm).toLong()
                    var res = a * b
                    if (ra != 15) res += cpu.readReg(ra).toLong() shl 32
                    if (op2 == 1) res += 0x80000000L
                    cpu.writeReg(rd, (res ushr 32).toInt())
                    return
                }
                op1 == 0x6 && (op2 == 0x0 || op2 == 0x1) -> { // SMMLS
                    val a = cpu.readReg(rn).toLong()
                    val b = cpu.readReg(rm).toLong()
                    var res = (cpu.readReg(ra).toLong() shl 32) - a * b
                    if (op2 == 1) res += 0x80000000L
                    cpu.writeReg(rd, (res ushr 32).toInt())
                    return
                }
                op1 == 0x8 && op2 == 0x0 -> { // SMULL
                    val prod = cpu.readReg(rn).toLong() * cpu.readReg(rm).toLong()
                    cpu.writeReg(ra, prod.toInt())
                    cpu.writeReg(rd, (prod ushr 32).toInt())
                    return
                }
                op1 == 0x9 && op2 == 0xF -> { // SDIV
                    val a = cpu.readReg(rn)
                    val b = cpu.readReg(rm)
                    val res = when {
                        b == 0 -> 0
                        a == Int.MIN_VALUE && b == -1 -> Int.MIN_VALUE
                        else -> a / b
                    }
                    cpu.writeReg(rd, res)
                    return
                }
                op1 == 0xA && op2 == 0x0 -> { // UMULL
                    val prod = (cpu.readReg(rn).toLong() and 0xFFFFFFFFL) * (cpu.readReg(rm).toLong() and 0xFFFFFFFFL)
                    cpu.writeReg(ra, prod.toInt())
                    cpu.writeReg(rd, (prod ushr 32).toInt())
                    return
                }
                op1 == 0xB && op2 == 0xF -> { // UDIV
                    val b = cpu.readReg(rm).toUInt()
                    cpu.writeReg(rd, if (b == 0u) 0 else (cpu.readReg(rn).toUInt() / b).toInt())
                    return
                }
                op1 == 0xC && op2 == 0x0 -> { // SMLAL
                    val acc = (cpu.readReg(rd).toLong() shl 32) or (cpu.readReg(ra).toLong() and 0xFFFFFFFFL)
                    val res = acc + cpu.readReg(rn).toLong() * cpu.readReg(rm).toLong()
                    cpu.writeReg(ra, res.toInt())
                    cpu.writeReg(rd, (res ushr 32).toInt())
                    return
                }
                op1 == 0xE && op2 == 0x0 -> { // UMLAL
                    val acc = (cpu.readReg(rd).toLong() shl 32) or (cpu.readReg(ra).toLong() and 0xFFFFFFFFL)
                    val res = acc + (cpu.readReg(rn).toLong() and 0xFFFFFFFFL) * (cpu.readReg(rm).toLong() and 0xFFFFFFFFL)
                    cpu.writeReg(ra, res.toInt())
                    cpu.writeReg(rd, (res ushr 32).toInt())
                    return
                }
            }
        }

        throw ArmEmulationException("Unsupported Thumb-2 instruction", address, insn32)
    }

    private fun executeT32Alu(
        cpu: ArmCpu,
        op: Int,
        rd: Int,
        rn: Int,
        a: Int,
        b: Int,
        shifterCarry: Boolean,
        setFlags: Boolean,
    ) {
        val writeBack = rd != 15
        val res = when (op) {
            0x0 -> a and b // AND / TST
            0x1 -> a and b.inv() // BIC
            0x2 -> if (rn == 15) b else (a or b) // MOV / ORR
            0x3 -> if (rn == 15) b.inv() else (a or b.inv()) // MVN / ORN
            0x4 -> a xor b // EOR / TEQ
            0x8 -> addWithFlags(cpu, a, b, setFlags) // ADD / CMN
            0xA -> { // ADC
                val c = if (cpu.carry) 1 else 0
                val sum = (a.toLong() and 0xFFFFFFFFL) + (b.toLong() and 0xFFFFFFFFL) + c
                val r = sum.toInt()
                if (setFlags) {
                    cpu.negative = r < 0
                    cpu.zero = r == 0
                    cpu.carry = sum > 0xFFFFFFFFL
                    cpu.overflow = ((a xor r) and (b xor r)) < 0
                }
                r
            }
            0xB -> { // SBC
                val borrow = if (cpu.carry) 0 else 1
                val r = a - b - borrow
                if (setFlags) {
                    cpu.negative = r < 0
                    cpu.zero = r == 0
                    cpu.carry = (a.toLong() and 0xFFFFFFFFL) >= (b.toLong() and 0xFFFFFFFFL) + borrow
                    cpu.overflow = ((a xor b) and (a xor r)) < 0
                }
                r
            }
            0xD -> subWithFlags(cpu, a, b, setFlags) // SUB / CMP
            0xE -> subWithFlags(cpu, b, a, setFlags) // RSB
            else -> a
        }
        if (writeBack) cpu.writeReg(rd, res)
        if (setFlags && op in setOf(0x0, 0x1, 0x2, 0x3, 0x4)) {
            cpu.negative = res < 0
            cpu.zero = res == 0
            cpu.carry = shifterCarry
        }
    }

    private fun expandThumbModifiedImm(imm12: Int, carryIn: Boolean): Pair<Int, Boolean> {
        val top2 = (imm12 ushr 10) and 0x3
        val imm8 = imm12 and 0xFF
        if (top2 == 0) {
            val sub = (imm12 ushr 8) and 0x3
            val v = when (sub) {
                0 -> imm8
                1 -> (imm8 shl 16) or imm8
                2 -> (imm8 shl 24) or (imm8 shl 8)
                else -> (imm8 shl 24) or (imm8 shl 16) or (imm8 shl 8) or imm8
            }
            return v to carryIn
        }
        val unrotated = 0x80 or (imm12 and 0x7F)
        val rotate = (imm12 ushr 7) and 0x1F
        val rotated = Integer.rotateRight(unrotated, rotate)
        return rotated to ((rotated ushr 31) != 0)
    }

    private fun addWithFlags(cpu: ArmCpu, a: Int, b: Int, updateFlags: Boolean): Int {
        val res = a + b
        if (updateFlags) {
            cpu.negative = res < 0
            cpu.zero = res == 0
            cpu.carry = (a.toLong() and 0xFFFFFFFFL) + (b.toLong() and 0xFFFFFFFFL) > 0xFFFFFFFFL
            cpu.overflow = ((a xor res) and (b xor res)) < 0
        }
        return res
    }

    private fun subWithFlags(cpu: ArmCpu, a: Int, b: Int, updateFlags: Boolean): Int {
        val res = a - b
        if (updateFlags) {
            cpu.negative = res < 0
            cpu.zero = res == 0
            cpu.carry = Integer.compareUnsigned(a, b) >= 0
            cpu.overflow = ((a xor b) and (a xor res)) < 0
        }
        return res
    }
}
