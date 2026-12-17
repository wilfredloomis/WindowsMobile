package org.lumiax.runtimes.silverlight.host

import org.lumiax.runtimes.silverlight.vm.ManagedArray
import org.lumiax.runtimes.silverlight.vm.ManagedObject
import org.lumiax.runtimes.silverlight.vm.ManagedSlotRef

/**
 * Minimal Windows Phone 7/8.1 `{Binding}` engine (Phase 7).
 *
 * Resolves property paths against a guest `dataContext` (or a named element),
 * applies a registered converter, and formats the result with `StringFormat`.
 * Values produced by the sandboxed CIL VM are `ManagedObject`, `ManagedArray`,
 * `ManagedDelegate`, boxed primitives and plain Kotlin collections/maps.
 */
class BindingEngine {
    /** Converter registered in XAML (`{StaticResource MyConverter}`) or code. */
    fun interface ValueConverter {
        fun convert(value: Any?, parameter: String?): Any?
        fun convertBack(value: Any?, parameter: String?): Any? = value
    }

    data class Conversion(
        val converterKey: String? = null,
        val converter: ValueConverter? = null,
        val parameter: String? = null,
    )

    data class BindingDescription(
        val path: String?,
        val elementName: String?,
        val mode: String = "OneWay",
        val stringFormat: String? = null,
        val converter: Conversion = Conversion(),
        val fallbackValue: String? = null,
    ) {
        val isOneWay: Boolean get() = !mode.equals("TwoWay", ignoreCase = true) &&
            !mode.equals("OneTime", ignoreCase = true)
    }

    private val converters = LinkedHashMap<String, ValueConverter>()

    /** Optional VM hook for invoking C# property getters (`get_Name`) and reading `<Name>k__BackingField`. */
    var managedPropertyReader: ((ManagedObject, String) -> Any?)? = null

    /** Optional VM hook for invoking C# property setters (`set_Name`). */
    var managedPropertyWriter: ((ManagedObject, String, Any?) -> Boolean)? = null

    fun registerConverter(key: String, converter: ValueConverter) {
        converters[key] = converter
    }

    fun clearConverters() = converters.clear()

