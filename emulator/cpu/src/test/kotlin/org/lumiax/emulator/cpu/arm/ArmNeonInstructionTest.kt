package org.lumiax.emulator.cpu.arm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory

class ArmNeonInstructionTest {
    private val codeBase = 0x0001_0000
    private val dataBase = 0x0002_0000

    private fun newCpu(): ArmCpu {
        val memory = PagedGuestMemory()
        memory.mapRegion(codeBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC)
        memory.mapRegion(dataBase, PagedGuestMemory.PAGE_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        memory.mapRegion(PagedGuestMemory.DEFAULT_STACK_BASE, PagedGuestMemory.DEFAULT_STACK_SIZE, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        return ArmCpu(memory).apply { reset(pc = codeBase or 1, stackPointer = PagedGuestMemory.DEFAULT_STACK_TOP) }
    }

    private fun runThumb32(cpu: ArmCpu, vararg insns: Int) {
        var addr = codeBase
        for (w in insns) {
            cpu.memory.writeU16(addr, (w ushr 16) and 0xFFFF)
            cpu.memory.writeU16(addr + 2, w and 0xFFFF)
            addr += 4
        }
        cpu.writeReg(15, codeBase); cpu.cpsr = cpu.cpsr or ArmCpu.T_BIT
        repeat(insns.size) { cpu.step() }
    }

    @Test
    fun `NEON shift by immediate VSHL VSHR VSRA VRSHR VSHRN VMOVL`() {
        val cpu = newCpu()
        // D0 = [0x00000003, 0x00000007] (32-bit lanes)
        cpu.vfp.writeDBits(0, (7L shl 32) or 3L)
        // VSHL.I32 D1, D0, #2 : U=0, D=0, imm6=0b100010 (32-bit, left=2), Vd=1, opc=5, L=0, Q=0, M=0, bit4=1, Vm=0
        val vshl = 0xEF800010.toInt() or (0x22 shl 16) or (1 shl 12) or (0x5 shl 8) or 0
        // VSHR.U32 D2, D1, #1 : U=1, imm6=0b111111 (32-bit, right=32-31=1), Vd=2, opc=0, Vm=1
        val vshr = 0xFF800010.toInt() or (0x3F shl 16) or (2 shl 12) or (0x0 shl 8) or 1
        // VSRA.U32 D2, D1, #2 : U=1, imm6=0b111110 (right=2), Vd=2, opc=1, Vm=1 -> D2 += D1 >> 2
        val vsra = 0xFF800010.toInt() or (0x3E shl 16) or (2 shl 12) or (0x1 shl 8) or 1
        assertTrue(ArmVfpUnit.isNeonSupported(vshl))
        assertTrue(ArmVfpUnit.isNeonSupported(vshr))
        assertTrue(ArmVfpUnit.isNeonSupported(vsra))

        runThumb32(cpu, vshl, vshr, vsra)
        assertEquals((28L shl 32) or 12L, cpu.vfp.readDBits(1))
        // D2 = (12>>1) + (12>>2) = 6 + 3 = 9; hi = (28>>1) + (28>>2) = 14 + 7 = 21
        assertEquals((21L shl 32) or 9L, cpu.vfp.readDBits(2))

        // VMOVL.S16 Q2 (D4,D5), D3 (four signed 16-bit lanes: -2, 3, -10, 5)
        cpu.vfp.writeDBits(3, (5L shl 48) or (0xFFF6L shl 32) or (3L shl 16) or 0xFFFEL)
        val vmovl = 0xEF800010.toInt() or (0x10 shl 16) or (4 shl 12) or (0xA shl 8) or 3
        // VSHRN.I32 D6, Q2, #1 (imm6=0b011111 -> esize=16, right=16-15=1)
        val vshrn = 0xEF800010.toInt() or (0x1F shl 16) or (6 shl 12) or (0x8 shl 8) or 4
        runThumb32(cpu, vmovl, vshrn)
        assertEquals((3L shl 32) or 0xFFFFFFFEL, cpu.vfp.readDBits(4))
        assertEquals((5L shl 32) or 0xFFFFFFF6L, cpu.vfp.readDBits(5))
        // VSHRN.I32 right by 1 of [0xFFFFFFFE, 3, 0xFFFFFFF6, 5] -> [0xFFFF, 1, 0xFFFB, 2]
        assertEquals((2L shl 48) or (0xFFFBL shl 32) or (1L shl 16) or 0xFFFFL, cpu.vfp.readDBits(6))
    }

    @Test
    fun `NEON saturating VQADD VQSUB and comparisons VCGT VCGE VCEQ_F32`() {
        val cpu = newCpu()
        // D0 = [200, 10, 50, 255, ...] (u8), D1 = [100, 20, 50, 10, ...]
        cpu.vfp.writeDBits(0, 0x00000000FF320AC8L)
        cpu.vfp.writeDBits(1, 0x000000000A321464L)
        // VQADD.U8 D2, D0, D1 : U=1, size=0, Vn=0, Vd=2, opc=0, bit4=1, Vm=1
        val vqadd = 0xFF000010.toInt() or (0 shl 16) or (2 shl 12) or (0x0 shl 8) or 1
        // VQSUB.U8 D3, D0, D1 : U=1, size=0, Vn=0, Vd=3, opc=2, bit4=1, Vm=1
        val vqsub = 0xFF000010.toInt() or (0 shl 16) or (3 shl 12) or (0x2 shl 8) or 1
        // VCGT.U8 D4, D0, D1 : U=1, size=0, Vn=0, Vd=4, opc=3, bit4=0, Vm=1
        val vcgt = 0xFF000000.toInt() or (0 shl 16) or (4 shl 12) or (0x3 shl 8) or 1

        runThumb32(cpu, vqadd, vqsub, vcgt)
        // 200+100=255, 10+20=30, 50+50=100, 255+10=255
        assertEquals(0x00000000FF641EFFL, cpu.vfp.readDBits(2))
        // 200-100=100, 10-20=0, 50-50=0, 255-10=245(0xF5)
        assertEquals(0x00000000F5000064L, cpu.vfp.readDBits(3))
        // 200>100(FF), 10>20(00), 50>50(00), 255>10(FF)
        assertEquals(0x00000000FF0000FFL, cpu.vfp.readDBits(4))

        // VCEQ.F32 / VMAX.F32
        cpu.vfp.writeDBits(5, (2.0f.toRawBits().toLong() shl 32) or (1.5f.toRawBits().toLong() and 0xFFFFFFFFL))
        cpu.vfp.writeDBits(6, (3.0f.toRawBits().toLong() shl 32) or (1.5f.toRawBits().toLong() and 0xFFFFFFFFL))
        val vceqF32 = 0xEF000E00.toInt() or (5 shl 16) or (7 shl 12) or 6
        val vmaxF32 = 0xEF000F00.toInt() or (5 shl 16) or (8 shl 12) or 6
        runThumb32(cpu, vceqF32, vmaxF32)
        assertEquals(0x00000000FFFFFFFFL, cpu.vfp.readDBits(7))
        assertEquals((3.0f.toRawBits().toLong() shl 32) or (1.5f.toRawBits().toLong() and 0xFFFFFFFFL), cpu.vfp.readDBits(8))
    }

    @Test
    fun `NEON VEXT VREV VMVN VCNT VCVT and VDUP from ARM core register`() {
        val cpu = newCpu()
        cpu.vfp.writeDBits(0, 0x0807060504030201L)
        cpu.vfp.writeDBits(1, 0x100F0E0D0C0B0A09L)
        // VEXT.8 D2, D0, D1, #2 : U=0, bit23=1, bits21:20=11, Vn=0, Vd=2, imm4=2, Q=0, bit4=0, Vm=1
        val vext = 0xEFB00000.toInt() or (0 shl 16) or (2 shl 12) or (2 shl 8) or 1
        // VREV32.8 D3, D0 : U=1, bit23=1, bits21:20=11, sz=0, a=0, Vd=3, b=1 (bits11:7=00001), Q=0, Vm=0
        val vrev32 = 0xFFB00000.toInt() or (3 shl 12) or (1 shl 7) or 0
        // VMVN D4, D0 : U=1, sz=0, a=0, b=0xB (bits11:7=01011)
        val vmvn = 0xFFB00000.toInt() or (4 shl 12) or (0xB shl 7) or 0
        // VCNT.8 D5, D0 : U=1, sz=0, a=0, b=0xA
        val vcnt = 0xFFB00000.toInt() or (5 shl 12) or (0xA shl 7) or 0
        // VCVT.F32.S32 D7, D6 : U=1, sz=2, a=3, b=0xC (bits11:7=01100), Vd=7, Vm=6
        cpu.vfp.writeDBits(6, ((-4L and 0xFFFFFFFFL) shl 32) or 10L)
        val vcvt = 0xFFB00000.toInt() or (2 shl 18) or (3 shl 16) or (7 shl 12) or (0xC shl 7) or 6
        // VDUP.32 D8, R0 : 0xEE880B10 (cp=11, bit23=1, B=0, Q=0, L=0, Vd=8, Rt=0, D=0, E=0)
        cpu.writeReg(0, 0xCAFEBABE.toInt())
        val vdupCore = 0xEE880B10.toInt()

        runThumb32(cpu, vext, vrev32, vmvn, vcnt, vcvt, vdupCore)
        assertEquals(0x0A09080706050403L, cpu.vfp.readDBits(2))
        assertEquals(0x0506070801020304L, cpu.vfp.readDBits(3))
        assertEquals(0x0807060504030201L.inv(), cpu.vfp.readDBits(4))
        // bit counts of 1,2,3,4,5,6,7,8 = 1,1,2,1,2,2,3,1
        assertEquals(0x0103020201020101L, cpu.vfp.readDBits(5))
        assertEquals(((-4.0f).toRawBits().toLong() shl 32) or (10.0f.toRawBits().toLong() and 0xFFFFFFFFL), cpu.vfp.readDBits(7))
        assertEquals(0xCAFEBABECAFEBABEuL.toLong(), cpu.vfp.readDBits(8))
    }

    @Test
    fun `NEON VLD1 all-lanes single-lane and VLD2 VST2 interleaved with writeback`() {
        val cpu = newCpu()
        val buf = dataBase
        // Write interleaved u16 pairs: (10, 100), (20, 200), (30, 300), (40, 400)
        val pairs = intArrayOf(10, 100, 20, 200, 30, 300, 40, 400)
        pairs.forEachIndexed { idx, v -> cpu.memory.writeU16(buf + idx * 2, v) }
        cpu.writeReg(0, buf)

        // VLD2.16 {D0, D1}, [R0]! : 0xF920084D (isSingle=0, isLoad=1, Rn=0, Vd=0, type=8, sz=1 (16-bit), Rm=13 writeback)
        val vld2 = 0xF920084D.toInt()
        assertTrue(ArmVfpUnit.isNeonLoadStoreSupported(vld2))
        runThumb32(cpu, vld2)
        assertEquals((40L shl 48) or (30L shl 32) or (20L shl 16) or 10L, cpu.vfp.readDBits(0))
        assertEquals((400L shl 48) or (300L shl 32) or (200L shl 16) or 100L, cpu.vfp.readDBits(1))
        assertEquals(buf + 16, cpu.readReg(0))

        // VLD1.32 {D2[]}, [R1] : isSingle=1, isLoad=1, Rn=1, Vd=2, opc=0xC, sz=2 (32-bit), T=0, Rm=15 (no wb)
        cpu.memory.writeU32(dataBase + 0x100, 0x12345678)
        cpu.writeReg(1, dataBase + 0x100)
        val vld1All = 0xF9A12C8F.toInt()
        assertTrue(ArmVfpUnit.isNeonLoadStoreSupported(vld1All))
        runThumb32(cpu, vld1All)
        assertEquals(0x1234567812345678L, cpu.vfp.readDBits(2))
    }

    @Test
    fun `A32 unimplemented NEON throws ArmEmulationException instead of silently succeeding`() {
        val cpu = newCpu()
        // Unimplemented A32 NEON encoding (cond=0xF, op1=0x2, opc=0xE, bit4=1 -> unsupported)
        val unsupported = 0xF2000E10.toInt()
        assertFalse(ArmVfpUnit.isNeonSupported(unsupported))
        cpu.memory.writeU32(codeBase, unsupported)
        cpu.reset(pc = codeBase, stackPointer = PagedGuestMemory.DEFAULT_STACK_TOP)
        var threw = false
        try {
            cpu.step()
        } catch (_: ArmEmulationException) {
            threw = true
        }
        assertTrue("Expected ArmEmulationException on unsupported A32 NEON op", threw)
    }
}
