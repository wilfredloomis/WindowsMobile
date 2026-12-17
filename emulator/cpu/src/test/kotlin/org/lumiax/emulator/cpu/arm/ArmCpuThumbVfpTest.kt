package org.lumiax.emulator.cpu.arm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory

class ArmCpuThumbVfpTest {
    private val codeBase = 0x0001_0000
    private val dataBase = 0x0002_0000

    private fun newCpu(): ArmCpu {
        val memory = PagedGuestMemory()
        memory.mapRegion(codeBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC)
        memory.mapRegion(dataBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        memory.mapRegion(PagedGuestMemory.DEFAULT_STACK_BASE, PagedGuestMemory.DEFAULT_STACK_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        return ArmCpu(memory)
    }

    private fun writeHalfwords(cpu: ArmCpu, base: Int, vararg halfwords: Int) {
        for ((i, hw) in halfwords.withIndex()) {
            cpu.memory.writeU16(base + i * 2, hw)
        }
    }

    @Test
    fun `thumb-16 executes movs adds push pop and switches back to A32 via bx`() {
        val cpu = newCpu()
        // MOVS r0, #10       -> 0x200A
        // MOVS r1, #32       -> 0x2120
        // ADDS r0, r0, r1    -> 0x1840 (00011 00 001 000 000)
        // PUSH {r0}          -> 0xB401
        // POP  {r2}          -> 0xBC04
        // BX   lr            -> 0x4770
        writeHalfwords(cpu, codeBase, 0x200A, 0x2120, 0x1840, 0xB401, 0xBC04, 0x4770)

        cpu.reset(codeBase or 1) // start in Thumb mode
        cpu.registers[14] = codeBase + 0x100 // bit 0 == 0 -> returns to ARM mode
        assertTrue(cpu.thumbMode)

        repeat(6) { cpu.step() }

        assertEquals(42, cpu.registers[0])
        assertEquals(42, cpu.registers[2])
        assertEquals(codeBase + 0x100, cpu.registers[15])
        assertFalse("BX to even address must clear T-bit", cpu.thumbMode)
    }

    @Test
    fun `thumb-16 IT block conditionally executes instructions`() {
        val cpu = newCpu()
        // MOVS r0, #5   -> 0x2005
        // CMP  r0, #5   -> 0x2805 (sets Z=1)
        // ITE  EQ       -> 0xBF0C (firstcond=0x0 EQ, mask=0xC -> T, E)
        // MOV  r1, #1   -> 0x2101 (executed because EQ)
        // MOV  r2, #2   -> 0x2202 (skipped because NE)
        writeHalfwords(cpu, codeBase, 0x2005, 0x2805, 0xBF0C, 0x2101, 0x2202)

        cpu.reset(codeBase or 1)
        repeat(5) { cpu.step() }

        assertEquals(1, cpu.registers[1])
        assertEquals(0, cpu.registers[2])
    }

    @Test
    fun `thumb-2 32-bit movw and movt load full 32-bit constant`() {
        val cpu = newCpu()
        // MOVW r0, #0x5678 -> hw1 = 0xF245 (i=0, imm4=5), hw2 = 0x6078 (imm3=6, rd=0, imm8=0x78)
        // MOVT r0, #0x1234 -> hw1 = 0xF2C1 (i=0, imm4=1), hw2 = 0x2034 (imm3=2, rd=0, imm8=0x34)
        writeHalfwords(cpu, codeBase, 0xF245, 0x6078, 0xF2C1, 0x2034)

        cpu.reset(codeBase or 1)
        cpu.step()
        assertEquals(0x00005678, cpu.registers[0])
        cpu.step()
        assertEquals(0x12345678, cpu.registers[0])
    }

    @Test
    fun `vfpv3 performs single and double precision arithmetic compare and vmrs`() {
        val cpu = newCpu()
        cpu.reset(codeBase)
        cpu.vfp.writeS(0, 1.5f)
        cpu.vfp.writeS(1, 2.25f)
        cpu.vfp.writeD(2, 10.0)
        cpu.vfp.writeD(3, 4.0)

        // A32 VADD.F32 s2, s0, s1 -> 0xEE301A20 (cond=E, D=0, Vn=0, N=0 -> s0; Vm=0, M=1 -> s1; Vd=1, D=0 -> s2)
        // A32 VDIV.F64 d4, d2, d3 -> 0xEE824B03 (cond=E, opc1=1000, Vn=2, Vd=4, cp=11, Vm=3)
        // A32 VCMP.F64 d4, d2     -> 0xEEB44B42 (cond=E, opc1=1011, Vn=4, Vd=4, cp=11, opc3=1, Vm=2)
        // A32 VMRS APSR_nzcv, FPSCR -> 0xEEF1FA10
        cpu.memory.writeU32(codeBase + 0, 0xEE301A20.toInt())
        cpu.memory.writeU32(codeBase + 4, 0xEE824B03.toInt())
        cpu.memory.writeU32(codeBase + 8, 0xEEB44B42.toInt())
        cpu.memory.writeU32(codeBase + 12, 0xEEF1FA10.toInt())

        repeat(4) { cpu.step() }

        assertEquals(3.75f, cpu.vfp.readS(2), 0.0001f)
        assertEquals(2.5, cpu.vfp.readD(4), 0.0001)
        // d4 (2.5) < d2 (10.0) -> N=1, Z=0, C=0, V=0
        assertTrue(cpu.negative)
        assertFalse(cpu.zero)
    }
}
