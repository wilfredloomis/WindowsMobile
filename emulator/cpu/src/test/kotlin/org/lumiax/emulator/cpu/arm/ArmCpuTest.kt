package org.lumiax.emulator.cpu.arm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.memory.PagedGuestMemory

class ArmCpuTest {
    private val code = 0x00010000
    private val data = 0x00020000

    private fun cpu(vararg instructions: Long): ArmCpu {
        val memory = PagedGuestMemory()
        memory.mapRegion(code, 0x1000, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC)
        memory.mapRegion(data, 0x1000, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        memory.mapRegion(
            PagedGuestMemory.DEFAULT_STACK_BASE,
            PagedGuestMemory.DEFAULT_STACK_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE,
        )
        instructions.forEachIndexed { index, word -> memory.writeU32(code + index * 4, word.toInt()) }
        return ArmCpu(memory).apply { reset(code) }
    }

    @Test
    fun `mov and add immediates update registers`() {
        val cpu = cpu(
            0xE3A00005, // mov r0, #5
            0xE2801003, // add r1, r0, #3
            0xE0812000, // add r2, r1, r0
        )
        repeat(3) { cpu.step() }
        assertEquals(5, cpu.registers[0])
        assertEquals(8, cpu.registers[1])
        assertEquals(13, cpu.registers[2])
        assertEquals(code + 12, cpu.registers[15])
    }

    @Test
    fun `sub sets carry and zero flags`() {
        val cpu = cpu(
            0xE3A00005, // mov r0, #5
            0xE2500005, // subs r0, r0, #5
        )
        cpu.step()
        cpu.step()
        assertEquals(0, cpu.registers[0])
        assertTrue(cpu.zero)
        assertTrue(cpu.carry)
        assertFalse(cpu.negative)
    }

    @Test
    fun `str and ldr round-trip through guest memory`() {
        val memory = PagedGuestMemory()
        memory.mapRegion(code, 0x1000, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE or PagedGuestMemory.PERM_EXEC)
        memory.mapRegion(data, 0x1000, PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE)
        memory.mapRegion(
            PagedGuestMemory.DEFAULT_STACK_BASE,
            PagedGuestMemory.DEFAULT_STACK_SIZE,
            PagedGuestMemory.PERM_READ or PagedGuestMemory.PERM_WRITE,
        )
        val program = longArrayOf(
            0xE3004000, // movw r4, #0x0000
            0xE3404002, // movt r4, #0x0002   -> r4 = 0x00020000
            0xE3A0202A, // mov r2, #42
            0xE5842000, // str r2, [r4]
            0xE5943000, // ldr r3, [r4]
            0xE1D450B0, // ldrh r5, [r4]
            0xE5D46000, // ldrb r6, [r4]
        )
        program.forEachIndexed { index, word -> memory.writeU32(code + index * 4, word.toInt()) }
        val cpu = ArmCpu(memory).apply { reset(code) }
        repeat(program.size) { cpu.step() }
        assertEquals(42, cpu.registers[2])
        assertEquals(42, cpu.registers[3])
        assertEquals(42, cpu.registers[5])
        assertEquals(42, cpu.registers[6])
        assertEquals(42, memory.readU32(data))
        assertEquals(42, memory.readU16(data))
    }

    @Test
    fun `push and pop through stmdb ldmia with sp`() {
        val cpu = cpu(
            0xE3A04007, // mov r4, #7
            0xE92D4010, // push {r4, lr}
            0xE3A04000, // mov r4, #0
            0xE8BD4010, // pop {r4, lr}
        )
        val initialSp = cpu.registers[13]
        cpu.step()
        cpu.step()
        assertEquals(initialSp - 8, cpu.registers[13])
        cpu.step()
        assertEquals(0, cpu.registers[4])
        cpu.step()
        assertEquals(initialSp, cpu.registers[13])
        assertEquals(7, cpu.registers[4])
    }

    @Test
    fun `branch and link then bx lr returns`() {
        val cpu = cpu(
            0xEB000000, // bl +0 -> pc + 8 (index 2)
            0xE3A00001, // mov r0, #1 (return point)
            0xE3A01002, // mov r1, #2 (subroutine)
            0xE12FFF1E, // bx lr
        )
        cpu.step() // bl
        assertEquals(code + 8, cpu.registers[15])
        assertEquals(code + 4, cpu.registers[14])
        cpu.step() // mov r1, #2
        assertEquals(2, cpu.registers[1])
        cpu.step() // bx lr
        assertEquals(code + 4, cpu.registers[15])
        cpu.step() // mov r0, #1
        assertEquals(1, cpu.registers[0])
    }

    @Test
    fun `conditional branch skips when condition fails`() {
        val cpu = cpu(
            0xE3A00000, // mov r0, #0
            0xE3500000, // cmp r0, #0  -> Z=1
            0x0A000000, // beq +0 -> pc + 8 = index 4
            0xE3A01001, // mov r1, #1 (skipped)
            0xE3A01002, // mov r1, #2
        )
        cpu.step()
        cpu.step()
        cpu.step()
        assertEquals(code + 16, cpu.registers[15])
        cpu.step()
        assertEquals(2, cpu.registers[1])
    }

    @Test
    fun `multiply and long multiply`() {
        val cpu = cpu(
            0xE3A00006, // mov r0, #6
            0xE3A01007, // mov r1, #7
            0xE0020091, // mul r2, r1, r0 -> 42
            0xE0810192, // umull r0, r1, r2, r1 -> r0:r1 = 42*7
        )
        repeat(4) { cpu.step() }
        assertEquals(42, cpu.registers[2])
        assertEquals(294, cpu.registers[0])
        assertEquals(0, cpu.registers[1])
    }

    @Test
    fun `shifted register operand uses lsl`() {
        val cpu = cpu(
            0xE3A00003, // mov r0, #3
            0xE1A01100, // mov r1, r0, lsl #2 -> 12
            0xE1A02180, // mov r2, r0, lsl #3 -> 24
        )
        repeat(3) { cpu.step() }
        assertEquals(12, cpu.registers[1])
        assertEquals(24, cpu.registers[2])
    }

    @Test
    fun `svc invokes the host handler`() {
        val cpu = cpu(0xEF000123) // svc #0x123
        var seen = -1
        cpu.onSupervisorCall = { _, immediate -> seen = immediate }
        cpu.step()
        assertEquals(0x123, seen)
    }

    @Test
    fun `undefined coprocessor access reports address and encoding`() {
        val cpu = cpu(0xEE000010) // mcr p0, ... with no handler
        val error = runCatching { cpu.step() }.exceptionOrNull()
        assertTrue(error is ArmEmulationException)
        assertTrue(error!!.message!!.contains("0x00010000"))
    }
}
