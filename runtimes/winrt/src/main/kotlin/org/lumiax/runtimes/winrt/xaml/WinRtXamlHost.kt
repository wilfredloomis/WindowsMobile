package org.lumiax.runtimes.winrt.xaml

import org.lumiax.runtimes.winrt.abi.BaseWinRtObject
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.async.CoreDispatcherPriority
import org.lumiax.runtimes.winrt.async.WinRtCoreDispatcher
import org.lumiax.runtimes.winrt.projection.EventRegistrationToken
import org.lumiax.runtimes.winrt.projection.WinRtDelegate
import org.lumiax.runtimes.winrt.projection.WinRtEventSource
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/** WinRT `Windows.UI.Xaml.Data.BindingMode`. */
enum class WinRtBindingMode {
    ONE_TIME,
    ONE_WAY,
    TWO_WAY,
}

/**
 * WinRT `INotifyPropertyChanged` observable model for XAML data binding.
 */
open class WinRtObservableObject(
    className: String = "Windows.UI.Xaml.Data.ObservableObject",
) : BaseWinRtObject(className) {
    private val values = LinkedHashMap<String, Any?>()
    val propertyChanged = WinRtEventSource<WinRtObservableObject, String>()

    fun getProperty(name: String): Any? = values[name]

    fun setProperty(name: String, value: Any?) {
        val old = values[name]
        if (old == value) return
        values[name] = value
        propertyChanged.raise(this, name)
    }

    fun allProperties(): Map<String, Any?> = values.toMap()
}

/**
 * Live binding connecting a [WinRtControl] property to a [WinRtObservableObject]
 * path (`OneTime`, `OneWay`, or `TwoWay`).
 */
class WinRtBinding(
    val target: WinRtControl,
    val targetProperty: String,
    val sourcePath: String,
    val mode: WinRtBindingMode = WinRtBindingMode.ONE_WAY,
) {
    private var attachedSource: WinRtObservableObject? = null
    private var token: EventRegistrationToken? = null
    private var updating = false

    fun attach(source: WinRtObservableObject) {
        detach()
        attachedSource = source
        pullFromSource()
        if (mode == WinRtBindingMode.ONE_WAY || mode == WinRtBindingMode.TWO_WAY) {
            val rootProp = sourcePath.substringBefore('.')
            token = source.propertyChanged.add(
                WinRtDelegate(BINDING_DELEGATE_IID) { args ->
                    val changedName = args.getOrNull(1)?.toString()
                    if (changedName == null || changedName == rootProp || changedName == sourcePath) {
                        pullFromSource()
                    }
                },
            )
        }
    }

    fun detach() {
        val src = attachedSource
        val tok = token
        if (src != null && tok != null) {
            src.propertyChanged.remove(tok)
        }
        attachedSource = null
        token = null
    }

    fun pullFromSource() {
        val src = attachedSource ?: return
        if (updating) return
        updating = true
        try {
            val resolved = resolvePath(src, sourcePath)
            target.setLocalProperty(targetProperty, resolved, notifyBinding = false)
        } finally {
            updating = false
        }
    }

    fun pushToSource(newValue: Any?) {
        if (mode != WinRtBindingMode.TWO_WAY || updating) return
        val src = attachedSource ?: return
        updating = true
        try {
            assignPath(src, sourcePath, newValue)
        } finally {
            updating = false
        }
    }

    private fun resolvePath(root: WinRtObservableObject, path: String): Any? {
        val parts = path.split('.')
        var current: Any? = root
        for (part in parts) {
            current = when (current) {
                is WinRtObservableObject -> current.getProperty(part)
                is Map<*, *> -> current[part]
                else -> return null
            }
        }
        return current
    }

    private fun assignPath(root: WinRtObservableObject, path: String, value: Any?) {
        val parts = path.split('.')
        if (parts.size == 1) {
            root.setProperty(parts[0], value)
            return
        }
        var current: Any? = root
        for (i in 0 until parts.lastIndex) {
            current = (current as? WinRtObservableObject)?.getProperty(parts[i]) ?: return
        }
        (current as? WinRtObservableObject)?.setProperty(parts.last(), value)
    }

    companion object {
        private val BINDING_DELEGATE_IID = WinRtGuid.parse("cf75d69c-f2f4-486b-b302-bb4c09baebfa")
    }
}

