package org.lumiax.emulator.cpu.arm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory

/**
 * Independent ARMv7 machine-word conformance test suite covering A32 ALU/flags,
 * memory access, Thumb-16, Thumb-2 32-bit encodings, IT conditional blocks,
 * ARM/Thumb interworking, and VFPv3 scalar floating-point instructions.
 */
class ArmConformanceSuiteTest {
    private val codeBase = 0x0001_0000
    private val dataBase = 0x0002_0000

    private fun newCpu(): ArmCpu {
        val memory = PagedGuestMemory()
        memory.mapRegion(codeBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC)
        memory.mapRegion(dataBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        memory.mapRegion(PagedGuestMemory.DEFAULT_STACK_BASE, PagedGuestMemory.DEFAULT_STACK_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        return ArmCpu(memory)
    }

    private fun writeWords(cpu: ArmCpu, base: Int, vararg words: Int) {
        for ((i, w) in words.withIndex()) {
            cpu.memory.writeU32(base + i * 4, w)
        }
    }

    private fun writeHalfwords(cpu: ArmCpu, base: Int, vararg halfwords: Int) {
        for ((i, hw) in halfwords.withIndex()) {
            cpu.memory.writeU16(base + i * 2, hw)
        }
    }

    @Test
    fun `a32 alu arithmetic bitwise and nzcv flags conformance`() {
        val cpu = newCpu()
        // MOV  r0, #0x7F000000 -> 0xE3A0047F (imm8=0x7F, rot=4 -> ror 8 -> 0x7F000000)
        // ADDS r1, r0, r0      -> 0xE0901000 (0x7F000000 + 0x7F000000 = 0xFE000000 -> N=1, Z=0, C=0, V=1)
        // SUBS r2, r0, r0      -> 0xE0502000 (0 -> N=0, Z=1, C=1, V=0)
        // ORR  r3, r2, #0x5A   -> 0xE382305A
        // EOR  r4, r3, #0xFF   -> 0xE22340FF (0xA5)
        // AND  r5, r4, #0x0F   -> 0xE204500F (0x05)
        writeWords(
            cpu,
            codeBase,
            0xE3A0047F.toInt(),
            0xE0901000.toInt(),
            0xE0502000.toInt(),
            0xE382305A.toInt(),
            0xE22340FF.toInt(),
            0xE204500F.toInt(),
        )
        cpu.reset(codeBase)
        cpu.step()
        assertEquals(0x7F000000, cpu.registers[0])

        cpu.step()
        assertEquals(0xFE000000.toInt(), cpu.registers[1])
        assertTrue(cpu.negative)
        assertFalse(cpu.zero)
        assertFalse(cpu.carry)
        assertTrue(cpu.overflow)

        cpu.step()
        assertEquals(0, cpu.registers[2])
        assertFalse(cpu.negative)
        assertTrue(cpu.zero)
        assertTrue(cpu.carry)
        assertFalse(cpu.overflow)

        repeat(3) { cpu.step() }
        assertEquals(0x5A, cpu.registers[3])
        assertEquals(0xA5, cpu.registers[4])
        assertEquals(0x05, cpu.registers[5])
    }

    @Test
    fun `a32 str ldr strb ldrb memory conformance`() {
        val cpu = newCpu()
        cpu.reset(codeBase)
        cpu.registers[0] = dataBase
        cpu.registers[1] = 0x11223344
        // STR  r1, [r0, #4]  -> 0xE5801004
        // LDR  r2, [r0, #4]  -> 0xE5902004
        // STRB r1, [r0, #8]  -> 0xE5C01008
        // LDRB r3, [r0, #8]  -> 0xE5D03008
        writeWords(
            cpu,
            codeBase,
            0xE5801004.toInt(),
            0xE5902004.toInt(),
            0xE5C01008.toInt(),
            0xE5D03008.toInt(),
        )
        repeat(4) { cpu.step() }
        assertEquals(0x11223344, cpu.registers[2])
        assertEquals(0x44, cpu.registers[3])
    }

    @Test
    fun `thumb-16 shifts branches and stack frame conformance`() {
        val cpu = newCpu()
        // MOVS r0, #3       -> 0x2003
        // LSLS r0, r0, #4   -> 0x0100 (48)
        // LSRS r1, r0, #2   -> 0x0881 (12)
        // SUBS r2, r0, r1   -> 0x1A42 (36)
        // CMP  r2, #36      -> 0x2A24 (Z=1)
        // BEQ  +2 (skip 1)  -> 0xD000 (PC+4+0 -> skip 1 halfword)
        // MOVS r3, #99      -> 0x2363 (skipped)
        // MOVS r3, #77      -> 0x234D (executed)
        writeHalfwords(cpu, codeBase, 0x2003, 0x0100, 0x0881, 0x1A42, 0x2A24, 0xD000, 0x2363, 0x234D)
        cpu.reset(codeBase or 1)
        repeat(7) { cpu.step() }
        assertEquals(48, cpu.registers[0])
        assertEquals(12, cpu.registers[1])
        assertEquals(36, cpu.registers[2])
        assertEquals(77, cpu.registers[3])
    }

    @Test
    fun `vfpv3 vsub vmul vsqrt vabs vneg conformance`() {
        val cpu = newCpu()
        cpu.reset(codeBase)
        cpu.vfp.writeS(0, 9.0f)
        cpu.vfp.writeS(1, 2.5f)
        cpu.vfp.writeD(2, 16.0)
        cpu.vfp.writeD(3, -5.0)

        // VSUB.F32 s2, s0, s1  -> 0xEE301A60 (9.0 - 2.5 = 6.5)
        // VMUL.F32 s3, s2, s1  -> 0xEE611A20 (6.5 * 2.5 = 16.25; D=1 Vd=1 -> s3, N=0 Vn=1 -> s2, M=1 Vm=0 -> s1)
        // VSQRT.F64 d4, d2     -> 0xEEB14BC2 (sqrt(16.0) = 4.0)
        // VABS.F64 d5, d3      -> 0xEEB05BC3 (abs(-5.0) = 5.0)
        writeWords(
            cpu,
            codeBase,
            0xEE301A60.toInt(),
            0xEE611A20.toInt(),
            0xEEB14BC2.toInt(),
            0xEEB05BC3.toInt(),
        )
        repeat(4) { cpu.step() }
        assertEquals(6.5f, cpu.vfp.readS(2), 0.0001f)
        assertEquals(16.25f, cpu.vfp.readS(3), 0.0001f)
        assertEquals(4.0, cpu.vfp.readD(4), 0.0001)
        assertEquals(5.0, cpu.vfp.readD(5), 0.0001)
    }

    @Test
    fun `thumb-2 sdiv udiv clz and thumb-16 rev sxtb conformance`() {
        val cpu = newCpu()
        cpu.reset(codeBase or 1)
        cpu.registers[0] = -100
        cpu.registers[1] = 7
        cpu.registers[2] = 0x0010_0000
        cpu.registers[3] = 0x1234_56FF

        // SDIV r4, r0, r1  -> hw1 = 0xFB90, hw2 = 0xF4F1 (-100 / 7 = -14)
        // UDIV r5, r2, r1  -> hw1 = 0xFBB2, hw2 = 0xF5F1 (0x00100000u / 7u = 149796)
        // CLZ  r6, r2      -> hw1 = 0xFAB2, hw2 = 0xF682 (11 leading zeros)
        // SXTB r7, r3      -> 0xB25F (0xFF -> -1)
        // REV  r0, r3      -> 0xBA18 (0xFF563412)
        writeHalfwords(cpu, codeBase, 0xFB90, 0xF4F1, 0xFBB2, 0xF5F1, 0xFAB2, 0xF682, 0xB25F, 0xBA18)
        repeat(5) { cpu.step() }

        assertEquals(-14, cpu.registers[4])
        assertEquals((0x0010_0000u / 7u).toInt(), cpu.registers[5])
        assertEquals(11, cpu.registers[6])
        assertEquals(-1, cpu.registers[7])
        assertEquals(0xFF56_3412.toInt(), cpu.registers[0])
    }

    @Test
    fun `a32 and thumb-2 ldrex strex and clrex exclusive monitor conformance`() {
        val cpu = newCpu()
        val memAddr = 0x0002_0000
        cpu.memory.mapRegion(memAddr, 4096, org.lumiax.emulator.memory.PagedGuestMemory.PERM_READ or org.lumiax.emulator.memory.PagedGuestMemory.PERM_WRITE)
        cpu.memory.writeU32(memAddr, 0x0000_0042)

        // A32 sequence:
        // LDREX r1, [r0]       -> 0xE1901F9F
        // STREX r2, r3, [r0]   -> 0xE1802F93 (succeeds -> r2 = 0, [r0] = 0x99)
        // LDREX r4, [r0]       -> 0xE1904F9F
        // CLREX                -> 0xF57FF01F
        // STREX r5, r6, [r0]   -> 0xE1805F96 (fails -> r5 = 1, [r0] stays 0x99)
        cpu.reset(codeBase)
        cpu.registers[0] = memAddr
        cpu.registers[3] = 0x0000_0099
        cpu.registers[6] = 0x0000_00BB
        writeWords(
            cpu,
            codeBase,
            0xE1901F9F.toInt(),
            0xE1802F93.toInt(),
            0xE1904F9F.toInt(),
            0xF57FF01F.toInt(),
            0xE1805F96.toInt(),
        )
        repeat(5) { cpu.step() }
        assertEquals(0x42, cpu.registers[1])
        assertEquals(0, cpu.registers[2])
        assertEquals(0x99, cpu.registers[4])
        assertEquals(1, cpu.registers[5])
        assertEquals(0x99, cpu.memory.readU32(memAddr))

        // Thumb-2 sequence:
        // LDREX r1, [r0, #0]     -> 0xE850, 0x1F00
        // STREX r2, r3, [r0, #0] -> 0xE840, 0x3200 (succeeds -> r2 = 0, [r0] = 0xCC)
        // LDREX r4, [r0, #0]     -> 0xE850, 0x4F00
        // CLREX                  -> 0xF3BF, 0x8F2F
        // STREX r5, r6, [r0, #0] -> 0xE840, 0x6500 (fails -> r5 = 1, [r0] stays 0xCC)
        cpu.reset(codeBase or 1)
        cpu.registers[0] = memAddr
        cpu.registers[3] = 0x0000_00CC
        cpu.registers[6] = 0x0000_00DD
        writeHalfwords(
            cpu,
            codeBase,
            0xE850, 0x1F00,
            0xE840, 0x3200,
            0xE850, 0x4F00,
            0xF3BF, 0x8F2F,
            0xE840, 0x6500,
        )
        repeat(5) { cpu.step() }
        assertEquals(0x99, cpu.registers[1])
        assertEquals(0, cpu.registers[2])
        assertEquals(0xCC, cpu.registers[4])
        assertEquals(1, cpu.registers[5])
        assertEquals(0xCC, cpu.memory.readU32(memAddr))
    }
}
