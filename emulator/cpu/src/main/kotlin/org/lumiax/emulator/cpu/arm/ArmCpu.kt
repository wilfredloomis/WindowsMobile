package org.lumiax.emulator.cpu.arm

import org.lumiax.emulator.memory.GuestMemoryFaultException
import org.lumiax.emulator.memory.PagedGuestMemory

/**
 * Raised when guest ARM code executes something the interpreter cannot model.
 * The message always states the instruction address and encoding so the app's
 * diagnostics can explain what a native DLL needed.
 */
open class ArmEmulationException(
    message: String,
    val instructionAddress: Int = 0,
    val instruction: Int = 0,
) : RuntimeException(
    if (instructionAddress == 0) message
    else "$message at 0x${instructionAddress.toUInt().toString(16).padStart(8, '0')} (0x${instruction.toUInt().toString(16).padStart(8, '0')})",
)

/**
 * A C++ exception thrown by guest code (`_CxxThrowException` / `__abi_WinRTraise*`) that the
 * interpreter cannot unwind. [hresult] is what the generated WinRT ABI catch-all would return.
 */
class GuestCxxException(
    val hresult: Int,
    message: String,
) : ArmEmulationException(message)

/**
 * ARM32 (A32), Thumb / Thumb-2 (T16/T32), and VFPv3 scalar floating-point
 * user-mode interpreter for Phase 9 native compatibility.
 *
 * Implements ARMv7-A A32 instructions, 16-bit Thumb and 32-bit Thumb-2
 * instructions with `IT` blocks and T-bit interworking, plus VFPv3 single- and
 * double-precision floating-point operations (`S0`–`S31` / `D0`–`D15`, `FPSCR`).
 * Unmodelled CP15/system instructions fail with an explicit [ArmEmulationException].
 */
