package org.lumiax.runtimes.silverlight.vm

import org.lumiax.runtimes.silverlight.host.VfsIsolatedStorage
import java.nio.charset.StandardCharsets
import java.util.IdentityHashMap

/**
 * Windows Phone 8.0 / 8.1 Silverlight `System.Data.Linq` (`DataContext`, `Table<T>`),
 * `Microsoft.Phone.Data.Linq` (`DatabaseSchemaUpdater`), `System.Linq.Expressions.Expression`,
 * and `System.Linq.Queryable` compatibility engine backed by [VfsIsolatedStorage].
 */
internal class DataLinqCompatibility(
    private val assemblySet: CliAssemblySet,
    private val isolatedStorage: VfsIsolatedStorage,
    private val invokeDelegateCallback: (ManagedDelegate, List<Any?>) -> Any?,
    private val invokeGuestMethodCallback: ((ManagedObject, String, List<Any?>) -> Any?)?,
    private val createInstanceCallback: ((String, List<Any?>) -> ManagedObject?)? = null,
) {
    sealed class GuestExpr {
        class Parameter(val name: String) : GuestExpr()
        class Constant(val value: Any?) : GuestExpr()
        class Member(val target: GuestExpr?, val memberName: String) : GuestExpr()
        class Binary(val op: String, val left: GuestExpr, val right: GuestExpr) : GuestExpr()
        class Unary(val op: String, val operand: GuestExpr) : GuestExpr()
        class MethodCall(
            val instance: GuestExpr?,
            val ownerType: String,
            val methodName: String,
            val args: List<GuestExpr>,
        ) : GuestExpr()
        class Lambda(val body: GuestExpr, val params: List<Parameter>) : GuestExpr()
        class New(val targetType: String, val args: List<GuestExpr>, val memberNames: List<String> = emptyList()) : GuestExpr()
    }

    fun constructObject(baseType: String, declaringType: String, args: List<Any?>): ManagedObject? = when (baseType) {
        "System.Data.Linq.DataContext" -> ManagedObject(declaringType).also { initDataContextInstance(it, args) }
        "System.Data.Linq.Mapping.TableAttribute",
        "System.Data.Linq.Mapping.ColumnAttribute",
        "System.Data.Linq.Mapping.AssociationAttribute",
        "Microsoft.Phone.Data.Linq.Mapping.IndexAttribute" -> ManagedObject(declaringType)
        else -> null
    }

    fun initDataContextInstance(instance: ManagedObject, args: List<Any?>) {
        val conn = args.firstOrNull()?.toString() ?: "default.sdf"
        val dbKey = sanitizeConnectionString(conn)
        instance.hostState["linqDbFile"] = "linq-db/$dbKey.json"
        val tables = LinkedHashMap<String, ManagedObject>()
        instance.hostState["linqTables"] = tables
        instance.hostState.putIfAbsent("linqSchemaVersion", 0)

        // Pre-bind any `public Table<T> Foo;` fields declared on a guest DataContext subclass
        for (field in assemblySet.collectInstanceFields(instance.typeFullName)) {
            val rawType = field.typeTag.typeName ?: continue
            if (rawType.startsWith("System.Data.Linq.Table")) {
                val entityType = rawType.substringAfter('<', "").substringBeforeLast('>', "").trim()
                    .ifEmpty { field.name }
                val tableObj = getOrCreateTable(instance, entityType, fieldKey = field.name)
                instance.fields[field.name] = tableObj
            }
        }
        loadPersistedDatabaseIfPresent(instance)
    }

    fun invoke(
        baseType: String,
        rawDeclaringType: String,
        methodName: String,
        receiver: Any?,
        args: List<Any?>,
    ): HostCallResult? {
        if (methodName == "Invoke") {
            invokeCompiledLambda(receiver, args)?.let { return it }
        }
        when {
            baseType == "System.Data.Linq.DataContext" || isDerivedFromDataContext(receiver) ->
                handleDataContext(methodName, receiver as? ManagedObject, args)?.let { return it }

            baseType == "System.Data.Linq.Table" ->
                handleTable(methodName, receiver as? ManagedObject, args)?.let { return it }

            baseType == "Microsoft.Phone.Data.Linq.Extensions" ->
                if (methodName == "CreateDatabaseSchemaUpdater") {
                    val dc = unwrap(args.firstOrNull()) as? ManagedObject
                    return HostCallResult(
                        true,
                        ManagedObject("Microsoft.Phone.Data.Linq.DatabaseSchemaUpdater").apply {
                            hostState["dataContext"] = dc
                        },
                    )
                }

            baseType == "Microsoft.Phone.Data.Linq.DatabaseSchemaUpdater" ->
                handleSchemaUpdater(methodName, receiver as? ManagedObject, args)?.let { return it }

            baseType.startsWith("System.Linq.Expressions.") ->
                handleExpressions(baseType, methodName, receiver as? ManagedObject, args)?.let { return it }

            baseType == "System.Linq.Queryable" ->
                handleQueryable(methodName, args)?.let { return it }
        }
        return null
    }

    private fun isDerivedFromDataContext(receiver: Any?): Boolean {
        val obj = unwrap(receiver) as? ManagedObject ?: return false
        if (obj.hostState.containsKey("linqDbFile")) return true
        var cur: String? = obj.typeFullName
        var depth = 0
        while (!cur.isNullOrEmpty() && depth < 8) {
            if (cur == "System.Data.Linq.DataContext") return true
            cur = assemblySet.findType(cur)?.second?.baseTypeFullName
            depth++
        }
        return false
    }

    // --- DataContext / Table<T> / DatabaseSchemaUpdater --------------------

    private fun handleDataContext(
        methodName: String,
        dc: ManagedObject?,
        args: List<Any?>,
    ): HostCallResult? {
        if (dc == null) return null
        if (!dc.hostState.containsKey("linqDbFile")) {
            initDataContextInstance(dc, emptyList())
        }
        val dbFile = dc.hostState["linqDbFile"] as String
        return when (methodName) {
            "DatabaseExists" -> HostCallResult(true, boolInt(isolatedStorage.fileExists(dbFile)))
            "CreateDatabase" -> {
                persistDatabase(dc)
                HostCallResult(true, null)
            }
            "DeleteDatabase" -> {
                if (isolatedStorage.fileExists(dbFile)) {
                    isolatedStorage.deleteFile(dbFile)
                }
                @Suppress("UNCHECKED_CAST")
                val tables = dc.hostState["linqTables"] as? Map<String, ManagedObject>
                tables?.values?.forEach { tbl ->
                    (tbl.hostState["list"] as? MutableList<*>)?.clear()
                }
                HostCallResult(true, null)
            }
            "SubmitChanges" -> {
                persistDatabase(dc)
                HostCallResult(true, null)
            }
            "GetTable" -> {
                val typeArg = (unwrap(args.firstOrNull()) as? ManagedObject)?.hostState?.get("stringValue")?.toString()
                    ?: "DefaultTable"
                HostCallResult(true, getOrCreateTable(dc, typeArg))
            }
            "Dispose" -> HostCallResult(true, null)
            else -> null
        }
    }

    private fun handleTable(
        methodName: String,
        table: ManagedObject?,
        args: List<Any?>,
    ): HostCallResult? {
        if (table == null) return null
        @Suppress("UNCHECKED_CAST")
        val list = table.hostState.getOrPut("list") { ArrayList<Any?>() } as MutableList<Any?>
        return when (methodName) {
            "InsertOnSubmit" -> {
                val item = unwrap(args.firstOrNull())
                if (item != null && !list.contains(item)) list.add(item)
                HostCallResult(true, null)
            }
            "InsertAllOnSubmit" -> {
                for (item in extractSequence(args.firstOrNull())) {
                    if (item != null && !list.contains(item)) list.add(item)
                }
                HostCallResult(true, null)
            }
            "DeleteOnSubmit" -> {
                val target = unwrap(args.firstOrNull())
                list.remove(target)
                HostCallResult(true, null)
            }
            "DeleteAllOnSubmit" -> {
                val toDelete = extractSequence(args.firstOrNull()).toSet()
                list.removeAll { it in toDelete }
                HostCallResult(true, null)
            }
            "get_Count" -> HostCallResult(true, list.size)
            "GetEnumerator" -> HostCallResult(true, ManagedEnumerator(list.toList()))
            else -> null
        }
    }

    private fun handleSchemaUpdater(
        methodName: String,
        updater: ManagedObject?,
        args: List<Any?>,
    ): HostCallResult? {
        val dc = updater?.hostState?.get("dataContext") as? ManagedObject
        return when (methodName) {
            "get_DatabaseSchemaVersion" ->
                HostCallResult(true, dc?.hostState?.get("linqSchemaVersion") as? Int ?: 0)
            "set_DatabaseSchemaVersion" -> {
                dc?.hostState?.set("linqSchemaVersion", asInt(args.firstOrNull()))
                HostCallResult(true, null)
            }
            "AddColumn", "AddTable", "AddIndex", "AddAssociation" -> HostCallResult(true, null)
            "Execute" -> {
                if (dc != null) persistDatabase(dc)
                HostCallResult(true, null)
            }
            else -> null
        }
    }

    private fun getOrCreateTable(dc: ManagedObject, entityType: String, fieldKey: String? = null): ManagedObject {
        @Suppress("UNCHECKED_CAST")
        val tables = dc.hostState.getOrPut("linqTables") { LinkedHashMap<String, ManagedObject>() } as MutableMap<String, ManagedObject>
        val key = entityType.ifBlank { fieldKey ?: "Entity" }
        return tables.getOrPut(key) {
            ManagedObject("System.Data.Linq.Table<$key>").apply {
                hostState["list"] = ArrayList<Any?>()
                hostState["entityType"] = key
                hostState["dataContext"] = dc
            }
        }
    }

    // --- System.Linq.Expressions.Expression --------------------------------

    private fun handleExpressions(
        baseType: String,
        methodName: String,
        receiver: ManagedObject?,
        args: List<Any?>,
    ): HostCallResult? {
        if (baseType == "System.Linq.Expressions.Expression" && receiver == null) {
            return when (methodName) {
                "Parameter" -> {
                    val name = args.getOrNull(1)?.toString() ?: "p"
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.ParameterExpression", GuestExpr.Parameter(name)))
                }
                "Constant" -> {
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.ConstantExpression", GuestExpr.Constant(unwrap(args.firstOrNull()))))
                }
                "Property", "Field", "PropertyOrField" -> {
                    val target = extractExpr(args.getOrNull(0))
                    val second = unwrap(args.getOrNull(1))
                    val memberName = when (second) {
                        is ManagedObject -> second.hostState["propertyName"]?.toString()
                            ?: second.hostState["fieldName"]?.toString()
                            ?: second.hostState["methodName"]?.toString()?.removePrefix("get_")
                            ?: second.hostState["stringValue"]?.toString()
                            ?: ""
                        else -> second?.toString() ?: ""
                    }
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.MemberExpression", GuestExpr.Member(target, memberName)))
                }
                "Equal", "NotEqual", "AndAlso", "And", "OrElse", "Or",
                "LessThan", "LessThanOrEqual", "GreaterThan", "GreaterThanOrEqual",
                "Add", "Subtract", "Multiply", "Divide" -> {
                    val left = extractExpr(args.getOrNull(0)) ?: GuestExpr.Constant(null)
                    val right = extractExpr(args.getOrNull(1)) ?: GuestExpr.Constant(null)
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.BinaryExpression", GuestExpr.Binary(methodName, left, right)))
                }
                "Not", "Convert", "ConvertChecked", "Quote" -> {
                    val operand = extractExpr(args.getOrNull(0)) ?: GuestExpr.Constant(null)
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.UnaryExpression", GuestExpr.Unary(methodName, operand)))
                }
                "Call" -> {
                    // Expression.Call(MethodInfo, arg0...) OR Expression.Call(instanceExpr, MethodInfo, arg0...)
                    val first = unwrap(args.getOrNull(0)) as? ManagedObject
                    val isStaticCall = first?.typeFullName == "System.Reflection.MethodInfo"
                    val instanceExpr = if (isStaticCall) null else extractExpr(first)
                    val methodObj = (if (isStaticCall) first else unwrap(args.getOrNull(1)) as? ManagedObject)
                    val ownerType = methodObj?.hostState?.get("ownerType")?.toString().orEmpty()
                    val mName = methodObj?.hostState?.get("methodName")?.toString().orEmpty()
                    val rawCallArgs = args.drop(if (isStaticCall) 1 else 2)
                    val exprArgs = if (rawCallArgs.size == 1 && rawCallArgs[0] is ManagedArray) {
                        (rawCallArgs[0] as ManagedArray).elements.mapNotNull(::extractExpr)
                    } else {
                        rawCallArgs.mapNotNull(::extractExpr)
                    }
                    HostCallResult(
                        true,
                        wrapExpr(
                            "System.Linq.Expressions.MethodCallExpression",
                            GuestExpr.MethodCall(instanceExpr, ownerType, mName, exprArgs),
                        ),
                    )
                }
                "Lambda" -> {
                    val body = extractExpr(args.getOrNull(0)) ?: GuestExpr.Constant(true)
                    val paramsArg = unwrap(args.getOrNull(1))
                    val params = when (paramsArg) {
                        is ManagedArray -> paramsArg.elements.mapNotNull { extractExpr(it) as? GuestExpr.Parameter }
                        else -> extractSequence(paramsArg).mapNotNull { extractExpr(it) as? GuestExpr.Parameter }
                    }
                    HostCallResult(true, wrapExpr("System.Linq.Expressions.LambdaExpression", GuestExpr.Lambda(body, params)))
                }
                "New" -> {
                    val ctorOrType = unwrap(args.getOrNull(0)) as? ManagedObject
                    val targetType = ctorOrType?.hostState?.get("targetType")?.toString()
                        ?: ctorOrType?.hostState?.get("ownerType")?.toString()
                        ?: ctorOrType?.hostState?.get("declaringType")?.toString()
                        ?: ctorOrType?.hostState?.get("stringValue")?.toString()
                        ?: "System.Object"
                    val rawArgs = unwrap(args.getOrNull(1))
                    val exprArgs: List<GuestExpr> = when (rawArgs) {
                        is ManagedArray -> rawArgs.elements.mapNotNull(::extractExpr)
                        null -> emptyList()
                        else -> extractSequence(rawArgs).mapNotNull(::extractExpr)
                    }
                    val rawMembers = unwrap(args.getOrNull(2))
                    val memberNames: List<String> = when (rawMembers) {
                        is ManagedArray -> rawMembers.elements.mapNotNull { m ->
                            (unwrap(m) as? ManagedObject)?.let { mo ->
                                mo.hostState["propertyName"]?.toString()
                                    ?: mo.hostState["methodName"]?.toString()?.removePrefix("get_")
                                    ?: mo.hostState["stringValue"]?.toString()
                            }
                        }
                        else -> emptyList()
                    }
                    HostCallResult(
                        true,
                        wrapExpr(
                            "System.Linq.Expressions.NewExpression",
                            GuestExpr.New(targetType, exprArgs, memberNames),
                        ),
                    )
                }
                else -> null
            }
        }
        if (receiver != null && methodName == "Compile") {
            return HostCallResult(true, receiver)
        }
        if (receiver != null) {
            val expr = receiver.hostState["expr"] as? GuestExpr ?: return null
            return handleExpressionProperty(expr, methodName)
        }
        return null
    }

    /** `Func<..>.Invoke(...)` on the object returned by `LambdaExpression.Compile()`. */
    private fun invokeCompiledLambda(receiver: Any?, args: List<Any?>): HostCallResult? {
        val obj = unwrap(receiver) as? ManagedObject ?: return null
        val lambda = obj.hostState["expr"] as? GuestExpr.Lambda ?: return null
        val env = IdentityHashMap<GuestExpr.Parameter, Any?>()
        lambda.params.forEachIndexed { i, p -> env[p] = unwrap(args.getOrNull(i)) }
        return HostCallResult(true, evalExpr(lambda.body, env))
    }

    private fun exprTypeName(e: GuestExpr): String = when (e) {
        is GuestExpr.Parameter -> "System.Linq.Expressions.ParameterExpression"
        is GuestExpr.Constant -> "System.Linq.Expressions.ConstantExpression"
        is GuestExpr.Member -> "System.Linq.Expressions.MemberExpression"
        is GuestExpr.Binary -> "System.Linq.Expressions.BinaryExpression"
        is GuestExpr.Unary -> "System.Linq.Expressions.UnaryExpression"
        is GuestExpr.MethodCall -> "System.Linq.Expressions.MethodCallExpression"
        is GuestExpr.Lambda -> "System.Linq.Expressions.LambdaExpression"
        is GuestExpr.New -> "System.Linq.Expressions.NewExpression"
    }

    private fun makeStringArrayOrList(items: List<GuestExpr>, elementType: String): ManagedObject =
        wrapQueryable(items.map { wrapExpr(exprTypeName(it), it) })

    private fun handleExpressionProperty(expr: GuestExpr, methodName: String): HostCallResult? {
        fun w(e: GuestExpr?): HostCallResult = HostCallResult(true, e?.let { wrapExpr(exprTypeName(it), it) })
        return when (methodName) {
            "get_Body" -> (expr as? GuestExpr.Lambda)?.let { w(it.body) }
            "get_Parameters" -> (expr as? GuestExpr.Lambda)?.let {
                HostCallResult(true, makeStringArrayOrList(it.params, "System.Linq.Expressions.ParameterExpression"))
            }
            "get_Name" -> when (expr) {
                is GuestExpr.Parameter -> HostCallResult(true, expr.name)
                is GuestExpr.Lambda -> HostCallResult(true, null)
                else -> null
            }
            "get_Left" -> (expr as? GuestExpr.Binary)?.let { w(it.left) }
            "get_Right" -> (expr as? GuestExpr.Binary)?.let { w(it.right) }
            "get_Operand" -> (expr as? GuestExpr.Unary)?.let { w(it.operand) }
            "get_Expression" -> (expr as? GuestExpr.Member)?.let { w(it.target) }
            "get_Object" -> (expr as? GuestExpr.MethodCall)?.let { w(it.instance) }
            "get_Arguments" -> when (expr) {
                is GuestExpr.MethodCall -> HostCallResult(true, makeStringArrayOrList(expr.args, "System.Linq.Expressions.Expression"))
                is GuestExpr.New -> HostCallResult(true, makeStringArrayOrList(expr.args, "System.Linq.Expressions.Expression"))
                else -> null
            }
            "get_Value" -> (expr as? GuestExpr.Constant)?.let { HostCallResult(true, it.value) }
            "get_Member" -> (expr as? GuestExpr.Member)?.let { m ->
                HostCallResult(true, ManagedObject("System.Reflection.PropertyInfo").apply {
                    hostState["propertyName"] = m.memberName
                    hostState["methodName"] = "get_${m.memberName}"
                    hostState["stringValue"] = m.memberName
                })
            }
            "get_Method" -> (expr as? GuestExpr.MethodCall)?.let { c ->
                HostCallResult(true, ManagedObject("System.Reflection.MethodInfo").apply {
                    hostState["ownerType"] = c.ownerType
                    hostState["methodName"] = c.methodName
                    hostState["stringValue"] = c.methodName
                })
            }
            "get_NodeType" -> {
                // System.Linq.Expressions.ExpressionType numeric values.
                val v = when (expr) {
                    is GuestExpr.Parameter -> 38
                    is GuestExpr.Constant -> 9
                    is GuestExpr.Member -> 23
                    is GuestExpr.MethodCall -> 6
                    is GuestExpr.Lambda -> 18
                    is GuestExpr.New -> 31
                    is GuestExpr.Unary -> when (expr.op) { "Not" -> 34; "Convert" -> 10; "ConvertChecked" -> 11; "Quote" -> 47; else -> 10 }
                    is GuestExpr.Binary -> when (expr.op) {
                        "Add" -> 0; "And" -> 2; "AndAlso" -> 3; "Divide" -> 12; "Equal" -> 13
                        "GreaterThan" -> 15; "GreaterThanOrEqual" -> 16; "LessThan" -> 20; "LessThanOrEqual" -> 21
                        "Multiply" -> 25; "NotEqual" -> 35; "Or" -> 36; "OrElse" -> 37; "Subtract" -> 42
                        else -> 0
                    }
                }
                HostCallResult(true, v)
            }
            "ToString" -> HostCallResult(true, describeExpr(expr))
            else -> null
        }
    }

    private fun describeExpr(e: GuestExpr): String = when (e) {
        is GuestExpr.Parameter -> e.name
        is GuestExpr.Constant -> e.value?.toString() ?: "null"
        is GuestExpr.Member -> (e.target?.let { describeExpr(it) + "." } ?: "") + e.memberName
        is GuestExpr.Binary -> "(" + describeExpr(e.left) + " " + e.op + " " + describeExpr(e.right) + ")"
        is GuestExpr.Unary -> e.op + "(" + describeExpr(e.operand) + ")"
        is GuestExpr.MethodCall -> (e.instance?.let { describeExpr(it) + "." } ?: (e.ownerType + ".")) + e.methodName + "(" + e.args.joinToString(", ") { describeExpr(it) } + ")"
        is GuestExpr.Lambda -> "(" + e.params.joinToString(", ") { it.name } + ") => " + describeExpr(e.body)
        is GuestExpr.New -> "new " + e.targetType + "(" + e.args.joinToString(", ") { describeExpr(it) } + ")"
    }

    // --- System.Linq.Queryable ---------------------------------------------

    private fun handleQueryable(methodName: String, args: List<Any?>): HostCallResult? {
        val items = extractSequence(args.getOrNull(0))
        val fn = unwrap(args.getOrNull(1))
        return when (methodName) {
            "AsQueryable", "Cast", "OfType", "ToList" -> HostCallResult(true, wrapQueryable(items))
            "ToArray" -> {
                val arr = ManagedArray("System.Object", items.size) { null }
                items.forEachIndexed { i, v -> arr.elements[i] = v }
                HostCallResult(true, arr)
            }
            "Where" -> {
                val filtered = if (fn == null) items else items.filter { asBool(evalPredicateOrSelector(fn, it)) }
                HostCallResult(true, wrapQueryable(filtered))
            }
            "Select" -> {
                val mapped = if (fn == null) items else items.map { evalPredicateOrSelector(fn, it) }
                HostCallResult(true, wrapQueryable(mapped))
            }
            "OrderBy", "ThenBy" -> {
                val sorted = if (fn == null) items else items.sortedWith { a, b ->
                    compareClr(evalPredicateOrSelector(fn, a), evalPredicateOrSelector(fn, b))
                }
                HostCallResult(true, wrapQueryable(sorted))
            }
            "OrderByDescending", "ThenByDescending" -> {
                val sorted = if (fn == null) items else items.sortedWith { a, b ->
                    compareClr(evalPredicateOrSelector(fn, b), evalPredicateOrSelector(fn, a))
                }
                HostCallResult(true, wrapQueryable(sorted))
            }
            "First" -> {
                val hit = if (fn == null) items.firstOrNull() else items.firstOrNull { asBool(evalPredicateOrSelector(fn, it)) }
                if (hit == null && items.isEmpty()) {
                    throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                }
                HostCallResult(true, hit)
            }
            "FirstOrDefault" -> {
                val hit = if (fn == null) items.firstOrNull() else items.firstOrNull { asBool(evalPredicateOrSelector(fn, it)) }
                HostCallResult(true, hit)
            }
            "Last", "LastOrDefault" -> {
                val hit = if (fn == null) items.lastOrNull() else items.lastOrNull { asBool(evalPredicateOrSelector(fn, it)) }
                if (hit == null && methodName == "Last") {
                    throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                }
                HostCallResult(true, hit)
            }
            "Single", "SingleOrDefault" -> {
                val matched = if (fn == null) items else items.filter { asBool(evalPredicateOrSelector(fn, it)) }
                if (matched.size > 1) {
                    throw SilverlightExecutionException("InvalidOperationException: Sequence contains more than one element")
                }
                if (matched.isEmpty() && methodName == "Single") {
                    throw SilverlightExecutionException("InvalidOperationException: Sequence contains no elements")
                }
                HostCallResult(true, matched.firstOrNull())
            }
            "Count" -> {
                val count = if (fn == null) items.size else items.count { asBool(evalPredicateOrSelector(fn, it)) }
                HostCallResult(true, count)
            }
            "Any" -> {
                val any = if (fn == null) items.isNotEmpty() else items.any { asBool(evalPredicateOrSelector(fn, it)) }
                HostCallResult(true, boolInt(any))
            }
            "All" -> {
                val all = fn == null || items.all { asBool(evalPredicateOrSelector(fn, it)) }
                HostCallResult(true, boolInt(all))
            }
            "Skip" -> HostCallResult(true, wrapQueryable(items.drop(asInt(fn).coerceAtLeast(0))))
            "Take" -> HostCallResult(true, wrapQueryable(items.take(asInt(fn).coerceAtLeast(0))))
            "Distinct" -> HostCallResult(true, wrapQueryable(items.distinct()))
            "Reverse" -> HostCallResult(true, wrapQueryable(items.reversed()))
            "Join" -> {
                val inner = extractSequence(args.getOrNull(1))
                val outerKeySel = unwrap(args.getOrNull(2))
                val innerKeySel = unwrap(args.getOrNull(3))
                val resultSel = unwrap(args.getOrNull(4))
                val out = ArrayList<Any?>()
                for (o in items) {
                    val ok = evalPredicateOrSelector(outerKeySel, o)
                    for (i in inner) {
                        val ik = evalPredicateOrSelector(innerKeySel, i)
                        if (clrValuesEqual(ok, ik)) {
                            out.add(evalBinarySelector(resultSel, o, i))
                        }
                    }
                }
                HostCallResult(true, wrapQueryable(out))
            }
            "GroupJoin" -> {
                val inner = extractSequence(args.getOrNull(1))
                val outerKeySel = unwrap(args.getOrNull(2))
                val innerKeySel = unwrap(args.getOrNull(3))
                val resultSel = unwrap(args.getOrNull(4))
                val out = ArrayList<Any?>()
                for (o in items) {
                    val ok = evalPredicateOrSelector(outerKeySel, o)
                    val group = inner.filter { i -> clrValuesEqual(ok, evalPredicateOrSelector(innerKeySel, i)) }
                    out.add(evalBinarySelector(resultSel, o, wrapQueryable(group)))
                }
                HostCallResult(true, wrapQueryable(out))
            }
            "SelectMany" -> {
                val out = ArrayList<Any?>()
                val resultSel = unwrap(args.getOrNull(2))
                for (o in items) {
                    val seq = extractSequence(evalPredicateOrSelector(fn, o))
                    if (resultSel != null) {
                        for (i in seq) out.add(evalBinarySelector(resultSel, o, i))
                    } else {
                        out.addAll(seq)
                    }
                }
                HostCallResult(true, wrapQueryable(out))
            }
            "Concat" -> HostCallResult(true, wrapQueryable(items + extractSequence(args.getOrNull(1))))
            "Union" -> HostCallResult(true, wrapQueryable((items + extractSequence(args.getOrNull(1))).distinct()))
            else -> null
        }
    }

    private fun evalPredicateOrSelector(fn: Any?, item: Any?): Any? = when (fn) {
        is ManagedDelegate -> invokeDelegateCallback(fn, listOf(item))
        is ManagedObject -> {
            val expr = extractExpr(fn)
            if (expr is GuestExpr.Lambda) {
                val env = IdentityHashMap<GuestExpr.Parameter, Any?>()
                expr.params.firstOrNull()?.let { env[it] = item }
                evalExpr(expr.body, env)
            } else if (expr != null) {
                evalExpr(expr, IdentityHashMap())
            } else {
                item
            }
        }
        else -> item
    }

    private fun evalExpr(expr: GuestExpr, env: IdentityHashMap<GuestExpr.Parameter, Any?>): Any? = when (expr) {
        is GuestExpr.Parameter -> env[expr]
        is GuestExpr.Constant -> expr.value
        is GuestExpr.Unary -> {
            val v = evalExpr(expr.operand, env)
            when (expr.op) {
                "Not" -> boolInt(!asBool(v))
                "Quote", "Convert", "ConvertChecked" -> v
                else -> v
            }
        }
        is GuestExpr.Member -> {
            val target = expr.target?.let { evalExpr(it, env) }
            readGuestMember(target, expr.memberName)
        }
        is GuestExpr.Binary -> {
            when (expr.op) {
                "AndAlso", "And" -> boolInt(asBool(evalExpr(expr.left, env)) && asBool(evalExpr(expr.right, env)))
                "OrElse", "Or" -> boolInt(asBool(evalExpr(expr.left, env)) || asBool(evalExpr(expr.right, env)))
                "Equal" -> boolInt(clrValuesEqual(evalExpr(expr.left, env), evalExpr(expr.right, env)))
                "NotEqual" -> boolInt(!clrValuesEqual(evalExpr(expr.left, env), evalExpr(expr.right, env)))
                "LessThan" -> boolInt(compareClr(evalExpr(expr.left, env), evalExpr(expr.right, env)) < 0)
                "LessThanOrEqual" -> boolInt(compareClr(evalExpr(expr.left, env), evalExpr(expr.right, env)) <= 0)
                "GreaterThan" -> boolInt(compareClr(evalExpr(expr.left, env), evalExpr(expr.right, env)) > 0)
                "GreaterThanOrEqual" -> boolInt(compareClr(evalExpr(expr.left, env), evalExpr(expr.right, env)) >= 0)
                "Add" -> asDouble(evalExpr(expr.left, env)) + asDouble(evalExpr(expr.right, env))
                "Subtract" -> asDouble(evalExpr(expr.left, env)) - asDouble(evalExpr(expr.right, env))
                "Multiply" -> asDouble(evalExpr(expr.left, env)) * asDouble(evalExpr(expr.right, env))
                "Divide" -> asDouble(evalExpr(expr.left, env)).let { l ->
                    val r = asDouble(evalExpr(expr.right, env))
                    if (r == 0.0) throw SilverlightExecutionException("DivideByZeroException: Attempted to divide by zero.") else l / r
                }
                else -> 0
            }
        }
        is GuestExpr.MethodCall -> {
            val target = expr.instance?.let { evalExpr(it, env) }
            val evaluatedArgs = expr.args.map { evalExpr(it, env) }
            when {
                target is String -> when (expr.methodName) {
                    "Contains" -> boolInt(target.contains(evaluatedArgs.firstOrNull()?.toString() ?: ""))
                    "StartsWith" -> boolInt(target.startsWith(evaluatedArgs.firstOrNull()?.toString() ?: ""))
                    "EndsWith" -> boolInt(target.endsWith(evaluatedArgs.firstOrNull()?.toString() ?: ""))
                    "Equals" -> boolInt(target == evaluatedArgs.firstOrNull()?.toString())
                    "ToLower", "ToLowerInvariant" -> target.lowercase()
                    "ToUpper", "ToUpperInvariant" -> target.uppercase()
                    else -> target
                }
                target is ManagedObject && invokeGuestMethodCallback != null &&
                    assemblySet.findMethod(target.typeFullName, expr.methodName, evaluatedArgs.size) != null ->
                    invokeGuestMethodCallback.invoke(target, expr.methodName, evaluatedArgs)
                else -> null
            }
        }
        is GuestExpr.Lambda -> expr
        is GuestExpr.New -> {
            val evaluatedArgs = expr.args.map { evalExpr(it, env) }
            val created = createInstanceCallback?.invoke(expr.targetType, evaluatedArgs)
                ?: ManagedObject(expr.targetType)
            expr.memberNames.forEachIndexed { idx, name ->
                if (idx < evaluatedArgs.size && name.isNotEmpty()) {
                    created.fields[name] = evaluatedArgs[idx]
                    created.fields["<$name>k__BackingField"] = evaluatedArgs[idx]
                    created.hostState[name] = evaluatedArgs[idx]
                }
            }
            created
        }
    }

    private fun evalBinarySelector(fn: Any?, a: Any?, b: Any?): Any? = when (fn) {
        is ManagedDelegate -> invokeDelegateCallback(fn, listOf(a, b))
        is ManagedObject -> {
            val expr = extractExpr(fn)
            if (expr is GuestExpr.Lambda) {
                val env = IdentityHashMap<GuestExpr.Parameter, Any?>()
                expr.params.getOrNull(0)?.let { env[it] = a }
                expr.params.getOrNull(1)?.let { env[it] = b }
                evalExpr(expr.body, env)
            } else if (expr != null) {
                evalExpr(expr, IdentityHashMap())
            } else {
                a
            }
        }
        else -> a
    }

    fun readGuestMember(target: Any?, memberName: String): Any? {
        val obj = unwrap(target) as? ManagedObject ?: return null
        if (memberName.isEmpty()) return null
        if (obj.fields.containsKey(memberName)) return unwrap(obj.fields[memberName])
        val backing = "<$memberName>k__BackingField"
        if (obj.fields.containsKey(backing)) return unwrap(obj.fields[backing])
        val cb = invokeGuestMethodCallback
        if (cb != null && assemblySet.findMethod(obj.typeFullName, "get_$memberName", 0) != null) {
            return runCatching { cb.invoke(obj, "get_$memberName", emptyList()) }.getOrNull()
        }
        return obj.hostState[memberName]
    }

    // --- IsolatedStorage JSON Persistence for DataContext ------------------

    private fun persistDatabase(dc: ManagedObject) {
        val dbFile = dc.hostState["linqDbFile"] as? String ?: return
        val schemaVersion = dc.hostState["linqSchemaVersion"] as? Int ?: 0
        @Suppress("UNCHECKED_CAST")
        val tables = (dc.hostState["linqTables"] as? Map<String, ManagedObject>).orEmpty()
        val sb = StringBuilder()
        sb.append("{\"schemaVersion\":").append(schemaVersion).append(",\"tables\":{")
        var firstTable = true
        for ((entityType, tblObj) in tables) {
            if (!firstTable) sb.append(',')
            firstTable = false
            sb.append('"').append(esc(entityType)).append("\":[")
            val rows = (tblObj.hostState["list"] as? List<*>).orEmpty()
            var firstRow = true
            for (row in rows) {
                val mObj = unwrap(row) as? ManagedObject ?: continue
                if (!firstRow) sb.append(',')
                firstRow = false
                sb.append("{\"__type\":\"").append(esc(mObj.typeFullName)).append("\",\"fields\":{")
                var firstField = true
                for ((fName, fVal) in mObj.fields) {
                    if (!firstField) sb.append(',')
                    firstField = false
                    sb.append('"').append(esc(fName)).append("\":").append(encodeScalar(unwrap(fVal)))
                }
                sb.append("}}")
            }
            sb.append(']')
        }
        sb.append("}}")
        isolatedStorage.createDirectory("linq-db")
        isolatedStorage.writeFile(dbFile, sb.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun loadPersistedDatabaseIfPresent(dc: ManagedObject) {
        val dbFile = dc.hostState["linqDbFile"] as? String ?: return
        if (!isolatedStorage.fileExists(dbFile)) return
        val raw = runCatching { String(isolatedStorage.readFile(dbFile), StandardCharsets.UTF_8) }.getOrNull() ?: return
        val parser = SimpleJsonReader(raw)
        val root = runCatching { parser.readValue() as? Map<*, *> }.getOrNull() ?: return
        val sv = (root["schemaVersion"] as? Number)?.toInt() ?: 0
        dc.hostState["linqSchemaVersion"] = sv
        val tablesMap = root["tables"] as? Map<*, *> ?: return
        for ((k, v) in tablesMap) {
            val entityType = k?.toString() ?: continue
            val rows = v as? List<*> ?: continue
            val tblObj = getOrCreateTable(dc, entityType)
            @Suppress("UNCHECKED_CAST")
            val targetList = tblObj.hostState.getOrPut("list") { ArrayList<Any?>() } as MutableList<Any?>
            targetList.clear()
            for (rowEntry in rows) {
                val rowMap = rowEntry as? Map<*, *> ?: continue
                val typeName = rowMap["__type"]?.toString()?.takeIf { it.isNotBlank() } ?: entityType
                val obj = ManagedObject(typeName)
                for (f in assemblySet.collectInstanceFields(typeName)) {
                    obj.fields.putIfAbsent(f.name, CliAssemblySet.defaultValueFor(f.typeTag))
                }
                val fieldsMap = rowMap["fields"] as? Map<*, *>
                if (fieldsMap != null) {
                    for ((fn, fv) in fieldsMap) {
                        val fieldKey = fn?.toString() ?: continue
                        obj.fields[fieldKey] = fv
                    }
                }
                targetList.add(obj)
            }
        }
    }

    private fun encodeScalar(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"${esc(value)}\""
        is Boolean -> if (value) "1" else "0"
        is Int, is Long -> value.toString()
        is Double, is Float -> {
            val d = (value as Number).toDouble()
            if (d.isFinite()) d.toString() else "0.0"
        }
        is Char -> value.code.toString()
        is ManagedObject -> {
            val dtMs = value.hostState["epochMs"] as? Long
            if (dtMs != null) dtMs.toString()
            else "\"${esc(value.hostState["stringValue"]?.toString() ?: "")}\""
        }
        else -> "\"${esc(value.toString())}\""
    }

    private fun esc(s: String): String = buildString(s.length + 4) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    private class SimpleJsonReader(private val s: String) {
        private var pos = 0

        fun readValue(): Any? {
            skipWs()
            if (pos >= s.length) return null
            return when (s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                'n' -> { pos += 4; null }
                't' -> { pos += 4; 1 }
                'f' -> { pos += 5; 0 }
                else -> readNumber()
            }
        }

        private fun readObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // '{'
            skipWs()
            if (pos < s.length && s[pos] == '}') { pos++; return map }
            while (pos < s.length) {
                skipWs()
                val key = readString()
                skipWs()
                if (pos < s.length && s[pos] == ':') pos++
                val v = readValue()
                map[key] = v
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == '}') { pos++; break }
                break
            }
            return map
        }

        private fun readArray(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // '['
            skipWs()
            if (pos < s.length && s[pos] == ']') { pos++; return list }
            while (pos < s.length) {
                list += readValue()
                skipWs()
                if (pos < s.length && s[pos] == ',') { pos++; continue }
                if (pos < s.length && s[pos] == ']') { pos++; break }
                break
            }
            return list
        }

        private fun readString(): String {
            if (pos < s.length && s[pos] == '"') pos++
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                if (c == '"') break
                if (c == '\\' && pos < s.length) {
                    when (val esc = s[pos++]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun readNumber(): Number {
            val start = pos
            while (pos < s.length && (s[pos].isDigit() || s[pos] in "-+.eE")) pos++
            val token = s.substring(start, pos)
            return if ('.' in token || 'e' in token || 'E' in token) {
                token.toDoubleOrNull() ?: 0.0
            } else {
                token.toIntOrNull() ?: token.toLongOrNull() ?: 0
            }
        }

        private fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }
    }

    // --- Helpers -----------------------------------------------------------

    private fun sanitizeConnectionString(raw: String): String {
        val afterSource = raw.substringAfter("isostore:/", raw.substringAfter("Data Source=", raw))
            .substringBefore(';')
            .trim()
            .trim('/', '\\', '"', '\'')
        return afterSource.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "default_linq" }
    }

    private fun wrapExpr(typeName: String, expr: GuestExpr): ManagedObject =
        ManagedObject(typeName).apply { hostState["expr"] = expr }

    private fun extractExpr(value: Any?): GuestExpr? {
        val obj = unwrap(value) as? ManagedObject ?: return null
        val expr = obj.hostState["expr"] as? GuestExpr
        return if (expr is GuestExpr.Unary && expr.op == "Quote") expr.operand else expr
    }

    private fun wrapQueryable(items: List<Any?>): ManagedObject =
        ManagedObject("System.Collections.Generic.List").apply {
            hostState["list"] = ArrayList(items)
        }

    private fun extractSequence(source: Any?): List<Any?> = when (val u = unwrap(source)) {
        null -> emptyList()
        is ManagedArray -> u.elements.toList()
        is ManagedEnumerator -> u.values
        is ManagedObject -> (u.hostState["list"] as? List<*>)?.toList().orEmpty()
        is List<*> -> u
        else -> emptyList()
    }

    private fun clrValuesEqual(a: Any?, b: Any?): Boolean {
        val u1 = unwrap(a)
        val u2 = unwrap(b)
        if (u1 == null || u2 == null) return u1 == u2
        if (u1 is Number && u2 is Number) {
            return if (u1 is Double || u2 is Double || u1 is Float || u2 is Float) {
                u1.toDouble() == u2.toDouble()
            } else {
                u1.toLong() == u2.toLong()
            }
        }
        if (u1 is Boolean || u2 is Boolean) return asBool(u1) == asBool(u2)
        return u1.toString() == u2.toString()
    }

    private fun compareClr(a: Any?, b: Any?): Int {
        val u1 = unwrap(a)
        val u2 = unwrap(b)
        if (u1 === u2) return 0
        if (u1 == null) return -1
        if (u2 == null) return 1
        if (u1 is ManagedObject && u2 is ManagedObject) {
            val t1 = u1.hostState["epochMs"] as? Long ?: u1.hostState["ticks"] as? Long
            val t2 = u2.hostState["epochMs"] as? Long ?: u2.hostState["ticks"] as? Long
            if (t1 != null && t2 != null) return t1.compareTo(t2)
        }
        if (u1 is Number && u2 is Number) {
            return if (u1 is Double || u2 is Double || u1 is Float || u2 is Float) {
                u1.toDouble().compareTo(u2.toDouble())
            } else {
                u1.toLong().compareTo(u2.toLong())
            }
        }
        return u1.toString().compareTo(u2.toString())
    }

    private fun unwrap(v: Any?): Any? = if (v is ManagedSlotRef) v.get() else v

    private fun asInt(v: Any?): Int = when (val u = unwrap(v)) {
        null -> 0
        is Int -> u
        is Number -> u.toInt()
        is Boolean -> if (u) 1 else 0
        else -> u.toString().toIntOrNull() ?: 0
    }

    private fun asDouble(v: Any?): Double = when (val u = unwrap(v)) {
        null -> 0.0
        is Number -> u.toDouble()
        else -> u.toString().toDoubleOrNull() ?: 0.0
    }

    private fun asBool(v: Any?): Boolean = when (val u = unwrap(v)) {
        null -> false
        is Boolean -> u
        is Number -> u.toInt() != 0
        else -> u.toString().equals("true", ignoreCase = true)
    }

    private fun boolInt(value: Boolean): Int = if (value) 1 else 0
}