/**
 * WinRT XAML control tree node (`Page`, `Grid`, `StackPanel`, `Hub`, `Pivot`,
 * `CommandBar`, `AppBarButton`, `ListView`, `GridView`, `TextBlock`, `Button`,
 * `TextBox`, `PasswordBox`, `ToggleSwitch`, `Slider`, `ProgressRing`, `WebView`, `Image`, etc.)
 * with inherited `DataContext`, live `{Binding}` updates, and dispatcher-backed events.
 */
class WinRtControl(
    val typeName: String,
    val name: String? = null,
) : BaseWinRtObject("Windows.UI.Xaml.Controls.$typeName") {
    private val properties = LinkedHashMap<String, Any?>()
    private val bindings = LinkedHashMap<String, WinRtBinding>()
    val children = ArrayList<WinRtControl>()
    var parent: WinRtControl? = null
        private set

    val clickEvent = WinRtEventSource<WinRtControl, Any?>()
    val textChangedEvent = WinRtEventSource<WinRtControl, String>()
    val toggledEvent = WinRtEventSource<WinRtControl, Boolean>()
    val valueChangedEvent = WinRtEventSource<WinRtControl, Double>()

    var dataContext: WinRtObservableObject? = null
        set(value) {
            field = value
            applyDataContextRecursive(value)
        }

    fun addChild(child: WinRtControl) {
        child.parent = this
        children += child
        val ctx = effectiveDataContext()
        if (ctx != null) child.applyDataContextRecursive(ctx)
    }

    fun effectiveDataContext(): WinRtObservableObject? =
        dataContext ?: parent?.effectiveDataContext()

    fun getProperty(key: String): Any? = properties[key]

    fun setLocalProperty(key: String, value: Any?, notifyBinding: Boolean = true) {
        properties[key] = value
        if (notifyBinding) {
            bindings[key]?.pushToSource(value)
        }
    }

    fun setBinding(targetProperty: String, path: String, mode: WinRtBindingMode = WinRtBindingMode.ONE_WAY) {
        bindings.remove(targetProperty)?.detach()
        val binding = WinRtBinding(this, targetProperty, path, mode)
        bindings[targetProperty] = binding
        effectiveDataContext()?.let { binding.attach(it) }
    }

    fun findName(targetName: String): WinRtControl? {
        if (name == targetName) return this
        for (child in children) {
            child.findName(targetName)?.let { return it }
        }
        return null
    }

    /** Delivers a user interaction event through [dispatcher] (or synchronously if null). */
    fun raiseClick(dispatcher: WinRtCoreDispatcher? = null, args: Any? = null) {
        if (dispatcher != null) {
            dispatcher.runAsync(CoreDispatcherPriority.NORMAL) { clickEvent.raise(this, args) }
        } else {
            clickEvent.raise(this, args)
        }
    }

    fun setText(newText: String, dispatcher: WinRtCoreDispatcher? = null) {
        setLocalProperty("Text", newText, notifyBinding = true)
        if (dispatcher != null) {
            dispatcher.runAsync(CoreDispatcherPriority.NORMAL) { textChangedEvent.raise(this, newText) }
        } else {
            textChangedEvent.raise(this, newText)
        }
    }

    fun setIsOn(isOn: Boolean, dispatcher: WinRtCoreDispatcher? = null) {
        setLocalProperty("IsOn", isOn, notifyBinding = true)
        if (dispatcher != null) {
            dispatcher.runAsync(CoreDispatcherPriority.NORMAL) { toggledEvent.raise(this, isOn) }
        } else {
            toggledEvent.raise(this, isOn)
        }
    }

    private fun applyDataContextRecursive(ctx: WinRtObservableObject?) {
        for (binding in bindings.values) {
            if (ctx != null) binding.attach(ctx) else binding.detach()
        }
        for (child in children) {
            if (child.dataContext == null) {
                child.applyDataContextRecursive(ctx)
            }
        }
    }
}

/**
 * WinRT `Windows.UI.Xaml.Controls.Frame` hosting a navigation back-stack of WinRT pages.
 */
class WinRtFrame : BaseWinRtObject("Windows.UI.Xaml.Controls.Frame") {
    private val backStack = ArrayDeque<Pair<String, WinRtControl>>()
    var currentPageType: String? = null
        private set
    var currentContent: WinRtControl? = null
        private set

    val canGoBack: Boolean get() = backStack.isNotEmpty()
    val backStackDepth: Int get() = backStack.size