class ArmCpu(
    val memory: PagedGuestMemory,
    /** Handles `SVC` (Windows Phone system calls); [Int] is the SVC immediate. */
    var onSupervisorCall: ((ArmCpu, Int) -> Unit)? = null,
    /**
     * Handles coprocessor transfers (`MRC`/`MCR`/...). Returns the value for
     * `MRC`, or null when the access is not emulated.
     */
    var onCoprocessor: ((ArmCpu, CoprocessorAccess) -> Int?)? = null,
) {
    data class CoprocessorAccess(
        val coprocessor: Int,
        val isRead: Boolean,
        val opcode1: Int,
        val crn: Int,
        val crm: Int,
        val opcode2: Int,
        val rt: Int,
        val rtValue: Int,
    )

    val registers = IntArray(16)
    val vfp = ArmVfpUnit()
    var cpsr: Int = MODE_SVC
    var itState: Int = 0
        internal set
    var instructionCount: Long = 0
        private set

    private var branched = false
    private var exclusiveMonitorActive = false
    private var exclusiveMonitorAddress = 0

    internal fun setExclusiveMonitor(address: Int) {
        exclusiveMonitorActive = true
        exclusiveMonitorAddress = address and 0xFFFFFFFC.toInt()
    }

    internal fun checkAndClearExclusiveMonitor(address: Int): Boolean {
        val ok = exclusiveMonitorActive && exclusiveMonitorAddress == (address and 0xFFFFFFFC.toInt())
        exclusiveMonitorActive = false
        return ok
    }

    internal fun clearExclusiveMonitor() {
        exclusiveMonitorActive = false
    }

    internal fun incrementInstructionCount() { instructionCount++ }
    internal fun clearBranched() { branched = false }
    internal fun wasBranched(): Boolean = branched
    internal fun inItBlock(): Boolean = (itState and 0xF) != 0
    internal fun itConditionPassed(): Boolean = conditionPassed((itState ushr 4) and 0xF)
    internal fun advanceItState() {
        val cond = (itState ushr 4) and 0xF
        val mask = (itState and 0xF) shl 1
        itState = if ((mask and 0xF) == 0) 0 else ((cond and 0xE) or ((mask ushr 4) and 1)) shl 4 or (mask and 0xF)
    }

    // --- CPSR flag access -------------------------------------------------

    private fun flagBit(mask: Int): Boolean = (cpsr and mask) != 0

    private fun setFlag(mask: Int, value: Boolean) {
        cpsr = if (value) cpsr or mask else cpsr and mask.inv()
    }

    var negative: Boolean
        get() = flagBit(N_BIT)
        set(value) { setFlag(N_BIT, value) }

    var zero: Boolean
        get() = flagBit(Z_BIT)
        set(value) { setFlag(Z_BIT, value) }

    var carry: Boolean
        get() = flagBit(C_BIT)
        set(value) { setFlag(C_BIT, value) }

    var overflow: Boolean
        get() = flagBit(V_BIT)
        set(value) { setFlag(V_BIT, value) }

    val thumbMode: Boolean get() = flagBit(T_BIT)

    // --- Register access ---------------------------------------------------

    /** Reads a register; `r15` reads as PC + 8 in ARM mode or PC + 4 in Thumb mode. */
    fun readReg(index: Int): Int = if (index == 15) registers[15] + (if (thumbMode) 4 else 8) else registers[index]

    fun writeReg(index: Int, value: Int) {
        if (index == 15) branch(value) else registers[index] = value
    }

    fun branch(target: Int) {
        registers[15] = target and 0xFFFFFFFE.toInt()
        branched = true
    }

    fun branchExchangeTarget(target: Int) {
        if ((target and 1) != 0) {
            cpsr = cpsr or T_BIT
            branch(target and 0xFFFFFFFE.toInt())
        } else {
            cpsr = cpsr and T_BIT.inv()
            branch(target)
        }
    }

    fun reset(pc: Int, stackPointer: Int = PagedGuestMemory.DEFAULT_STACK_TOP) {
        registers.fill(0)
        vfp.reset()
        registers[13] = stackPointer
        cpsr = if ((pc and 1) != 0) (MODE_SVC or T_BIT) else MODE_SVC
        registers[15] = pc and 0xFFFFFFFE.toInt()
        itState = 0
        branched = false
        exclusiveMonitorActive = false
        exclusiveMonitorAddress = 0
        instructionCount = 0
    }

    // --- Execution ---------------------------------------------------------

    /** Executes one instruction. */
    fun step() {
        val address = registers[15]
        if (thumbMode) {
            ArmThumbDecoder.stepThumb(this)
            return
        }
        val instruction = try {
            memory.readU32(address, requireExec = true)
        } catch (e: GuestMemoryFaultException) {
            throw ArmEmulationException("Cannot fetch instruction: ${e.message}", address, 0)
        }
        instructionCount++
        branched = false
        val cond = instruction ushr 28
        if (cond == 0xF) {
            // Unconditional space: CLREX, BLX (immediate), NEON Advanced SIMD, and PLD/memory barrier hints.
            val op1 = (instruction ushr 24) and 0xF
            if (instruction == 0xF57FF01F.toInt()) {
                clearExclusiveMonitor()
            } else if ((instruction and 0xFE000000.toInt()) == 0xFA000000.toInt()) {
                val offset = ((instruction and 0xFFFFFF) shl 8 shr 6) +
                    (((instruction ushr 24) and 1) shl 1)
                registers[14] = address + 4
                cpsr = cpsr or T_BIT
                branch(address + 8 + offset)
            } else if (op1 == 0x2 || op1 == 0x3) {
                if (!vfp.tryExecuteNeon(this, address, instruction)) {
                    throw ArmEmulationException("Unsupported ARM32 NEON instruction", address, instruction)
                }
            } else if (op1 == 0x4) {
                if (!vfp.tryExecuteNeonLoadStore(this, address, instruction)) {
                    throw ArmEmulationException("Unsupported ARM32 NEON load/store instruction", address, instruction)
                }
            }
        } else if (conditionPassed(cond)) {
            execute(address, instruction)
        }
        if (!branched) registers[15] = address + 4
    }

    /** Runs until [maxInstructions] is reached or [stopWhen] returns true. */
    fun run(maxInstructions: Int = 1_000_000, stopWhen: ((ArmCpu) -> Boolean)? = null): Int {
        var executed = 0
        while (executed < maxInstructions) {
            if (stopWhen?.invoke(this) == true) break
            step()
            executed++
        }
        return executed
    }

    fun conditionPassed(cond: Int): Boolean = when (cond) {
        0x0 -> zero
        0x1 -> !zero
        0x2 -> carry
        0x3 -> !carry
        0x4 -> negative
        0x5 -> !negative
        0x6 -> overflow
        0x7 -> !overflow
        0x8 -> carry && !zero
        0x9 -> !carry || zero
        0xA -> negative == overflow
        0xB -> negative != overflow
        0xC -> !zero && negative == overflow
        0xD -> zero || negative != overflow
        0xE -> true
        else -> false
    }

    private fun execute(address: Int, instruction: Int) {
        when {
            // B / BL
            (instruction and 0x0E000000) == 0x0A000000 -> executeBranch(instruction)
            // BX / BLX (register)
            (instruction and 0x0FFFFFF0) == 0x012FFF10 -> branchExchange(instruction, link = false)
            (instruction and 0x0FFFFFF0) == 0x012FFF30 -> branchExchange(instruction, link = true)
            // MRS / MSR
            (instruction and 0x0FBF0FFF) == 0x010F0000 -> {
                writeReg((instruction ushr 12) and 0xF, cpsr)
            }
            (instruction and 0x0DB0F000) == 0x0120F000 ||
                (instruction and 0x0DB0F000) == 0x0320F000 -> moveStatusRegister(instruction)
            // CLZ
            (instruction and 0x0FFF0FF0) == 0x016F0F10 -> {
                val rm = instruction and 0xF
                writeReg((instruction ushr 12) and 0xF, Integer.numberOfLeadingZeros(readReg(rm)))
            }
            // MOVW / MOVT
            (instruction and 0x0FF00000) == 0x03000000 -> {
                val imm16 = ((instruction ushr 4) and 0xF000) or (instruction and 0xFFF)
                writeReg((instruction ushr 12) and 0xF, imm16)
            }
            (instruction and 0x0FF00000) == 0x03400000 -> {
                val imm16 = ((instruction ushr 4) and 0xF000) or (instruction and 0xFFF)
                val rd = (instruction ushr 12) and 0xF
                writeReg(rd, (readReg(rd) and 0xFFFF) or (imm16 shl 16))
            }
            // Multiply / exclusive load-store / swap / halfword transfers share the 0x90 signature.
            (instruction and 0x0FC000F0) == 0x00000090 -> multiply(instruction)
            (instruction and 0x0F8000F0) == 0x00800090 -> multiplyLong(instruction)
            // LDREX Rt, [Rn]
            (instruction and 0x0FF00FFF) == 0x01900F9F -> {
                val rn = (instruction ushr 16) and 0xF
                val rt = (instruction ushr 12) and 0xF
                val addr = readReg(rn)
                writeReg(rt, memory.readU32(addr))
                setExclusiveMonitor(addr)
            }
            // STREX Rd, Rt, [Rn]
            (instruction and 0x0FF00FF0) == 0x01800F90 -> {
                val rn = (instruction ushr 16) and 0xF
                val rd = (instruction ushr 12) and 0xF
                val rt = instruction and 0xF
                val addr = readReg(rn)
                if (checkAndClearExclusiveMonitor(addr)) {
                    memory.writeU32(addr, readReg(rt))
                    writeReg(rd, 0)
                } else {
                    writeReg(rd, 1)
                }
            }
            (instruction and 0x0FB00FF0) == 0x01000090 -> swap(instruction)
            (instruction and 0x0E000090) == 0x00000090 -> halfwordTransfer(instruction, address)
            // Data processing (register and immediate forms)
            (instruction and 0x0C000000) == 0x00000000 -> dataProcessing(instruction)
            // Single data transfer
            (instruction and 0x0C000000) == 0x04000000 -> singleDataTransfer(instruction)
            // Block transfer
            (instruction and 0x0E000000) == 0x08000000 -> blockTransfer(instruction)
            // SVC
            (instruction and 0x0F000000) == 0x0F000000 -> {
                val immediate = instruction and 0xFFFFFF
                val handler = onSupervisorCall
                    ?: throw ArmEmulationException("Unhandled supervisor call (SVC 0x${immediate.toString(16)})", address, instruction)
                handler(this, immediate)
            }
            // VFPv3 coprocessor instructions (cp10/cp11: VLDR/VSTR/VMOV/VADD/VSUB/VMUL/VDIV/VCMP/VMRS/VCVT)
            (instruction and 0x0C000000) == 0x0C000000 && vfp.tryExecute(this, address, instruction) -> Unit
            // Coprocessor register transfer (MRC / MCR)
            (instruction and 0x0F000000) == 0x0E000000 && (instruction and 0x10) != 0 ->
                coprocessor(instruction, address)
            // Coprocessor data processing / load / store (CDP, LDC, STC)
            (instruction and 0x0E000000) == 0x0C000000 ->
                throw ArmEmulationException("Unsupported coprocessor CDP/LDC/STC instruction", address, instruction)
            else -> throw ArmEmulationException("Unsupported ARM instruction", address, instruction)
        }
    }

    // --- Branches ----------------------------------------------------------

    private fun executeBranch(instruction: Int) {
        val link = (instruction and (1 shl 24)) != 0
        val imm24 = instruction and 0xFFFFFF
        val offset = ((imm24 shl 8) shr 6) // sign-extend 24 bits, then <<2
        val target = registers[15] + 8 + offset
        if (link) registers[14] = registers[15] + 4
        branch(target)
    }

    private fun branchExchange(instruction: Int, link: Boolean) {
        val target = readReg(instruction and 0xF)
        if (link) registers[14] = registers[15] + 4
        if ((target and 1) != 0) {
            cpsr = cpsr or T_BIT
            branch(target and 0xFFFFFFFE.toInt())
        } else {
            cpsr = cpsr and T_BIT.inv()
            branch(target)
        }
    }

    // --- Status register ---------------------------------------------------

    private fun moveStatusRegister(instruction: Int) {
        val immediate = (instruction and (1 shl 25)) != 0
        val mask = (instruction ushr 16) and 0xF
        val value = if (immediate) {
            val imm8 = instruction and 0xFF
            Integer.rotateRight(imm8, ((instruction ushr 8) and 0xF) * 2)
        } else {
            readReg(instruction and 0xF)
        }
        if ((mask and 0x8) != 0) {
            // Flags field only; mode/control changes are ignored to stay in user mode.
            cpsr = (cpsr and 0x0FFFFFFF) or (value and 0xF0000000.toInt())
        }
    }

    // --- Data processing ---------------------------------------------------

    private fun dataProcessing(instruction: Int) {
        val opcode = (instruction ushr 21) and 0xF
        val setFlags = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val rd = (instruction ushr 12) and 0xF
        val operand1 = readReg(rn)

        var shifterCarry = carry
        val operand2: Int
        if ((instruction and (1 shl 25)) != 0) {
            val imm8 = instruction and 0xFF
            val rotate = ((instruction ushr 8) and 0xF) * 2
            operand2 = Integer.rotateRight(imm8, rotate)
            if (rotate != 0) shifterCarry = (operand2 ushr 31) != 0
        } else {
            val rm = instruction and 0xF
            val value = readReg(rm)
            val shiftType = (instruction ushr 5) and 0x3
            if ((instruction and 0x10) != 0) {
                val amount = readReg((instruction ushr 8) and 0xF) and 0xFF
                val shifted = shift(value, shiftType, amount, shifterCarry, immediate = false)
                operand2 = shifted.first
                shifterCarry = shifted.second
            } else {
                val amount = (instruction ushr 7) and 0x1F
                val shifted = shift(value, shiftType, amount, shifterCarry, immediate = true)
                operand2 = shifted.first
                shifterCarry = shifted.second
            }
        }

        var result: Int
        var aluCarry = shifterCarry
        var aluOverflow = overflow
        when (opcode) {
            0x0 -> result = operand1 and operand2 // AND
            0x1 -> result = operand1 xor operand2 // EOR
            0x2 -> { // SUB
                result = operand1 - operand2
                aluCarry = Integer.compareUnsigned(operand1, operand2) >= 0
                aluOverflow = ((operand1 xor operand2) and (operand1 xor result)) < 0
            }
            0x3 -> { // RSB
                result = operand2 - operand1
                aluCarry = Integer.compareUnsigned(operand2, operand1) >= 0
                aluOverflow = ((operand2 xor operand1) and (operand2 xor result)) < 0
            }
            0x4 -> { // ADD
                result = operand1 + operand2
                aluCarry = (operand1.toLong() and 0xFFFFFFFFL) + (operand2.toLong() and 0xFFFFFFFFL) > 0xFFFFFFFFL
                aluOverflow = ((operand1 xor result) and (operand2 xor result)) < 0
            }
            0x5 -> { // ADC
                val c = if (carry) 1 else 0
                val sum = (operand1.toLong() and 0xFFFFFFFFL) + (operand2.toLong() and 0xFFFFFFFFL) + c
                result = sum.toInt()
                aluCarry = sum > 0xFFFFFFFFL
                aluOverflow = ((operand1 xor result) and (operand2 xor result)) < 0
            }
            0x6 -> { // SBC
                val c = if (carry) 1 else 0
                result = operand1 - operand2 - (1 - c)
                aluCarry = (operand1.toLong() and 0xFFFFFFFFL) >= (operand2.toLong() and 0xFFFFFFFFL) + (1 - c)
                aluOverflow = ((operand1 xor operand2) and (operand1 xor result)) < 0
            }
            0x7 -> { // RSC
                val c = if (carry) 1 else 0
                result = operand2 - operand1 - (1 - c)
                aluCarry = (operand2.toLong() and 0xFFFFFFFFL) >= (operand1.toLong() and 0xFFFFFFFFL) + (1 - c)
                aluOverflow = ((operand2 xor operand1) and (operand2 xor result)) < 0
            }
            0x8 -> result = operand1 and operand2 // TST
            0x9 -> result = operand1 xor operand2 // TEQ
            0xA -> { // CMP
                result = operand1 - operand2
                aluCarry = Integer.compareUnsigned(operand1, operand2) >= 0
                aluOverflow = ((operand1 xor operand2) and (operand1 xor result)) < 0
            }
            0xB -> { // CMN
                result = operand1 + operand2
                aluCarry = (operand1.toLong() and 0xFFFFFFFFL) + (operand2.toLong() and 0xFFFFFFFFL) > 0xFFFFFFFFL
                aluOverflow = ((operand1 xor result) and (operand2 xor result)) < 0
            }
            0xC -> result = operand1 or operand2 // ORR
            0xD -> result = operand2 // MOV
            0xE -> result = operand1 and operand2.inv() // BIC
            else -> result = operand2.inv() // MVN
        }

        if (setFlags) {
            negative = result < 0
            zero = result == 0
            carry = aluCarry
            overflow = aluOverflow
        }
        if (opcode !in 0x8..0xB) {
            writeReg(rd, result)
        }
    }

    /**
     * Barrel shifter: returns the shifted value and the resulting carry flag.
     * Immediate-encoded shifts treat `0` as `32` (and ROR as RRX); register
     * shifts treat `0` as no shift, per the ARM ARM.
     */
    private fun shift(value: Int, type: Int, amount: Int, carryIn: Boolean, immediate: Boolean): Pair<Int, Boolean> {
        if (immediate && amount == 0) {
            return when (type) {
                0 -> value to carryIn
                1 -> 0 to (value < 0)
                2 -> (value shr 31) to (value < 0)
                else -> ((if (carryIn) 1 shl 31 else 0) or (value ushr 1)) to ((value and 1) != 0)
            }
        }
        if (!immediate && amount == 0) return value to carryIn
        return when (type) {
            0 -> if (amount >= 32) 0 to (amount == 32 && (value and 1) != 0)
            else (value shl amount) to (((value ushr (32 - amount)) and 1) != 0)
            1 -> if (amount >= 32) 0 to false
            else (value ushr amount) to (((value ushr (amount - 1)) and 1) != 0)
            2 -> if (amount >= 32) (value shr 31) to (value < 0)
            else (value shr amount) to (((value ushr (amount - 1)) and 1) != 0)
            else -> {
                val rotate = amount and 31
                if (rotate == 0) value to ((value ushr 31) != 0)
                else Integer.rotateRight(value, rotate) to (((value ushr (rotate - 1)) and 1) != 0)
            }
        }
    }

    // --- Loads and stores --------------------------------------------------

    private fun singleDataTransfer(instruction: Int) {
        val registerOffset = (instruction and (1 shl 25)) != 0
        val preIndex = (instruction and (1 shl 24)) != 0
        val add = (instruction and (1 shl 23)) != 0
        val byte = (instruction and (1 shl 22)) != 0
        val writeBack = (instruction and (1 shl 21)) != 0
        val load = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val rd = (instruction ushr 12) and 0xF

        val offset = if (registerOffset) {
            val rm = instruction and 0xF
            val shiftType = (instruction ushr 5) and 0x3
            val shiftAmount = (instruction ushr 7) and 0x1F
            shift(readReg(rm), shiftType, shiftAmount, carry, immediate = true).first
        } else {
            instruction and 0xFFF
        }

        val base = readReg(rn)
        val address = if (preIndex) (if (add) base + offset else base - offset) else base
        if (load) {
            val value = if (byte) memory.readU8(address) else memory.readU32(address)
            writeReg(rd, value)
        } else {
            val value = readReg(rd)
            if (byte) memory.writeU8(address, value and 0xFF) else memory.writeU32(address, value)
        }
        if (!preIndex || writeBack) {
            writeReg(rn, if (add) base + offset else base - offset)
        }
    }

    private fun halfwordTransfer(instruction: Int, instructionAddress: Int) {
        val registerOffset = (instruction and (1 shl 22)) != 0
        val preIndex = (instruction and (1 shl 24)) != 0
        val add = (instruction and (1 shl 23)) != 0
        val writeBack = (instruction and (1 shl 21)) != 0
        val load = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val rd = (instruction ushr 12) and 0xF
        val kind = (instruction ushr 5) and 0x3 // 1=H, 2=SB, 3=SH
        val offset = if (registerOffset) {
            readReg(instruction and 0xF)
        } else {
            ((instruction ushr 4) and 0xF0) or (instruction and 0xF)
        }

        val base = readReg(rn)
        val address = if (preIndex) (if (add) base + offset else base - offset) else base
        if (!load && kind != 1) {
            throw ArmEmulationException("Illegal halfword store form", instructionAddress, instruction)
        }
        if (load) {
            val value = when (kind) {
                1 -> memory.readU16(address)
                2 -> memory.readU8(address).toByte().toInt()
                else -> memory.readU16(address).toShort().toInt()
            }
            writeReg(rd, value)
        } else {
            memory.writeU16(address, readReg(rd) and 0xFFFF)
        }
        if (!preIndex || writeBack) {
            writeReg(rn, if (add) base + offset else base - offset)
        }
    }

    private fun blockTransfer(instruction: Int) {
        val preIndex = (instruction and (1 shl 24)) != 0
        val add = (instruction and (1 shl 23)) != 0
        val writeBack = (instruction and (1 shl 21)) != 0
        val load = (instruction and (1 shl 20)) != 0
        val rn = (instruction ushr 16) and 0xF
        val list = instruction and 0xFFFF
        val count = Integer.bitCount(list)
        if (count == 0) return

        val base = readReg(rn)
        var address = when {
            add && preIndex -> base + 4
            add && !preIndex -> base
            !add && preIndex -> base - 4 * count
            else -> base - 4 * count + 4
        }
        for (index in 0..15) {
            if ((list and (1 shl index)) == 0) continue
            if (load) {
                writeReg(index, memory.readU32(address))
            } else {
                memory.writeU32(address, readReg(index))
            }
            address += 4
        }
        // ARM ARM: for LDM, a loaded value for Rn takes precedence over writeback.
        val writeBackSuppressed = load && (list and (1 shl rn)) != 0
        if (writeBack && !writeBackSuppressed) {
            writeReg(rn, if (add) base + 4 * count else base - 4 * count)
        }
    }

    // --- Multiply and swap -------------------------------------------------

    private fun multiply(instruction: Int) {
        val accumulate = (instruction and (1 shl 21)) != 0
        val setFlags = (instruction and (1 shl 20)) != 0
        val rd = (instruction ushr 16) and 0xF
        val ra = (instruction ushr 12) and 0xF
        val rs = (instruction ushr 8) and 0xF
        val rm = instruction and 0xF
        var result = readReg(rm) * readReg(rs)
        if (accumulate) result += readReg(ra)
        writeReg(rd, result)
        if (setFlags) {
            negative = result < 0
            zero = result == 0
        }
    }

    private fun multiplyLong(instruction: Int) {
        val kind = (instruction ushr 21) and 0x7
        val setFlags = (instruction and (1 shl 20)) != 0
        val rdHi = (instruction ushr 16) and 0xF
        val rdLo = (instruction ushr 12) and 0xF
        val rs = (instruction ushr 8) and 0xF
        val rm = instruction and 0xF
        val signed = (kind and 0x2) != 0
        val accumulate = (kind and 0x1) != 0
        val a = readReg(rm)
        val b = readReg(rs)
        var result: Long = if (signed) {
            a.toLong() * b.toLong()
        } else {
            (a.toLong() and 0xFFFFFFFFL) * (b.toLong() and 0xFFFFFFFFL)
        }
        if (accumulate) {
            val existing = ((readReg(rdHi).toLong() shl 32) or (readReg(rdLo).toLong() and 0xFFFFFFFFL))
            result += existing
        }
        writeReg(rdLo, result.toInt())
        writeReg(rdHi, (result ushr 32).toInt())
        if (setFlags) {
            negative = result < 0
            zero = result == 0L
        }
    }

    private fun swap(instruction: Int) {
        val byte = (instruction and (1 shl 22)) != 0
        val rd = (instruction ushr 12) and 0xF
        val rn = (instruction ushr 16) and 0xF
        val rm = instruction and 0xF
        val address = readReg(rn)
        val old = if (byte) memory.readU8(address) else memory.readU32(address)
        if (byte) memory.writeU8(address, readReg(rm) and 0xFF) else memory.writeU32(address, readReg(rm))
        writeReg(rd, old)
    }

    // --- Coprocessor / VFP --------------------------------------------------

    internal fun executeCoprocessor(instruction: Int, address: Int) = coprocessor(instruction, address)

    private fun coprocessor(instruction: Int, address: Int) {
        val cp = (instruction ushr 8) and 0xF
        val isRead = (instruction and (1 shl 20)) != 0
        val opcode1 = (instruction ushr 21) and 0x7
        val crn = (instruction ushr 16) and 0xF
        val rt = (instruction ushr 12) and 0xF
        val opcode2 = (instruction ushr 5) and 0x7
        val crm = instruction and 0xF
        val access = CoprocessorAccess(cp, isRead, opcode1, crn, crm, opcode2, rt, readReg(rt))
        val result = onCoprocessor?.invoke(this, access)
        if (result == null) {
            throw ArmEmulationException("Unsupported coprocessor instruction (cp$cp op1=$opcode1 CRn=$crn CRm=$crm op2=$opcode2)", address, instruction)
        }
        if (isRead) writeReg(rt, result)
    }

    companion object {
        // CPSR fields.
        const val N_BIT = 0x80000000.toInt()
        const val Z_BIT = 0x40000000
        const val C_BIT = 0x20000000
        const val V_BIT = 0x10000000
        const val T_BIT = 0x20
        const val MODE_MASK = 0x1F
        const val MODE_USER = 0x10
        const val MODE_SVC = 0x13
    }
}
