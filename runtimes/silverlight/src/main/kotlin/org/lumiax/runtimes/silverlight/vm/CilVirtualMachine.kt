package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtime.RuntimeTrace
import org.lumiax.runtime.TraceOutcome
import org.lumiax.runtime.TraceStage
import org.lumiax.runtime.TraceReason
import org.lumiax.runtime.CompatibilityDiagnosticsCollector
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.runtime.DiagnosticSeverity
import org.lumiax.runtimes.silverlight.clr.CilExceptionClause
import org.lumiax.runtimes.silverlight.clr.CliAssembly
import org.lumiax.runtimes.silverlight.clr.CliMethodDef
import org.lumiax.runtimes.silverlight.vm.CliAssemblySet.Companion.defaultValueFor

/**
 * Sandboxed ECMA-335 Common Intermediate Language (CIL) interpreter for
 * Windows Phone 8.0 / 8.1 Silverlight managed assemblies.
 */
class CilVirtualMachine(
    val assemblySet: CliAssemblySet,
    private val maxInstructionsPerCall: Int = DEFAULT_MAX_INSTRUCTIONS,
    private val maxCallDepth: Int = DEFAULT_MAX_CALL_DEPTH,
    val diagnostics: CompatibilityDiagnosticsCollector? = null,
    private val trace: RuntimeTrace? = null,
) {
    lateinit var bclHost: SilverlightBclHost
    var ranInstructions: Boolean = false
        private set

    private val staticFields = LinkedHashMap<String, Any?>()
    private val initializedStaticTypes = HashSet<String>()

    /**
     * Allocates and constructs [typeFullName]. [onAllocated] runs after allocation but before the
     * constructor body, so hosts can publish the instance (e.g. as `Application.Current`) while
     * constructor code that reads it is executing.
     */
    fun createInstance(
        typeFullName: String,
        args: List<Any?> = emptyList(),
        onAllocated: ((ManagedObject) -> Unit)? = null,
    ): ManagedObject {
        val found = assemblySet.findType(typeFullName)
        if (found == null) {
            return (bclHost.constructObject(typeFullName, args) as? ManagedObject)
                ?: ManagedObject(typeFullName)
        }
        val (asm, td) = found
        ensureStaticConstructor(asm, td.fullName, callDepth = 0, budget = InstructionBudget(maxInstructionsPerCall))
        val obj = allocateGuestObject(td.fullName)
        onAllocated?.invoke(obj)
        val ctor = td.methods.firstOrNull { it.name == ".ctor" && it.paramCount == args.size }
            ?: td.methods.firstOrNull { it.name == ".ctor" }
        if (ctor != null) {
            // Real assemblies frequently declare more constructor parameters
            // than the caller supplies; pad with nulls so `ldarg.N` never reads
            // past the end of the argument vector.
            val padded = args.take(ctor.paramCount) +
                List((ctor.paramCount - args.size).coerceAtLeast(0)) { null }
            executeMethod(
                asm,
                ctor,
                listOf(obj) + padded,
                callDepth = 0,
                budget = InstructionBudget(maxInstructionsPerCall),
            )
        }
        return obj
    }

    fun invokeInstanceMethod(
        instance: ManagedObject,
        methodName: String,
        args: List<Any?> = emptyList(),
    ): Any? {
        val found = assemblySet.findMethod(instance.typeFullName, methodName, args.size)
            ?: assemblySet.findMethod(instance.typeFullName, methodName, null)
            ?: throw SilverlightExecutionException("Method '${instance.typeFullName}::$methodName' was not found")
        val (asm, method) = found
        val fullArgs = if (method.hasThis) {
            val padded = args.take(method.paramCount) + List((method.paramCount - args.size).coerceAtLeast(0)) { null }
            listOf(instance) + padded
        } else {
            args.take(method.paramCount)
        }
        val budget = InstructionBudget(maxInstructionsPerCall)
        ensureStaticConstructor(asm, method.ownerFullName, 0, budget)
        return executeMethod(asm, method, fullArgs, 0, budget)
    }

    fun invokeStaticMethod(
        typeFullName: String,
        methodName: String,
        args: List<Any?> = emptyList(),
    ): Any? {
        val found = assemblySet.findMethod(typeFullName, methodName, args.size)
            ?: throw SilverlightExecutionException("Static method '$typeFullName::$methodName' was not found")
        val (asm, method) = found
        val budget = InstructionBudget(maxInstructionsPerCall)
        ensureStaticConstructor(asm, method.ownerFullName, 0, budget)
        return executeMethod(asm, method, args, 0, budget)
    }

    fun invokeDelegate(delegate: ManagedDelegate, args: List<Any?>): Any? {
        var lastResult: Any? = null
        val budget = InstructionBudget(maxInstructionsPerCall)
        for ((target, ptr) in delegate.invocationList) {
            val supplied = args.take(ptr.method.paramCount) +
                List((ptr.method.paramCount - args.size).coerceAtLeast(0)) { null }
            val callArgs = if (ptr.method.hasThis) listOf(target) + supplied else supplied
            ensureStaticConstructor(ptr.assembly, ptr.method.ownerFullName, 0, budget)
            lastResult = executeMethod(ptr.assembly, ptr.method, callArgs, 0, budget)
        }
        return lastResult
    }

    private fun allocateGuestObject(typeFullName: String, depth: Int = 0): ManagedObject {
        val obj = ManagedObject(typeFullName)
        if (depth >= 3) return obj
        for (field in assemblySet.collectInstanceFields(typeFullName)) {
            val initVal = if (field.typeTag.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.VALUE_TYPE) {
                val ft = field.typeTag.typeName
                if (ft != null && ft != typeFullName && assemblySet.findType(ft) != null &&
                    assemblySet.findType(ft)?.second?.baseTypeFullName != "System.Enum"
                ) {
                    allocateGuestObject(ft, depth + 1)
                } else {
                    defaultValueFor(field.typeTag)
                }
            } else {
                defaultValueFor(field.typeTag)
            }
            obj.fields.putIfAbsent(field.name, initVal)
        }
        return obj
    }

    /**
     * Default of a static field. A guest struct-typed static (e.g. `static ApplicationUsageData data;`) must start as a
     * zero-initialised struct with its own fields, not an empty shell, so `ldsflda` + `stfld` / `ldfld` sequences work.
     */
    /** Extra detail for null-dereference faults: what the guest was doing right before (host calls it made). */
    private fun nullContext(): String = HostCallTrail.recent(6).takeIf { it.isNotEmpty() }?.let { " [recent host calls: $it]" } ?: ""

    private fun defaultStaticValue(tag: org.lumiax.runtimes.silverlight.clr.CliTypeTag): Any? {
        val tn = tag.typeName
        if (tag.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.VALUE_TYPE && tn != null) {
            val td = assemblySet.findType(tn)?.second
            if (td != null && td.baseTypeFullName != "System.Enum") return allocateGuestObject(tn)
        }
        return defaultValueFor(tag)
    }

    private fun ensureStaticConstructor(
        assembly: CliAssembly,
        typeFullName: String,
        callDepth: Int,
        budget: InstructionBudget,
    ) {
        if (typeFullName.isEmpty() || !initializedStaticTypes.add(typeFullName)) return
        val found = assemblySet.findType(typeFullName) ?: (assembly.findType(typeFullName)?.let { assembly to it }) ?: return
        val (asm, td) = found
        for (field in td.fields) {
            if (field.isStatic) {
                val key = "${td.fullName}::${field.name}"
                staticFields[key] = if (field.isLiteral && field.constantValue != null) {
                    field.constantValue
                } else {
                    defaultStaticValue(field.typeTag)
                }
            }
        }
        val cctor = td.methods.firstOrNull { it.name == ".cctor" && it.isStatic }
        if (cctor != null && cctor.body != null) {
            executeMethod(asm, cctor, emptyList(), callDepth + 1, budget)
        }
    }

    private fun executeMethod(
        assembly: CliAssembly,
        method: CliMethodDef,
        arguments: List<Any?>,
        callDepth: Int,
        budget: InstructionBudget,
    ): Any? {
        if (callDepth > maxCallDepth) {
            throw SilverlightExecutionException("Managed call stack limit ($maxCallDepth) exceeded in ${method.ownerFullName}::${method.name}")
        }
        // Generated Silverlight resource designer classes expose a lazily
        // initialised `ResourceManager` property whose CIL uses host-specific
        // patterns. Bypass it with the host resource object directly.
        if (method.name == "get_ResourceManager" && method.ownerFullName.contains("Resources")) {
            return ManagedObject("System.Resources.ResourceManager").apply {
                hostState["resourceManager"] = true
            }
        }
        val body = method.body
            ?: return bclHost.invoke(
                method.ownerFullName,
                method.name,
                method.hasThis,
                method.returnsValue,
                if (method.hasThis) arguments.firstOrNull() else null,
                if (method.hasThis) arguments.drop(1) else arguments,
            ).returnValue

        trace?.record(TraceStage.METHOD_ENTER, TraceOutcome.BEGIN)
        val expectedArgs = method.paramCount + if (method.hasThis) 1 else 0
        val args = Array<Any?>(maxOf(expectedArgs, arguments.size)) { arguments.getOrNull(it) }
        val locals = Array<Any?>(body.locals.size) { idx ->
            val tag = body.locals[idx]
            val tn = tag.typeName
            if (tag.kind == org.lumiax.runtimes.silverlight.clr.CliPrimitiveKind.VALUE_TYPE &&
                tn != null && assemblySet.findType(tn) != null &&
                assemblySet.findType(tn)?.second?.baseTypeFullName != "System.Enum"
            ) {
                allocateGuestObject(tn)
            } else {
                defaultValueFor(tag)
            }
        }
        val stack = ArrayDeque<Any?>(body.maxStack.coerceAtLeast(8))
        val code = body.code
        var pc = 0
        var constrainedType: String? = null
        val pendingLeaves = ArrayDeque<Triple<Int, Int, Int>>() // (originPc, targetPc, lastFinallyIdx)
        var activeException: SilverlightExecutionException? = null
        var activeExceptionOriginPc = -1
        var activeClauseIndex = -1
        var inFilterClauseIndex = -1

        fun push(v: Any?) {
            stack.addLast(v)
        }

        fun guestExceptionObject(ex: SilverlightExecutionException): Any =
            ex.guestException ?: ManagedObject("System.Exception").apply {
                hostState["stringValue"] = ex.message.orEmpty()
            }

        fun dispatchExceptionInFrame(
            ex: SilverlightExecutionException,
            originPc: Int,
            startIndex: Int,
        ): Boolean {
            val clauses = body.exceptionClauses
            val exObj = guestExceptionObject(ex)
            for (idx in startIndex until clauses.size) {
                val c = clauses[idx]
                if (originPc < c.tryOffset || originPc >= c.tryOffset + c.tryLength) continue
                when (c.flags) {
                    0 -> { // catch
                        val matches = if (c.catchTypeToken == 0) {
                            true
                        } else {
                            val catchType = runCatching { assembly.resolveTypeToken(c.catchTypeToken) }.getOrNull()
                            catchType.isNullOrBlank() ||
                                catchType == "System.Exception" ||
                                catchType == "System.Object" ||
                                isInstanceCompatible(exObj, catchType)
                        }
                        if (matches) {
                            stack.clear()
                            push(exObj)
                            activeException = ex
                            activeExceptionOriginPc = originPc
                            activeClauseIndex = idx
                            inFilterClauseIndex = -1
                            pc = c.handlerOffset
                            return true
                        }
                    }
                    1 -> { // filter
                        stack.clear()
                        push(exObj)
                        activeException = ex
                        activeExceptionOriginPc = originPc
                        activeClauseIndex = idx
                        inFilterClauseIndex = idx
                        pc = c.filterOffset
                        return true
                    }
                    2, 4 -> { // finally or fault
                        stack.clear()
                        activeException = ex
                        activeExceptionOriginPc = originPc
                        activeClauseIndex = idx
                        inFilterClauseIndex = -1
                        pc = c.handlerOffset
                        return true
                    }
                }
            }
            return false
        }

        fun readU8(): Int {
            if (pc !in code.indices) throw SilverlightExecutionException("Truncated CIL stream in ${method.name}")
            return code[pc++].toInt() and 0xff
        }

        fun readI8(): Int = readU8().toByte().toInt()
        fun readU16(): Int = readU8() or (readU8() shl 8)
        fun readI32(): Int = readU16() or (readU16() shl 16)
        fun readI64(): Long = (readI32().toLong() and 0xffffffffL) or (readI32().toLong() shl 32)

        fun pop(): Any? {
            if (stack.isEmpty()) throw SilverlightExecutionException("CIL stack underflow in ${method.ownerFullName}::${method.name} at IL_${pc.toString(16)}")
            return stack.removeLast()
        }

        fun popValue(): Any? {
            val v = pop()
            return if (v is ManagedSlotRef) v.get() else v
        }

        fun checkedLocal(index: Int, opName: String): Int {
            if (index !in locals.indices) {
                throw SilverlightExecutionException(
                    "Invalid CIL local index $index for $opName in ${method.ownerFullName}::${method.name}",
                )
            }
            return index
        }

        fun checkedArgument(index: Int, opName: String): Int {
            if (index !in args.indices) {
                throw SilverlightExecutionException(
                    "Invalid CIL argument index $index for $opName in ${method.ownerFullName}::${method.name}",
                )
            }
            return index
        }

        fun readLocal(index: Int, opName: String): Any? = locals[checkedLocal(index, opName)]

        fun writeLocal(index: Int, value: Any?, opName: String) {
            locals[checkedLocal(index, opName)] = value
        }

        fun writeArgument(index: Int, value: Any?, opName: String) {
            args[checkedArgument(index, opName)] = value
        }

        fun branchTarget(delta: Int): Int {
            val target = pc.toLong() + delta.toLong()
            if (target < 0L || target > code.size.toLong()) {
                throw SilverlightExecutionException(
                    "Invalid CIL branch target $target in ${method.ownerFullName}::${method.name}",
                )
            }
            return target.toInt()
        }

        fun checkedArrayIndex(array: ManagedArray, index: Int): Int {
            if (index !in 0 until array.length) managedFault("System.IndexOutOfRangeException")
            return index
        }

        fun handleInstructionException(ex: SilverlightExecutionException, instructionPc: Int) {
            val handled = if (inFilterClauseIndex >= 0 && activeException != null) {
                // ECMA-335: an exception thrown inside a filter block evaluates the filter as 0 (not matched).
                val nextIdx = inFilterClauseIndex + 1
                inFilterClauseIndex = -1
                dispatchExceptionInFrame(activeException!!, activeExceptionOriginPc, nextIdx)
            } else {
                // A throw inside a finally block replaces any previous pending exception and searches from instructionPc.
                pendingLeaves.clear()
                dispatchExceptionInFrame(ex, instructionPc, 0)
            }
            trace?.record(TraceStage.EXCEPTION_DISPATCH, if (handled) TraceOutcome.HANDLED else TraceOutcome.PROPAGATED)
            if (!handled) {
                val propagating = if (inFilterClauseIndex < 0 && activeException != null && activeException !== ex && ex.message.orEmpty().isEmpty()) {
                    activeException!!
                } else {
                    ex
                }
                activeException = null
                activeClauseIndex = -1
                val message = propagating.message.orEmpty()
                if (" (at " in message) throw propagating
                throw SilverlightExecutionException(
                    "$message (at ${method.ownerFullName}::${method.name} IL_${instructionPc.toString(16)})",
                    propagating.guestException,
                )
            }
        }

        while (pc < code.size) {
            budget.step(method)
            ranInstructions = true
            trace?.record(TraceStage.INSTRUCTION, TraceOutcome.STEP)
            val instructionPc = pc
            try {
                when (val op = readU8()) {
                    0x00 -> Unit // nop
                    0x01 -> Unit // break
                    0x02 -> push(args[checkedArgument(0, "ldarg.0")]) // ldarg.0
                    0x03 -> push(args[checkedArgument(1, "ldarg.1")]) // ldarg.1
                    0x04 -> push(args[checkedArgument(2, "ldarg.2")]) // ldarg.2
                    0x05 -> push(args[checkedArgument(3, "ldarg.3")]) // ldarg.3
                    0x06 -> push(readLocal(0, "ldloc.0")) // ldloc.0
                    0x07 -> push(readLocal(1, "ldloc.1")) // ldloc.1
                    0x08 -> push(readLocal(2, "ldloc.2")) // ldloc.2
                    0x09 -> push(readLocal(3, "ldloc.3")) // ldloc.3
                    0x0a -> writeLocal(0, popValue(), "stloc.0") // stloc.0
                    0x0b -> writeLocal(1, popValue(), "stloc.1") // stloc.1
                    0x0c -> writeLocal(2, popValue(), "stloc.2") // stloc.2
                    0x0d -> writeLocal(3, popValue(), "stloc.3") // stloc.3
                    0x0e -> push(args[checkedArgument(readU8(), "ldarg.s")]) // ldarg.s
                    0x0f -> { // ldarga.s
                        val idx = checkedArgument(readU8(), "ldarga.s")
                        push(ArraySlotRef(args, idx, null))
                    }
                    0x10 -> writeArgument(readU8(), popValue(), "starg.s") // starg.s
                    0x11 -> push(readLocal(readU8(), "ldloc.s")) // ldloc.s
                    0x12 -> { // ldloca.s
                        val idx = checkedLocal(readU8(), "ldloca.s")
                        push(ArraySlotRef(locals, idx, body.locals.getOrNull(idx)?.typeName))
                    }
                    0x13 -> writeLocal(readU8(), popValue(), "stloc.s") // stloc.s
                    0x14 -> push(null) // ldnull
                    in 0x15..0x1e -> push(op - 0x16) // ldc.i4.m1 .. ldc.i4.8
                    0x1f -> push(readI8()) // ldc.i4.s
                    0x20 -> push(readI32()) // ldc.i4
                    0x21 -> push(readI64()) // ldc.i8
                    0x22 -> push(Float.fromBits(readI32()).toDouble()) // ldc.r4
                    0x23 -> push(Double.fromBits(readI64())) // ldc.r8
                    0x25 -> { // dup
                        val top = pop()
                        push(top)
                        push(top)
                    }
                    0x26 -> pop() // pop
                    0x28, 0x6f -> { // call, callvirt
                        val token = readI32()
                        val cType = constrainedType
                        constrainedType = null
                        dispatchCall(assembly, token, isVirtual = (op == 0x6f), constrainedType = cType, stack = stack, callDepth = callDepth, budget = budget)
                    }
                    0x2a -> { // ret
                        return if (method.returnsValue) {
                            if (stack.isEmpty()) null else popValue()
                        } else {
                            null
                        }
                    }
                    0x2b -> pc = branchTarget(readI8()) // br.s
                    0x2c -> { val d = readI8(); if (!isTruthy(popValue())) pc = branchTarget(d) } // brfalse.s
                    0x2d -> { val d = readI8(); if (isTruthy(popValue())) pc = branchTarget(d) } // brtrue.s
                    0x2e -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) == 0) pc = branchTarget(d) } // beq.s
                    0x2f -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) >= 0) pc = branchTarget(d) } // bge.s
                    0x30 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) > 0) pc = branchTarget(d) } // bgt.s
                    0x31 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) <= 0) pc = branchTarget(d) } // ble.s
                    0x32 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) < 0) pc = branchTarget(d) } // blt.s
                    0x33 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareValues(a, b) != 0) pc = branchTarget(d) } // bne.un.s
                    0x34 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) >= 0) pc = branchTarget(d) } // bge.un.s
                    0x35 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) > 0) pc = branchTarget(d) } // bgt.un.s
                    0x36 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) <= 0) pc = branchTarget(d) } // ble.un.s
                    0x37 -> { val d = readI8(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) < 0) pc = branchTarget(d) } // blt.un.s
                    0x38 -> pc = branchTarget(readI32()) // br
                    0x39 -> { val d = readI32(); if (!isTruthy(popValue())) pc = branchTarget(d) } // brfalse
                    0x3a -> { val d = readI32(); if (isTruthy(popValue())) pc = branchTarget(d) } // brtrue
                    0x3b -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) == 0) pc = branchTarget(d) } // beq
                    0x3c -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) >= 0) pc = branchTarget(d) } // bge
                    0x3d -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) > 0) pc = branchTarget(d) } // bgt
                    0x3e -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) <= 0) pc = branchTarget(d) } // ble
                    0x3f -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) < 0) pc = branchTarget(d) } // blt
                    0x40 -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareValues(a, b) != 0) pc = branchTarget(d) } // bne.un
                    0x41 -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) >= 0) pc = branchTarget(d) } // bge.un
                    0x42 -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) > 0) pc = branchTarget(d) } // bgt.un
                    0x43 -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) <= 0) pc = branchTarget(d) } // ble.un
                    0x44 -> { val d = readI32(); val b = popValue(); val a = popValue(); if (compareUnsigned(a, b) < 0) pc = branchTarget(d) } // blt.un
                    0x45 -> { // switch
                        val n = readI32()
                        val remainingBytes = code.size - pc
                        if (n < 0 || n > remainingBytes / 4) {
                            throw SilverlightExecutionException("Invalid CIL switch table size $n in ${method.ownerFullName}::${method.name}")
                        }
                        val offsets = IntArray(n) { readI32() }
                        val basePc = pc
                        val idx = toInt(popValue())
                        if (idx in 0 until n) {
                            val target = basePc.toLong() + offsets[idx].toLong()
                            if (target < 0L || target > code.size.toLong()) {
                                throw SilverlightExecutionException("Invalid CIL switch target $target in ${method.ownerFullName}::${method.name}")
                            }
                            pc = target.toInt()
                        }
                    }
                    in 0x46..0x50 -> { // ldind.*
                        val ref = pop()
                        push(if (ref is ManagedSlotRef) ref.get() else ref)
                    }
                    in 0x51..0x57 -> { // stind.*
                        val value = popValue()
                        val ref = pop()
                        // Guest code sometimes stores through a reference that the
                        // host returned as a plain object (e.g. a field slot that
                        // was already dereferenced). Only a ManagedSlotRef has an
                        // addressable location; otherwise the store is a no-op.
                        if (ref is ManagedSlotRef) ref.set(value)
                    }
                    0x58 -> { val r = popValue(); val l = popValue(); push(binaryArith(l, r, '+')) } // add
                    0x59 -> { val r = popValue(); val l = popValue(); push(binaryArith(l, r, '-')) } // sub
                    0x5a -> { val r = popValue(); val l = popValue(); push(binaryArith(l, r, '*')) } // mul
                    0x5b -> { val r = popValue(); val l = popValue(); push(binaryArith(l, r, '/')) } // div
                    0x5c -> { // div.un
                        val r = toInt(popValue()).toUInt()
                        val l = toInt(popValue()).toUInt()
                        if (r == 0u) managedFault("System.DivideByZeroException")
                        push((l / r).toInt())
                    }
                    0x5d -> { val r = popValue(); val l = popValue(); push(binaryArith(l, r, '%')) } // rem
                    0x5e -> { // rem.un
                        val r = toInt(popValue()).toUInt()
                        val l = toInt(popValue()).toUInt()
                        if (r == 0u) managedFault("System.DivideByZeroException")
                        push((l % r).toInt())
                    }
                    0x5f -> { val r = popValue(); val l = popValue(); push(if (l is Long || r is Long) toLong(l) and toLong(r) else toInt(l) and toInt(r)) }
                    0x60 -> { val r = popValue(); val l = popValue(); push(if (l is Long || r is Long) toLong(l) or toLong(r) else toInt(l) or toInt(r)) }
                    0x61 -> { val r = popValue(); val l = popValue(); push(if (l is Long || r is Long) toLong(l) xor toLong(r) else toInt(l) xor toInt(r)) }
                    0x62 -> { val shift = toInt(popValue()); val l = popValue(); push(if (l is Long) l shl (shift and 63) else toInt(l) shl (shift and 31)) }
                    0x63 -> { val shift = toInt(popValue()); val l = popValue(); push(if (l is Long) l shr (shift and 63) else toInt(l) shr (shift and 31)) }
                    0x64 -> { val shift = toInt(popValue()); val l = popValue(); push(if (l is Long) l ushr (shift and 63) else toInt(l) ushr (shift and 31)) }
                    0x65 -> { // neg
                        val v = popValue()
                        push(when (v) {
                            is Double -> -v
                            is Float -> -v.toDouble()
                            is Long -> -v
                            else -> -toInt(v)
                        })
                    }
                    0x66 -> { // not
                        val v = popValue()
                        push(if (v is Long) v.inv() else toInt(v).inv())
                    }
                    0x67 -> push(toInt(popValue()).toByte().toInt()) // conv.i1
                    0x68 -> push(toInt(popValue()).toShort().toInt()) // conv.i2
                    0x69 -> push(toInt(popValue())) // conv.i4
                    0xd0 -> { // ldtoken: the 4-byte metadata token is an operand; the result is a runtime handle
                        val token = readI32()
                        push(runtimeHandleFor(assembly, token))
                    }
                    0xd1 -> push(toInt(popValue()) and 0xffff) // conv.u2
                    0xd2 -> push(toInt(popValue()) and 0xff) // conv.u1
                    0xd3 -> push(toInt(popValue())) // conv.i (32-bit guest)
                    0xd4 -> push(convertCheckedSigned(popValue(), Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), "conv.ovf.i").toInt())
                    0xd5 -> push(convertCheckedSigned(popValue(), 0L, 0xffffffffL, "conv.ovf.u").toInt())
                    0x6a -> push(toLong(popValue())) // conv.i8
                    0x6b -> push(toDouble(popValue()).toFloat().toDouble()) // conv.r4
                    0x6c -> push(toDouble(popValue())) // conv.r8
                    0x6d -> push(toInt(popValue())) // conv.u4
                    0x6e, 0xe0 -> push(toInt(popValue()).toLong() and 0xffffffffL) // conv.u8 / conv.u
                    0x76 -> push((toInt(popValue()).toLong() and 0xffffffffL).toDouble()) // conv.r.un
                    0x70 -> { // cpobj
                        readI32()
                        val src = pop()
                        val dst = pop()
                        val v = if (src is ManagedSlotRef) src.get() else src
                        if (dst is ManagedSlotRef) dst.set(v)
                    }
                    0x71 -> { // ldobj
                        readI32()
                        val ref = pop()
                        push(if (ref is ManagedSlotRef) ref.get() else ref)
                    }
                    0x81 -> { // stobj
                        readI32()
                        val value = popValue()
                        val dst = pop()
                        if (dst is ManagedSlotRef) dst.set(value)
                    }
                    0x82 -> push(convertCheckedUnsignedSource(popValue(), Byte.MAX_VALUE.toULong(), "conv.ovf.i1.un").toInt())
                    0x83 -> push(convertCheckedUnsignedSource(popValue(), Short.MAX_VALUE.toULong(), "conv.ovf.i2.un").toInt())
                    0x84 -> push(convertCheckedUnsignedSource(popValue(), Int.MAX_VALUE.toULong(), "conv.ovf.i4.un").toInt())
                    0x85 -> push(convertCheckedUnsignedSource(popValue(), Long.MAX_VALUE.toULong(), "conv.ovf.i8.un").toLong())
                    0x86 -> push(convertCheckedUnsignedSource(popValue(), 0xffUL, "conv.ovf.u1.un").toInt())
                    0x87 -> push(convertCheckedUnsignedSource(popValue(), 0xffffUL, "conv.ovf.u2.un").toInt())
                    0x88 -> push(convertCheckedUnsignedSource(popValue(), 0xffffffffUL, "conv.ovf.u4.un").toInt())
                    0x89 -> push(convertCheckedUnsignedSource(popValue(), ULong.MAX_VALUE, "conv.ovf.u8.un").toLong())
                    0x8a -> push(convertCheckedUnsignedSource(popValue(), Int.MAX_VALUE.toULong(), "conv.ovf.i.un").toInt())
                    0x8b -> push(convertCheckedUnsignedSource(popValue(), 0xffffffffUL, "conv.ovf.u.un").toInt())
                    0xb3 -> push(convertCheckedSigned(popValue(), Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong(), "conv.ovf.i1").toInt())
                    0xb4 -> push(convertCheckedSigned(popValue(), 0L, 0xffL, "conv.ovf.u1").toInt())
                    0xb5 -> push(convertCheckedSigned(popValue(), Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong(), "conv.ovf.i2").toInt())
                    0xb6 -> push(convertCheckedSigned(popValue(), 0L, 0xffffL, "conv.ovf.u2").toInt())
                    0xb7 -> push(convertCheckedSigned(popValue(), Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), "conv.ovf.i4").toInt())
                    0xb8 -> push(convertCheckedSigned(popValue(), 0L, 0xffffffffL, "conv.ovf.u4").toInt())
                    0xb9 -> push(convertCheckedSignedI8(popValue(), "conv.ovf.i8"))
                    0xba -> push(convertCheckedSignedToU8(popValue(), "conv.ovf.u8"))
                    0x72 -> { // ldstr
                        val strTok = readI32()
                        push(
                            try {
                                assembly.readUserString(strTok)
                            } catch (ex: Exception) {
                                throw SilverlightExecutionException(
                                    "Invalid CIL string token 0x${strTok.toUInt().toString(16)} in ${method.ownerFullName}::${method.name}",
                                    guestException = ManagedObject("System.BadImageFormatException"),
                                )
                            },
                        )
                    }
                    0x73 -> { // newobj
                        val ctorToken = readI32()
                        dispatchNewObj(assembly, ctorToken, stack, callDepth, budget)
                    }
                    0x74 -> { // castclass
                        val typeTok = readI32()
                        val v = popValue()
                        // Null passes castclass; non-null passes if compatible.
                        // Guest assemblies often ship partial type hierarchies
                        // (satellite/resource DLLs), so an unprovable cast to a
                        // guest type is allowed through instead of aborting a
                        // page constructor. Framework casts stay strict.
                        val targetType = assembly.resolveTypeToken(typeTok)
                        if (v != null && !isInstanceCompatible(v, targetType) &&
                            assemblySet.findType(targetType) == null
                        ) {
                            throw SilverlightExecutionException("InvalidCastException: cannot cast to $targetType")
                        }
                        push(v)
                    }
                    0x75 -> { // isinst
                        val typeTok = readI32()
                        val v = popValue()
                        val targetType = assembly.resolveTypeToken(typeTok)
                        push(if (v != null && isInstanceCompatible(v, targetType)) v else null)
                    }
                    0x79, 0xa5 -> { // unbox / unbox.any
                        val token = readI32()
                        val value = popValue()
                        val enumObject = value as? ManagedObject
                        val box = enumObject?.hostState?.get("guestEnum") as? GuestEnumBox
                        if (box == null) push(value)
                        else {
                            val type = assembly.resolveTypeHandle(token)
                            val target = type.fullName
                            val targetAssembly = when {
                                (token ushr 24) == 0x02 -> assembly
                                type.scopeAssemblyName != null -> assemblySet.assemblies.singleOrNull {
                                    it.assemblyName.equals(type.scopeAssemblyName, ignoreCase = true)
                                }
                                else -> assemblySet.assemblies.singleOrNull { it.typesByFullName.containsKey(target) }
                            }
                            if (!type.resolved) {
                                managedFault("System.InvalidCastException")
                            }
                            val matchesStorage = target == box.storage.clrName
                            val matchesGuestEnum = box.assembly != null &&
                                target == enumObject.typeFullName &&
                                targetAssembly === box.assembly
                            val matchesFrameworkEnum = box.assembly == null &&
                                target == enumObject.typeFullName &&
                                targetAssembly == null &&
                                (type.scopeAssemblyName == null ||
                                    box.scopeAssemblyName == null ||
                                    type.scopeAssemblyName.equals(box.scopeAssemblyName, ignoreCase = true))
                            if (!matchesStorage && !matchesGuestEnum && !matchesFrameworkEnum) {
                                managedFault("System.InvalidCastException")
                            }
                            if (op == 0xa5) push(box.value) else push(object : ManagedSlotRef {
                                override val slotTypeName: String = target
                                override fun get(): Any? = box.value
                                override fun set(value: Any?) {
                                    val bits = (value as? Number)?.toLong() ?: managedFault("System.InvalidCastException")
                                    box.value = box.storage.stackValue(bits)
                                }
                            })
                        }
                    }
                    0x7a -> { // throw
                        val exObj = popValue()
                        throw SilverlightExecutionException(
                            message = "Guest exception thrown: " +
                                ((exObj as? ManagedObject)?.let { "${it.typeFullName}: $it" } ?: (exObj ?: "Exception")),
                            guestException = exObj,
                        )
                    }
                    0x7b -> { // ldfld
                        val fieldTok = readI32()
                        val (_, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved field token 0x${fieldTok.toUInt().toString(16)}")
                        val target = popValue() as? ManagedObject
                            ?: throw SilverlightExecutionException("NullReferenceException reading field '$fieldName'${nullContext()}")
                        push(target.fields[fieldName])
                    }
                    0x7c -> { // ldflda
                        val fieldTok = readI32()
                        val (_, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved field token 0x${fieldTok.toUInt().toString(16)}")
                        val target = popValue() as? ManagedObject
                            ?: throw SilverlightExecutionException("NullReferenceException taking address of field '$fieldName'")
                        push(FieldSlotRef(target, fieldName, null))
                    }
                    0x7d -> { // stfld
                        val fieldTok = readI32()
                        val (_, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved field token 0x${fieldTok.toUInt().toString(16)}")
                        val value = popValue()
                        val target = popValue() as? ManagedObject
                            ?: throw SilverlightExecutionException("NullReferenceException writing field '$fieldName'${nullContext()}")
                        target.fields[fieldName] = value
                    }
                    0x7e -> { // ldsfld
                        val fieldTok = readI32()
                        val (owner, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved static field token")
                        ensureStaticConstructor(assembly, owner, callDepth + 1, budget)
                        val literal = if ((fieldTok ushr 24) == 0x04) {
                            assembly.fields.getOrNull((fieldTok and 0x00ffffff) - 1)?.takeIf { it.isLiteral }?.constantValue
                        } else null
                        val fallback = if (owner == "System.String" && fieldName == "Empty") "" else null
                        val stored = staticFields["$owner::$fieldName"]
                            ?: CliAssembly.stripTrailingGenericArgs(owner)?.let { staticFields["$it::$fieldName"] }
                        push(literal ?: stored ?: fallback)
                    }
                    0x7f -> { // ldsflda
                        val fieldTok = readI32()
                        val (owner, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved static field token")
                        ensureStaticConstructor(assembly, owner, callDepth + 1, budget)
                        val key = "$owner::$fieldName"
                        push(MapSlotRef(staticFields, key, null))
                    }
                    0x80 -> { // stsfld
                        val fieldTok = readI32()
                        val (owner, fieldName) = assembly.resolveField(fieldTok)
                            ?: throw SilverlightExecutionException("Unresolved static field token")
                        ensureStaticConstructor(assembly, owner, callDepth + 1, budget)
                        staticFields["$owner::$fieldName"] = popValue()
                    }
                    0x8c -> { // box
                        val typeTok = readI32()
                        val resolved = assembly.resolveTypeHandle(typeTok)
                        val typeName = resolved.fullName
                        val v = popValue()
                        val owner = if ((typeTok ushr 24) == 0x02) assembly else
                            assemblySet.assemblies.singleOrNull { it.typesByFullName.containsKey(typeName) }
                        val storage = owner?.typesByFullName?.get(typeName)?.let(GuestEnumStorage::forType)
                        val fwEnum = if (owner == null) knownSilverlightFrameworkEnums[typeName] else null
                        when {
                            typeName.startsWith("System.Boolean") && v is Int -> push(v != 0)
                            typeName == "System.Char" && v is Number -> push((v.toInt() and 0xffff).toChar())
                            owner != null && storage != null && v is Number ->
                                push(boxGuestEnum(owner, typeName, storage, v.toLong()))
                            fwEnum != null && v is Number ->
                                push(boxGuestEnum(null, typeName, fwEnum.storage, v.toLong(), resolved.scopeAssemblyName ?: fwEnum.declaringAssembly))
                            else -> push(v)
                        }
                    }
                    0x8d -> { // newarr
                        val elemTok = readI32()
                        val elemType = assembly.resolveTypeToken(elemTok)
                        val len = toInt(popValue())
                        if (len < 0) managedFault("System.OverflowException")
                        if (len > MAX_ARRAY_LENGTH) managedFault("System.OutOfMemoryException")
                        val defaultElem: () -> Any? = when (elemType) {
                            "System.Int32", "System.UInt32", "System.Int16", "System.UInt16", "System.Byte", "System.SByte", "System.Boolean", "System.Char" -> ({ 0 })
                            "System.Int64", "System.UInt64" -> ({ 0L })
                            "System.Double", "System.Single" -> ({ 0.0 })
                            else -> ({ null })
                        }
                        push(ManagedArray(elemType, len, defaultElem))
                    }
                    0x8e -> { // ldlen
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on ldlen")
                        push(arr.length)
                    }
                    0x8f -> { // ldelema
                        readI32()
                        val idx = toInt(popValue())
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on ldelema")
                        push(ArraySlotRef(arr.elements, checkedArrayIndex(arr, idx), arr.elementTypeName))
                    }
                    in 0x90..0x9a -> { // ldelem.*
                        val idx = toInt(popValue())
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on ldelem")
                        push(arr.elements[checkedArrayIndex(arr, idx)])
                    }
                    0xa3 -> { // ldelem <typeTok>
                        readI32()
                        val idx = toInt(popValue())
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on ldelem")
                        push(arr.elements[checkedArrayIndex(arr, idx)])
                    }
                    in 0x9b..0xa2 -> { // stelem.*
                        val v = popValue()
                        val idx = toInt(popValue())
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on stelem")
                        arr.elements[checkedArrayIndex(arr, idx)] = v
                    }
                    0xa4 -> { // stelem <typeTok>
                        readI32()
                        val v = popValue()
                        val idx = toInt(popValue())
                        val arr = popValue() as? ManagedArray
                            ?: throw SilverlightExecutionException("NullReferenceException on stelem")
                        arr.elements[checkedArrayIndex(arr, idx)] = v
                    }
                    0xd6 -> { val r = popValue(); val l = popValue(); push(checkedSignedArith(l, r, '+', "add.ovf")) } // add.ovf
                    0xd7 -> { val r = popValue(); val l = popValue(); push(checkedUnsignedArith(l, r, '+', "add.ovf.un")) } // add.ovf.un
                    0xd8 -> { val r = popValue(); val l = popValue(); push(checkedSignedArith(l, r, '*', "mul.ovf")) } // mul.ovf
                    0xd9 -> { val r = popValue(); val l = popValue(); push(checkedUnsignedArith(l, r, '*', "mul.ovf.un")) } // mul.ovf.un
                    0xda -> { val r = popValue(); val l = popValue(); push(checkedSignedArith(l, r, '-', "sub.ovf")) } // sub.ovf
                    0xdb -> { val r = popValue(); val l = popValue(); push(checkedUnsignedArith(l, r, '-', "sub.ovf.un")) } // sub.ovf.un
                    0xdc -> { // endfinally / endfault
                        val activeEx = activeException
                        if (activeEx != null) {
                            val nextStart = activeClauseIndex + 1
                            val origin = activeExceptionOriginPc
                            if (!dispatchExceptionInFrame(activeEx, origin, nextStart)) {
                                activeException = null
                                activeClauseIndex = -1
                                throw activeEx
                            }
                        } else if (pendingLeaves.isNotEmpty()) {
                            val (originPc, targetPc, lastIdx) = pendingLeaves.removeLast()
                            val nextFinallyIdx = findEnclosingFinallyIndex(body.exceptionClauses, originPc, targetPc, lastIdx + 1)
                            if (nextFinallyIdx >= 0) {
                                pendingLeaves.addLast(Triple(originPc, targetPc, nextFinallyIdx))
                                pc = body.exceptionClauses[nextFinallyIdx].handlerOffset
                            } else {
                                pc = targetPc
                            }
                        }
                    }
                    0xdd, 0xde -> { // leave, leave.s
                        val offset = if (op == 0xdd) readI32() else readI8()
                        val targetPc = branchTarget(offset)
                        stack.clear()
                        // Leaving a catch/filter handler clears the caught exception.
                        if (activeClauseIndex >= 0 && body.exceptionClauses.getOrNull(activeClauseIndex)?.flags in listOf(0, 1)) {
                            activeException = null
                            activeClauseIndex = -1
                        }
                        val finallyIdx = findEnclosingFinallyIndex(body.exceptionClauses, instructionPc, targetPc, 0)
                        if (finallyIdx >= 0) {
                            pendingLeaves.addLast(Triple(instructionPc, targetPc, finallyIdx))
                            pc = body.exceptionClauses[finallyIdx].handlerOffset
                        } else {
                            pc = targetPc
                        }
                    }
                    0xfe -> {
                        when (val ext = readU8()) {
                            0x01 -> { val b = popValue(); val a = popValue(); push(if (compareValues(a, b) == 0) 1 else 0) } // ceq
                            0x02 -> { val b = popValue(); val a = popValue(); push(if (compareValues(a, b) > 0) 1 else 0) } // cgt
                            0x03 -> { // cgt.un (also used for `!= null` checks!)
                                val b = popValue()
                                val a = popValue()
                                val res = if (a == null || b == null || a !is Number || b !is Number) {
                                    a != b
                                } else {
                                    compareUnsigned(a, b) > 0
                                }
                                push(if (res) 1 else 0)
                            }
                            0x04 -> { val b = popValue(); val a = popValue(); push(if (compareValues(a, b) < 0) 1 else 0) } // clt
                            0x05 -> { val b = popValue(); val a = popValue(); push(if (compareUnsigned(a, b) < 0) 1 else 0) } // clt.un
                            0x06, 0x07 -> { // ldftn / ldvirtftn
                                if (ext == 0x07) popValue() // ldvirtftn pops object reference
                                val mTok = unwrapMethodSpec(assembly, readI32())
                                val ptr = resolveMethodPointer(assembly, mTok)
                                push(ptr)
                            }
                            0x09 -> push(args[checkedArgument(readU16(), "ldarg")]) // ldarg
                            0x0a -> { val i = readU16(); push(ArraySlotRef(args, checkedArgument(i, "ldarga"), null)) } // ldarga
                            0x0b -> writeArgument(readU16(), popValue(), "starg") // starg
                            0x0c -> push(readLocal(readU16(), "ldloc")) // ldloc
                            0x0d -> { val i = checkedLocal(readU16(), "ldloca"); push(ArraySlotRef(locals, i, body.locals.getOrNull(i)?.typeName)) } // ldloca
                            0x0e -> writeLocal(readU16(), popValue(), "stloc") // stloc
                            0x15 -> { // initobj
                                val typeTok = readI32()
                                val slot = pop() as? ManagedSlotRef
                                val typeName = assembly.resolveTypeToken(typeTok)
                                val initVal = when (typeName) {
                                    "System.Int32", "System.UInt32", "System.Int16", "System.UInt16", "System.Byte", "System.SByte", "System.Boolean", "System.Char" -> 0
                                    "System.Int64", "System.UInt64" -> 0L
                                    "System.Double", "System.Single" -> 0.0
                                    else -> when {
                                        typeName.startsWith("System.Nullable") -> null
                                        assemblySet.findType(typeName)?.second?.baseTypeFullName == "System.Enum" -> 0
                                        assemblySet.findType(typeName) != null -> allocateGuestObject(typeName)
                                        else -> ManagedObject(typeName)
                                    }
                                }
                                slot?.set(initVal)
                            }
                            0x16 -> { // constrained.
                                val typeTok = readI32()
                                constrainedType = assembly.resolveTypeToken(typeTok)
                            }
                            0x11 -> { // endfilter
                                val filterResult = toInt(popValue())
                                val fIdx = inFilterClauseIndex
                                inFilterClauseIndex = -1
                                val ex = activeException
                                if (fIdx >= 0 && ex != null) {
                                    val clause = body.exceptionClauses[fIdx]
                                    if (filterResult != 0) {
                                        stack.clear()
                                        push(guestExceptionObject(ex))
                                        pc = clause.handlerOffset
                                    } else {
                                        if (!dispatchExceptionInFrame(ex, activeExceptionOriginPc, fIdx + 1)) {
                                            activeException = null
                                            activeClauseIndex = -1
                                            throw ex
                                        }
                                    }
                                }
                            }
                            0x12 -> { readU8() } // unaligned. prefix
                            0x13 -> Unit // volatile. prefix
                            0x14 -> Unit // tail. prefix
                            0x19 -> { readU8() } // no. prefix
                            0x1a -> throw (activeException ?: SilverlightExecutionException("Rethrow without active exception")) // rethrow
                            0x1c -> { // sizeof
                                val typeTok = readI32()
                                val tn = assembly.resolveTypeToken(typeTok)
                                push(when (tn) {
                                    "System.Byte", "System.SByte", "System.Boolean" -> 1
                                    "System.Int16", "System.UInt16", "System.Char" -> 2
                                    "System.Int64", "System.UInt64", "System.Double" -> 8
                                    else -> 4
                                })
                            }
                            0x1e -> Unit // readonly. prefix
                            else -> {
                                trace?.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_INSTRUCTION)
                                val opHex = "0xfe 0x${ext.toString(16)}"
                                diagnostics?.record(
                                    category = DiagnosticCategory.UNSUPPORTED_IL_INSTRUCTION,
                                    symbol = opHex,
                                    detail = "Unsupported extended CIL opcode",
                                    severity = DiagnosticSeverity.ERROR,
                                    location = "${method.ownerFullName}::${method.name} IL_${instructionPc.toString(16)}",
                                )
                                throw SilverlightExecutionException("Unsupported extended CIL opcode $opHex in ${method.ownerFullName}::${method.name}")
                            }
                        }
                    }
                    else -> {
                        trace?.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_INSTRUCTION)
                        val opHex = "0x${op.toString(16)}"
                        diagnostics?.record(
                            category = DiagnosticCategory.UNSUPPORTED_IL_INSTRUCTION,
                            symbol = opHex,
                            detail = "Unsupported CIL opcode",
                            severity = DiagnosticSeverity.ERROR,
                            location = "${method.ownerFullName}::${method.name} IL_${instructionPc.toString(16)}",
                        )
                        throw SilverlightExecutionException("Unsupported CIL opcode $opHex in ${method.ownerFullName}::${method.name}")
                    }
                }
            } catch (ex: SilverlightExecutionException) {
                handleInstructionException(ex, instructionPc)
            } catch (ex: Exception) {
                // Malformed CIL operands, metadata, or a host-side failure must never escape as a
                // raw JVM exception: guest catch clauses and diagnostics only understand the
                // Silverlight exception envelope.
                handleInstructionException(
                    SilverlightExecutionException(
                        "Malformed CIL or host failure in ${method.ownerFullName}::${method.name} " +
                            "at IL_${instructionPc.toString(16)}: ${ex.message ?: ex.javaClass.simpleName}",
                    ),
                    instructionPc,
                )
            }
        }
        return if (method.returnsValue && stack.isNotEmpty()) popValue() else null
    }

    private fun dispatchCall(
        assembly: CliAssembly,
        rawToken: Int,
        isVirtual: Boolean,
        constrainedType: String?,
        stack: ArrayDeque<Any?>,
        callDepth: Int,
        budget: InstructionBudget,
    ) {
        val specTypeArgs = if ((rawToken ushr 24) == 0x2b) {
            assembly.methodSpecs.getOrNull((rawToken and 0x00ffffff) - 1)?.typeArguments
        } else null
        val token = unwrapMethodSpec(assembly, rawToken)
        val table = (token ushr 24) and 0xff
        val row = (token and 0x00ffffff) - 1
        when (table) {
            0x06 -> {
                val method = assembly.methods.getOrNull(row)
                    ?: throw SilverlightExecutionException("Invalid MethodDef token 0x${token.toUInt().toString(16)}")
                val callArgs = popArguments(stack, method.paramCount)
                val receiver = if (method.hasThis) {
                    if (stack.isEmpty()) throw SilverlightExecutionException("CIL stack underflow while popping call receiver")
                    stack.removeLast()
                } else null
                val unwrappedReceiver = if (receiver is ManagedSlotRef) receiver.get() else receiver

                var targetAssembly = assembly
                var targetMethod = method
                if (isVirtual && method.isVirtual && unwrappedReceiver is ManagedObject) {
                    val overrideMatch = assemblySet.findMethod(unwrappedReceiver.typeFullName, method.name, method.paramCount)
                    if (overrideMatch != null) {
                        targetAssembly = overrideMatch.first
                        targetMethod = overrideMatch.second
                    }
                }
                ensureStaticConstructor(targetAssembly, targetMethod.ownerFullName, callDepth + 1, budget)
                val fullArgs = if (targetMethod.hasThis) listOf(receiver) + callArgs else callArgs
                val result = executeMethod(targetAssembly, targetMethod, fullArgs, callDepth + 1, budget)
                if (targetMethod.returnsValue) stack.addLast(result)
            }
            0x0a -> {
                val ref = assembly.memberRefs.getOrNull(row)
                    ?: throw SilverlightExecutionException("Invalid MemberRef token 0x${token.toUInt().toString(16)}")
                val callArgs = popArguments(stack, ref.paramCount)
                val receiver = if (ref.hasThis) {
                    if (stack.isEmpty()) throw SilverlightExecutionException("CIL stack underflow while popping call receiver")
                    stack.removeLast()
                } else null
                val unwrappedReceiver = if (receiver is ManagedSlotRef) receiver.get() else receiver

                val effectiveType = when {
                    constrainedType != null -> constrainedType
                    isVirtual && unwrappedReceiver is ManagedObject -> unwrappedReceiver.typeFullName
                    else -> ref.declaringTypeFullName
                }

                // Check if target is a guest method in any loaded package assembly
                val guestTarget = if (ref.name == ".ctor") {
                    assemblySet.findType(ref.declaringTypeFullName)?.let { (asm, td) ->
                        td.methods.firstOrNull { it.name == ".ctor" && it.paramCount == ref.paramCount }?.let { asm to it }
                    }
                } else {
                    assemblySet.findMethod(effectiveType, ref.name, ref.paramCount)
                        ?: assemblySet.findMethod(ref.declaringTypeFullName, ref.name, ref.paramCount)
                }

                if (guestTarget != null && guestTarget.second.body != null) {
                    val (gAsm, gMethod) = guestTarget
                    ensureStaticConstructor(gAsm, gMethod.ownerFullName, callDepth + 1, budget)
                    val fullArgs = if (gMethod.hasThis) listOf(unwrappedReceiver) + callArgs else callArgs
                    val result = executeMethod(gAsm, gMethod, fullArgs, callDepth + 1, budget)
                    if (gMethod.returnsValue) stack.addLast(result)
                    return
                }

                GenericCallContext.typeArguments = specTypeArgs
                val hostResult = try {
                    bclHost.invoke(
                        declaringType = constrainedType ?: ref.declaringTypeFullName,
                        methodName = ref.name,
                        hasThis = ref.hasThis,
                        returnsValue = ref.returnsValue,
                        receiver = receiver,
                        args = callArgs,
                        parameterTypes = ref.parameterTypes,
                    )
                } finally {
                    GenericCallContext.typeArguments = null
                }
                if (!hostResult.handled) {
                    trace?.record(TraceStage.COMPATIBILITY_GAP, TraceOutcome.FAILED, TraceReason.UNSUPPORTED_API)
                    val genericGapNote = ref.genericOwner?.takeIf { !ref.isField }?.let { owner ->
                        val callKind = when {
                            ref.name == ".ctor" -> "constructor call"
                            !ref.hasThis && !isVirtual -> "static call"
                            isVirtual -> "instance callvirt"
                            else -> "instance call"
                        }
                        describeGenericTypeSpecGap(assembly, owner, ref, callKind)
                    }
                    diagnostics?.record(
                        category = DiagnosticCategory.MISSING_METHOD,
                        symbol = "${ref.declaringTypeFullName}::${ref.name}",
                        detail = hostResult.missingCallDetail ?: genericGapNote
                            ?: "Unimplemented framework or guest method call",
                        location = hostResult.missingCallDetail,
                        severity = DiagnosticSeverity.ERROR,
                    )
                    throw SilverlightExecutionException("Unimplemented method call: ${ref.declaringTypeFullName}::${ref.name}")
                }
                if (ref.returnsValue) stack.addLast(hostResult.returnValue)
            }
            else -> throw SilverlightExecutionException("Unsupported call token 0x${token.toUInt().toString(16)}")
        }
    }

    /**
     * Describes why a member whose parent is a generic TypeSpec could not be matched against
     * the generic definition's metadata, for the MISSING_METHOD diagnostic only. This runs
     * after the existing resolver and host lookup have already failed and never changes which
     * call is dispatched: it names the stage (owner assembly, generic definition, exact
     * signature match) with fixed labels plus metadata names, and returns null when the
     * metadata would have offered a unique exact match, so the generic fallback text is kept.
     */
    private fun describeGenericTypeSpecGap(
        assembly: CliAssembly,
        genericOwner: org.lumiax.runtimes.silverlight.clr.CliGenericOwner,
        ref: org.lumiax.runtimes.silverlight.clr.CliMemberRef,
        callKind: String,
    ): String? {
        val notePrefix = "Generic $callKind on ${genericOwner.fullName}"
        val declaringAssembly = if (genericOwner.assemblyName == null) {
            assembly
        } else {
            val matches = assemblySet.assemblies.filter { it.assemblyName == genericOwner.assemblyName }
            when {
                matches.isEmpty() ->
                    return "$notePrefix: assembly '${genericOwner.assemblyName}' is not loaded"
                matches.size > 1 ->
                    return "$notePrefix: ${matches.size} loaded assemblies named '${genericOwner.assemblyName}'"
                else -> matches.single()
            }
        }
        val guestType = declaringAssembly.typesByFullName[genericOwner.fullName]
            ?: return "$notePrefix: generic definition not found in assembly '${declaringAssembly.assemblyName}'"
        val sameName = guestType.methods.filter { it.name == ref.name }
        val signatureMatches = sameName.filter { candidate ->
            candidate.hasThis == ref.hasThis &&
                candidate.genericArity == ref.genericArity && candidate.returnsValue == ref.returnsValue &&
                sameSignatureType(candidate.returnType, ref.returnType) && candidate.paramCount == ref.paramCount &&
                candidate.parameterTypes.zip(ref.parameterTypes).all { (a, b) -> sameSignatureType(a, b) }
        }
        return when {
            signatureMatches.isEmpty() ->
                "$notePrefix: no exact signature match among ${sameName.size} same-name candidate(s)"
            signatureMatches.size > 1 ->
                "$notePrefix: ${signatureMatches.size} overloads match the signature"
            else -> null
        }
    }

    private fun sameSignatureType(a: org.lumiax.runtimes.silverlight.clr.CliTypeTag,
                                  b: org.lumiax.runtimes.silverlight.clr.CliTypeTag): Boolean =
        a.kind == b.kind && a.typeName != null && a.typeName == b.typeName &&
            !a.typeName.endsWith("[]") && a.genericVariable == b.genericVariable &&
            a.genericArguments.size == b.genericArguments.size &&
            a.genericArguments.zip(b.genericArguments).all { (x, y) -> sameSignatureType(x, y) }

    private fun dispatchNewObj(
        assembly: CliAssembly,
        rawToken: Int,
        stack: ArrayDeque<Any?>,
        callDepth: Int,
        budget: InstructionBudget,
    ) {
        val token = unwrapMethodSpec(assembly, rawToken)
        val table = (token ushr 24) and 0xff
        val row = (token and 0x00ffffff) - 1
        when (table) {
            0x06 -> {
                val ctor = assembly.methods.getOrNull(row)
                    ?: throw SilverlightExecutionException("Invalid newobj MethodDef token")
                val callArgs = popArguments(stack, ctor.paramCount)
                ensureStaticConstructor(assembly, ctor.ownerFullName, callDepth + 1, budget)
                val obj = allocateGuestObject(ctor.ownerFullName)
                executeMethod(assembly, ctor, listOf(obj) + callArgs, callDepth + 1, budget)
                stack.addLast(obj)
            }
            0x0a -> {
                val ref = assembly.memberRefs.getOrNull(row)
                    ?: throw SilverlightExecutionException("Invalid newobj MemberRef token")
                val callArgs = popArguments(stack, ref.paramCount)
                val guestType = assemblySet.findType(ref.declaringTypeFullName)
                if (guestType != null) {
                    val (gAsm, gTd) = guestType
                    ensureStaticConstructor(gAsm, gTd.fullName, callDepth + 1, budget)
                    val obj = allocateGuestObject(gTd.fullName)
                    val gCtor = gTd.methods.firstOrNull { it.name == ".ctor" && it.paramCount == ref.paramCount }
                    if (gCtor != null) {
                        executeMethod(gAsm, gCtor, listOf(obj) + callArgs, callDepth + 1, budget)
                    }
                    stack.addLast(obj)
                } else {
                    val hostObj = bclHost.constructObject(ref.declaringTypeFullName, callArgs)
                    stack.addLast(hostObj)
                }
            }
            else -> throw SilverlightExecutionException("Unsupported newobj token 0x${token.toUInt().toString(16)}")
        }
    }

    private fun unwrapMethodSpec(assembly: CliAssembly, token: Int): Int {
        if ((token ushr 24) == 0x2b) {
            val spec = assembly.methodSpecs.getOrNull((token and 0x00ffffff) - 1)
            if (spec != null) return spec.methodToken
        }
        return token
    }

    /**
     * Resolves a method pointer for `ldftn`. Returns null for a member of a host-provided type (BCL, WinRT)
     * that no loaded assembly defines: such a delegate has no guest body, so it is left unbound and
     * invoking or subscribing to it does nothing.
     */
    private fun resolveMethodPointer(assembly: CliAssembly, token: Int): ManagedMethodPointer? {
        val table = (token ushr 24) and 0xff
        val row = (token and 0x00ffffff) - 1
        if (table == 0x06) {
            val m = assembly.methods.getOrNull(row)
                ?: throw SilverlightExecutionException("Invalid ldftn MethodDef token")
            return ManagedMethodPointer(assembly, m)
        }
        if (table == 0x0a) {
            val ref = assembly.memberRefs.getOrNull(row)
                ?: throw SilverlightExecutionException("Invalid ldftn MemberRef token")
            val found = assemblySet.findMethod(ref.declaringTypeFullName, ref.name, ref.paramCount)
            if (found == null) {
                if (assemblySet.findType(ref.declaringTypeFullName) == null) return null
                throw SilverlightExecutionException("Cannot resolve ldftn for ${ref.declaringTypeFullName}::${ref.name}")
            }
            return ManagedMethodPointer(found.first, found.second)
        }
        throw SilverlightExecutionException("Unsupported ldftn token")
    }

    /** The runtime handle that ldtoken pushes: a type, field or method handle, identified by its token. */
    private fun runtimeHandleFor(assembly: CliAssembly, token: Int): ManagedObject {
        val table = (token ushr 24) and 0xff
        val handleType = when (table) {
            0x01, 0x02, 0x1b -> "System.RuntimeTypeHandle"
            0x04 -> "System.RuntimeFieldHandle"
            0x06, 0x0a -> "System.RuntimeMethodHandle"
            else -> throw SilverlightExecutionException("Unsupported ldtoken table 0x${table.toString(16)}")
        }
        val handle = ManagedObject(handleType)
        handle.fields["token"] = token
        handle.hostState["handleAssembly"] = assembly
        if (handleType == "System.RuntimeTypeHandle") {
            val resolved = assembly.resolveTypeHandle(token)
            handle.fields["type"] = resolved.fullName
            if (!resolved.resolved) handle.hostState["typeTokenUnresolved"] = true
            if (table == 0x02) handle.hostState["typeAssembly"] = assembly
            resolved.scopeAssemblyName?.let { handle.hostState["typeScopeAssembly"] = it }
        }
        return handle
    }

    private fun popArguments(stack: ArrayDeque<Any?>, count: Int): List<Any?> {
        if (count <= 0) return emptyList()
        if (stack.size < count) {
            throw SilverlightExecutionException("CIL stack underflow while popping $count argument(s)")
        }
        val out = Array<Any?>(count) { null }
        for (i in count - 1 downTo 0) {
            val raw = stack.removeLast()
            // Keep ManagedSlotRef intact for `ref`/`out` arguments!
            out[i] = raw
        }
        return out.asList()
    }

    private fun isInstanceCompatible(value: Any, targetType: String): Boolean {
        if (targetType == "System.Object") return true
        return when (value) {
            is String -> targetType == "System.String" || targetType.contains("IEnumerable") || targetType.contains("IComparable")
            is Char -> targetType == "System.Char" || targetType == "System.ValueType" || targetType.contains("IComparable")
            is Int -> targetType.startsWith("System.Int") || targetType.startsWith("System.UInt") || targetType == "System.Boolean" || targetType == "System.Char" || targetType == "System.ValueType"
            is Long -> targetType.startsWith("System.Int64") || targetType.startsWith("System.UInt64") || targetType == "System.ValueType"
            is Double, is Float -> targetType == "System.Double" || targetType == "System.Single" || targetType == "System.ValueType"
            is Boolean -> targetType == "System.Boolean" || targetType == "System.ValueType"
            is ManagedDelegate -> true
            is ManagedArray -> targetType.endsWith("[]") || targetType == "System.Array" || targetType.contains("IList") || targetType.contains("IEnumerable")
            is ManagedObject -> {
                val openTarget = CliAssembly.stripTrailingGenericArgs(targetType)
                if (value.typeFullName == targetType || (openTarget != null && value.typeFullName == openTarget)) return true
                if (value.visualNode != null && (targetType.startsWith("System.Windows.") || targetType.startsWith("Microsoft.Phone."))) {
                    return true
                }
                var cur: String? = value.typeFullName
                var depth = 0
                while (!cur.isNullOrEmpty() && depth < 12) {
                    if (cur == targetType || (openTarget != null && cur == openTarget)) return true
                    cur = assemblySet.findType(cur)?.second?.baseTypeFullName
                    depth++
                }
                false
            }
            else -> true
        }
    }

    private fun findEnclosingFinallyIndex(
        clauses: List<CilExceptionClause>,
        fromPc: Int,
        targetPc: Int,
        startIndex: Int,
    ): Int {
        for (idx in startIndex until clauses.size) {
            val c = clauses[idx]
            if (c.flags == 2 &&
                fromPc >= c.tryOffset && fromPc < c.tryOffset + c.tryLength &&
                (targetPc < c.tryOffset || targetPc >= c.tryOffset + c.tryLength)
            ) {
                return idx
            }
        }
        return -1
    }

    private fun throwOverflowException(opName: String): Nothing {
        val exObj = ManagedObject("System.OverflowException").apply {
            hostState["stringValue"] = "Arithmetic operation resulted in an overflow ($opName)."
        }
        throw SilverlightExecutionException(
            message = "System.OverflowException: Arithmetic operation resulted in an overflow ($opName).",
            guestException = exObj,
        )
    }

    private fun convertCheckedSigned(value: Any?, min: Long, max: Long, opName: String): Long {
        if (value is Double || value is Float) {
            val d = value.toDouble()
            if (!d.isFinite()) throwOverflowException(opName)
            val truncated = kotlin.math.truncate(d)
            if (truncated < min.toDouble() || truncated > max.toDouble()) throwOverflowException(opName)
            return truncated.toLong()
        }
        val v = toLong(value)
        if (v < min || v > max) throwOverflowException(opName)
        return v
    }

    private fun convertCheckedSignedI8(value: Any?, opName: String): Long {
        if (value is Double || value is Float) {
            val d = value.toDouble()
            if (!d.isFinite()) throwOverflowException(opName)
            val truncated = kotlin.math.truncate(d)
            // Long.MAX_VALUE + 1 == 2^63 == 9223372036854775808.0 (exact IEEE-754 double)
            if (truncated < -9223372036854775808.0 || truncated >= 9223372036854775808.0) {
                throwOverflowException(opName)
            }
            return truncated.toLong()
        }
        return toLong(value)
    }

    private fun convertCheckedSignedToU8(value: Any?, opName: String): Long {
        if (value is Double || value is Float) {
            val d = value.toDouble()
            if (!d.isFinite()) throwOverflowException(opName)
            val truncated = kotlin.math.truncate(d)
            // 2^64 == 18446744073709551616.0 (exact IEEE-754 double)
            if (truncated < 0.0 || truncated >= 18446744073709551616.0) {
                throwOverflowException(opName)
            }
            return if (truncated >= 9223372036854775808.0) {
                ((truncated - 9223372036854775808.0).toLong()) xor Long.MIN_VALUE
            } else {
                truncated.toLong()
            }
        }
        val v = toLong(value)
        if (v < 0L) throwOverflowException(opName)
        return v
    }

    private fun convertCheckedUnsignedSource(value: Any?, maxUnsigned: ULong, opName: String): ULong {
        val u: ULong = when (value) {
            is Double, is Float -> {
                val d = (value as Number).toDouble()
                if (!d.isFinite()) throwOverflowException(opName)
                val truncated = kotlin.math.truncate(d)
                if (truncated < 0.0 || truncated >= 18446744073709551616.0) throwOverflowException(opName)
                if (truncated >= 9223372036854775808.0) {
                    (((truncated - 9223372036854775808.0).toLong()) xor Long.MIN_VALUE).toULong()
                } else {
                    truncated.toLong().toULong()
                }
            }
            is Long -> value.toULong()
            else -> toInt(value).toUInt().toULong()
        }
        if (u > maxUnsigned) throwOverflowException(opName)
        return u
    }

    private fun checkedSignedArith(left: Any?, right: Any?, op: Char, opName: String): Any {
        return try {
            if (left is Long || right is Long) {
                val l = toLong(left)
                val r = toLong(right)
                when (op) {
                    '+' -> Math.addExact(l, r)
                    '-' -> Math.subtractExact(l, r)
                    '*' -> Math.multiplyExact(l, r)
                    else -> 0L
                }
            } else {
                val l = toInt(left)
                val r = toInt(right)
                when (op) {
                    '+' -> Math.addExact(l, r)
                    '-' -> Math.subtractExact(l, r)
                    '*' -> Math.multiplyExact(l, r)
                    else -> 0
                }
            }
        } catch (_: ArithmeticException) {
            throwOverflowException(opName)
        }
    }

    private fun checkedUnsignedArith(left: Any?, right: Any?, op: Char, opName: String): Any {
        if (left is Long || right is Long) {
            val l = toLong(left).toULong()
            val r = toLong(right).toULong()
            val res = when (op) {
                '+' -> {
                    val sum = l + r
                    if (sum < l) throwOverflowException(opName)
                    sum
                }
                '-' -> {
                    if (l < r) throwOverflowException(opName)
                    l - r
                }
                '*' -> {
                    if (l != 0UL && r > ULong.MAX_VALUE / l) throwOverflowException(opName)
                    l * r
                }
                else -> 0UL
            }
            return res.toLong()
        }
        val l = toInt(left).toUInt().toULong()
        val r = toInt(right).toUInt().toULong()
        val res = when (op) {
            '+' -> {
                val sum = l + r
                if (sum > 0xffffffffUL) throwOverflowException(opName)
                sum
            }
            '-' -> {
                if (l < r) throwOverflowException(opName)
                l - r
            }
            '*' -> {
                val prod = l * r
                if (prod > 0xffffffffUL) throwOverflowException(opName)
                prod
            }
            else -> 0UL
        }
        return res.toInt()
    }

    private fun binaryArith(left: Any?, right: Any?, op: Char): Any {
        if (left is Double || right is Double || left is Float || right is Float) {
            val l = toDouble(left)
            val r = toDouble(right)
            return when (op) {
                '+' -> l + r
                '-' -> l - r
                '*' -> l * r
                '/' -> l / r
                '%' -> l % r
                else -> 0.0
            }
        }
        if (left is Long || right is Long) {
            val l = toLong(left)
            val r = toLong(right)
            return when (op) {
                '+' -> l + r
                '-' -> l - r
                '*' -> l * r
                '/' -> when {
                    r == 0L -> managedFault("System.DivideByZeroException")
                    l == Long.MIN_VALUE && r == -1L -> managedFault("System.OverflowException")
                    else -> l / r
                }
                '%' -> if (r == 0L) managedFault("System.DivideByZeroException") else l % r
                else -> 0L
            }
        }
        val l = toInt(left)
        val r = toInt(right)
        return when (op) {
            '+' -> l + r
            '-' -> l - r
            '*' -> l * r
            '/' -> when {
                r == 0 -> managedFault("System.DivideByZeroException")
                l == Int.MIN_VALUE && r == -1 -> managedFault("System.OverflowException")
                else -> l / r
            }
            '%' -> if (r == 0) managedFault("System.DivideByZeroException") else l % r
            else -> 0
        }
    }

    private fun compareValues(a: Any?, b: Any?): Int {
        if (a === b) return 0
        if (a == null || b == null) {
            if (a == null && b is Int && b == 0) return -1
            return if (a == null) -1 else 1
        }
        if (a is Double || b is Double || a is Float || b is Float) {
            return toDouble(a).compareTo(toDouble(b))
        }
        if (a is Long || b is Long) {
            return toLong(a).compareTo(toLong(b))
        }
        if (a is Number || a is Boolean || b is Number || b is Boolean) {
            return toInt(a).compareTo(toInt(b))
        }
        if (a is String && b is String) {
            return a.compareTo(b)
        }
        return if (a == b) 0 else 1
    }

    private fun compareUnsigned(a: Any?, b: Any?): Int {
        if (a is Long || b is Long) {
            return toLong(a).toULong().compareTo(toLong(b).toULong())
        }
        return toInt(a).toUInt().compareTo(toInt(b).toUInt())
    }

    private fun isTruthy(v: Any?): Boolean = when (v) {
        null -> false
        is Boolean -> v
        is Int -> v != 0
        is Long -> v != 0L
        is Double -> v != 0.0
        else -> true
    }

    private fun toInt(v: Any?): Int = when (v) {
        null -> 0
        is Int -> v
        is Char -> v.code
        is Long -> v.toInt()
        is Boolean -> if (v) 1 else 0
        is Number -> v.toInt()
        else -> 0
    }

    private fun toLong(v: Any?): Long = when (v) {
        null -> 0L
        is Long -> v
        is Char -> v.code.toLong()
        is Boolean -> if (v) 1L else 0L
        is Number -> v.toLong()
        else -> 0L
    }

    private fun toDouble(v: Any?): Double = when (v) {
        null -> 0.0
        is Number -> v.toDouble()
        is Boolean -> if (v) 1.0 else 0.0
        else -> 0.0
    }

    private class InstructionBudget(private val limit: Int) {
        private var count = 0
        fun step(method: CliMethodDef) {
            count++
            if (count > limit) {
                throw SilverlightExecutionException("Instruction budget ($limit) exceeded in ${method.ownerFullName}::${method.name}")
            }
        }
    }

    private class ArraySlotRef(
        private val array: Array<Any?>,
        private val index: Int,
        override val slotTypeName: String?,
    ) : ManagedSlotRef {
        override fun get(): Any? = array[index]
        override fun set(value: Any?) { array[index] = value }
    }

    private class FieldSlotRef(
        private val target: ManagedObject,
        private val fieldName: String,
        override val slotTypeName: String?,
    ) : ManagedSlotRef {
        override fun get(): Any? = target.fields[fieldName]
        override fun set(value: Any?) { target.fields[fieldName] = value }
    }

    private class MapSlotRef(
        private val map: MutableMap<String, Any?>,
        private val key: String,
        override val slotTypeName: String?,
    ) : ManagedSlotRef {
        override fun get(): Any? = map[key]
        override fun set(value: Any?) { map[key] = value }
    }

    companion object {
        const val DEFAULT_MAX_INSTRUCTIONS = 350_000
        const val DEFAULT_MAX_CALL_DEPTH = 96
        private const val MAX_ARRAY_LENGTH = 1_000_000
    }
}