    fun navigate(pageType: String, content: WinRtControl): Boolean {
        val prevType = currentPageType
        val prevContent = currentContent
        if (prevType != null && prevContent != null) {
            backStack.addLast(prevType to prevContent)
        }
        currentPageType = pageType
        currentContent = content
        return true
    }

    fun goBack(): Boolean {
        if (backStack.isEmpty()) return false
        val (prevType, prevContent) = backStack.removeLast()
        currentPageType = prevType
        currentContent = prevContent
        return true
    }
}

/**
 * Parses Windows Phone 8.1 WinRT XAML markup into a live [WinRtControl] tree,
 * resolving `x:Name`, standard WinRT controls, and `{Binding Path, Mode=...}` expressions.
 */
object WinRtXamlParser {
    private val BINDING_REGEX = Regex("""^\{\s*Binding(?:\s+(.*))?\}$""")

    fun parse(xaml: String): WinRtControl {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xaml.toByteArray(Charsets.UTF_8)))
        return parseElement(doc.documentElement)
    }

    private fun parseElement(el: Element): WinRtControl {
        val local = el.localName ?: el.tagName.substringAfter(':')
        var name: String? = null
        val attrs = LinkedHashMap<String, String>()
        val named = el.attributes
        for (i in 0 until named.length) {
            val a = named.item(i)
            val attrName = a.localName ?: a.nodeName.substringAfter(':')
            if (a.nodeName.startsWith("xmlns")) continue
            if (attrName == "Name") {
                name = a.nodeValue
            } else {
                attrs[attrName] = a.nodeValue ?: ""
            }
        }

        val control = WinRtControl(typeName = local, name = name)
        for ((k, v) in attrs) {
            val match = BINDING_REGEX.matchEntire(v.trim())
            if (match != null) {
                val (path, mode) = parseBindingExpression(match.groupValues[1])
                if (path.isNotEmpty()) {
                    control.setBinding(k, path, mode)
                }
            } else {
                control.setLocalProperty(k, parseLiteral(v), notifyBinding = false)
            }
        }

        val childNodes = el.childNodes
        for (i in 0 until childNodes.length) {
            val node = childNodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val childEl = node as Element
                val childLocal = childEl.localName ?: childEl.tagName.substringAfter(':')
                // Property element syntax (e.g., <Page.BottomAppBar> or <Grid.RowDefinitions>)
                if (childLocal.contains('.')) {
                    val propName = childLocal.substringAfter('.')
                    val nested = firstChildElement(childEl)
                    if (nested != null) {
                        val nestedCtrl = parseElement(nested)
                        control.setLocalProperty(propName, nestedCtrl, notifyBinding = false)
                        control.addChild(nestedCtrl)
                    }
                } else {
                    control.addChild(parseElement(childEl))
                }
            } else if (node.nodeType == Node.TEXT_NODE) {
                val txt = node.textContent?.trim().orEmpty()
                if (txt.isNotEmpty() && control.getProperty("Content") == null && control.getProperty("Text") == null) {
                    val targetProp = if (local == "TextBlock") "Text" else "Content"
                    control.setLocalProperty(targetProp, txt, notifyBinding = false)
                }
            }
        }
        return control
    }

    private fun firstChildElement(el: Element): Element? {
        val list = el.childNodes
        for (i in 0 until list.length) {
            if (list.item(i).nodeType == Node.ELEMENT_NODE) return list.item(i) as Element
        }
        return null
    }

    private fun parseBindingExpression(body: String): Pair<String, WinRtBindingMode> {
        var path = ""
        var mode = WinRtBindingMode.ONE_WAY
        for (part in body.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val eq = part.indexOf('=')
            if (eq < 0) {
                if (path.isEmpty()) path = part
            } else {
                val key = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                when {
                    key.equals("Path", ignoreCase = true) -> path = value
                    key.equals("Mode", ignoreCase = true) -> mode = when (value.lowercase()) {
                        "onetime" -> WinRtBindingMode.ONE_TIME
                        "twoway" -> WinRtBindingMode.TWO_WAY
                        else -> WinRtBindingMode.ONE_WAY
                    }
                }
            }
        }
        return path to mode
    }

    private fun parseLiteral(raw: String): Any = when {
        raw.equals("true", ignoreCase = true) -> true
        raw.equals("false", ignoreCase = true) -> false
        raw.toIntOrNull() != null -> raw.toInt()
        raw.toDoubleOrNull() != null -> raw.toDouble()
        else -> raw
    }
}