    /** Registers the standard Windows Phone converters used by item templates. */
    fun registerBuiltInConverters() {
        registerConverter("BooleanToVisibilityConverter", ValueConverter { value, _ ->
            if (value == 1 || value == true || value == "True" || value == "true") 0 /* Visible */ else 1 /* Collapsed */
        })
        registerConverter("InverseBooleanToVisibilityConverter", ValueConverter { value, _ ->
            if (value == 1 || value == true || value == "True" || value == "true") 1 /* Collapsed */ else 0 /* Visible */
        })
        registerConverter("NullToVisibilityConverter", ValueConverter { value, _ ->
            if (value != null && value.toString().isNotEmpty()) 0 /* Visible */ else 1 /* Collapsed */
        })
        registerConverter("BooleanToOpacityConverter", ValueConverter { value, _ ->
            if (value == 1 || value == true || value == "True" || value == "true") 1.0 else 0.0
        })
        registerConverter("IntToStringConverter", ValueConverter { value, parameter ->
            val number = when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: 0
                else -> 0
            }
            parameter?.let { String.format(java.util.Locale.US, it, number) } ?: number.toString()
        })
    }

    init {
        registerBuiltInConverters()
    }

    /**
     * Parses a `{Binding ...}` markup extension body (without braces).
     * Returns null when the markup is not a binding.
     */
    fun parse(raw: String): BindingDescription? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{", ignoreCase = true) || !trimmed.endsWith("}")) return null
        val body = trimmed.substring(1, trimmed.length - 1).trim()
        if (!body.startsWith("Binding", ignoreCase = true)) return null
        var rest = body.substring("Binding".length).trimStart()
        if (rest.startsWith(",")) rest = rest.substring(1).trim()

        var path: String? = null
        var elementName: String? = null
        var mode = "OneWay"
        var stringFormat: String? = null
        var fallbackValue: String? = null
        var converterKey: String? = null
        var parameter: String? = null

        for (part in splitArguments(rest)) {
            val eq = part.indexOf('=')
            val key = (if (eq >= 0) part.substring(0, eq) else part).trim()
            var value = (if (eq >= 0) part.substring(eq + 1) else "").trim().trim('\'', '"')
            if (value.length >= 2 && value.startsWith('{') && value.endsWith('}')) {
                value = value.substring(1, value.length - 1).trim()
            }
            when {
                key.equals("Path", ignoreCase = true) -> path = value
                key.equals("ElementName", ignoreCase = true) -> elementName = value
                key.equals("Mode", ignoreCase = true) -> mode = value
                key.equals("StringFormat", ignoreCase = true) -> stringFormat = value
                key.equals("FallbackValue", ignoreCase = true) -> fallbackValue = value
                key.equals("Converter", ignoreCase = true) ->
                    converterKey = value.substringAfter("StaticResource ", "").trim()
                key.equals("ConverterParameter", ignoreCase = true) -> parameter = value
                path == null && key.isNotEmpty() && !key.contains('=') -> path = key
            }
        }
        return BindingDescription(
            path = path,
            elementName = elementName,
            mode = mode,
            stringFormat = stringFormat,
            converter = Conversion(converterKey = converterKey, parameter = parameter),
            fallbackValue = fallbackValue,
        )
    }

    /** Resolves a binding against the given context and named element scope. */
    fun resolve(
        binding: BindingDescription,
        dataContext: Any?,
        namedElements: Map<String, Any?> = emptyMap(),
    ): Any? {
        val source = if (!binding.elementName.isNullOrBlank()) {
            namedElements[binding.elementName]
        } else {
            dataContext
        }
        val raw = binding.path?.takeIf { it.isNotBlank() }?.let { resolvePath(source, it) } ?: source
        val converted = with(binding.converter) {
            val c = converter ?: converterKey?.let { converters[it] }
            if (c != null) c.convert(raw, parameter) else raw
        }
        val resolved = converted ?: binding.fallbackValue
        return binding.stringFormat?.let { format(it, resolved) } ?: resolved
    }

    /** Writes back a `TwoWay` binding value to the source property. */
    fun updateSource(
        binding: BindingDescription,
        dataContext: Any?,
        newValue: Any?,
        namedElements: Map<String, Any?> = emptyMap(),
    ) {
        if (!binding.isOneWay && !binding.path.isNullOrBlank()) {
            val source = if (!binding.elementName.isNullOrBlank()) {
                namedElements[binding.elementName]
            } else {
                dataContext
            }
            val value = with(binding.converter) {
                val c = converter ?: converterKey?.let { converters[it] }
                if (c != null) c.convertBack(newValue, parameter) else newValue
            }
            setPath(source, binding.path!!, value)
        }
    }

    /** Resolves a dotted path, including numeric list indices (`Items[0].Name`). */
    fun resolvePath(source: Any?, path: String): Any? {
        var current = unwrap(source)
        for (segment in path.split('.')) {
            val trimmed = segment.trim()
            if (trimmed.isEmpty()) continue
            val bracket = trimmed.indexOf('[')
            val property = if (bracket >= 0) trimmed.substring(0, bracket) else trimmed
            if (property.isNotBlank()) current = readProperty(current, property)
            var idx = bracket
            while (idx >= 0 && current != null) {
                val end = trimmed.indexOf(']', idx + 1)
                if (end < 0) break
                val index = trimmed.substring(idx + 1, end).trim().toIntOrNull()
                current = when {
                    index == null -> null
                    current is ManagedArray -> current.elements.getOrNull(index)
                    current is List<*> -> current.getOrNull(index)
                    else -> null
                }
                idx = trimmed.indexOf('[', end + 1)
            }
        }
        return current
    }

    /**
     * Reads a CLR property (`get_Name`, `Name` field, public field) or a
     * dictionary entry from a guest object.
     */
    fun readProperty(source: Any?, name: String): Any? {
        val unwrapped = unwrap(source) ?: return null
        return when (unwrapped) {
            is ManagedObject -> unwrapped.fields[name]
                ?: unwrapped.fields["<${name}>k__BackingField"]
                ?: managedPropertyReader?.invoke(unwrapped, name)
                ?: unwrapped.hostState[name]
                ?: unwrapped.hostState["get_$name"]
                ?: unwrapped.hostState[name.lowercase()]
            is Map<*, *> -> unwrapped[name] ?: unwrapped[name.lowercase()]
            else -> null
        }
    }

    /** Writes a CLR property onto a guest object (best effort). */
    fun setPath(source: Any?, path: String, value: Any?) {
        val unwrapped = unwrap(source) ?: return
        val segments = path.split('.').filter { it.isNotBlank() }
        if (segments.isEmpty()) return
        var target = unwrapped
        for (segment in segments.dropLast(1)) {
            target = readProperty(target, segment) ?: return
        }
        val property = segments.last()
        when (val t = unwrap(target)) {
            is ManagedObject -> {
                val handled = managedPropertyWriter?.invoke(t, property, value) == true
                if (!handled) {
                    val backing = "<${property}>k__BackingField"
                    if (t.fields.containsKey(backing)) t.fields[backing] = value
                    else t.fields[property] = value
                }
            }
            is MutableMap<*, *> -> {
                @Suppress("UNCHECKED_CAST")
                val map = t as MutableMap<String, Any?>
                map[property] = value
            }
        }
    }

    fun format(format: String, value: Any?): String =
        format.replace(Regex("\\{0(?::([^}]+))?\\}")) { m ->
            formatValue(value, m.groupValues.getOrNull(1))
        }

    private fun formatValue(value: Any?, spec: String?): String {
        val text = when (value) {
            null -> ""
            is Boolean -> if (value) "True" else "False"
            is Double, is Float -> {
                val d = (value as Number).toDouble()
                if (spec != null && (spec.startsWith("F", true) || spec.startsWith("N", true))) {
                    val digits = spec.substring(1).toIntOrNull() ?: 2
                    String.format(java.util.Locale.US, "%.${digits}f", d)
                } else d.toString()
            }
            is ManagedObject -> (value.hostState["stringValue"] as? String) ?: value.typeFullName
            else -> value.toString()
        }
        return if (spec.isNullOrBlank()) text else try {
            String.format(java.util.Locale.US, "%" + spec, text)
        } catch (_: Exception) {
            text
        }
    }

    private fun unwrap(value: Any?): Any? = if (value is ManagedSlotRef) value.get() else value

    /** Splits binding arguments on commas that are not nested in braces/parentheses/quotes. */
    internal fun splitArguments(raw: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var depth = 0
        var quote: Char? = null
        for (ch in raw) {
            when {
                quote != null -> {
                    current.append(ch)
                    if (ch == quote) quote = null
                }
                ch == '\'' || ch == '"' -> { quote = ch; current.append(ch) }
                ch == '{' || ch == '(' || ch == '[' -> { depth++; current.append(ch) }
                ch == '}' || ch == ')' || ch == ']' -> { depth--; current.append(ch) }
                ch == ',' && depth == 0 -> { result += current.toString().trim(); current.clear() }
                else -> current.append(ch)
            }
        }
        if (current.isNotBlank()) result += current.toString().trim()
        return result
    }
}
