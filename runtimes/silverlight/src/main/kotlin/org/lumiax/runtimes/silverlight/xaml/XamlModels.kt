package org.lumiax.runtimes.silverlight.xaml

import java.util.concurrent.atomic.AtomicInteger

data class XamlThickness(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    companion object {
        val Zero = XamlThickness()

        fun parse(raw: String?): XamlThickness {
            if (raw.isNullOrBlank()) return Zero
            val parts = raw.trim().split(',', ' ').filter { it.isNotBlank() }.map { it.toFloatOrNull() ?: 0f }
            return when (parts.size) {
                1 -> XamlThickness(parts[0], parts[0], parts[0], parts[0])
                2 -> XamlThickness(parts[0], parts[1], parts[0], parts[1])
                4 -> XamlThickness(parts[0], parts[1], parts[2], parts[3])
                else -> Zero
            }
        }
    }
}

data class XamlColor(val argb: Long) {
    companion object {
        val White = XamlColor(0xFFFFFFFFL)
        val Black = XamlColor(0xFF000000L)
        val Transparent = XamlColor(0x00000000L)
        val PhoneAccent = XamlColor(0xFF0078D7L)
        val PhoneChrome = XamlColor(0xFF1F1F1FL)
        val PhoneSubtle = XamlColor(0x99FFFFFFL)

        private val NAMED = mapOf(
            "white" to White,
            "black" to Black,
            "transparent" to Transparent,
            "red" to XamlColor(0xFFE51400L),
            "green" to XamlColor(0xFF339933L),
            "blue" to XamlColor(0xFF0078D7L),
            "yellow" to XamlColor(0xFFF0A30AL),
            "orange" to XamlColor(0xFFFA6800L),
            "cyan" to XamlColor(0xFF1BA1E2L),
            "magenta" to XamlColor(0xFFD80073L),
            "purple" to XamlColor(0xFFA200FFL),
            "teal" to XamlColor(0xFF00ABA9L),
            "lime" to XamlColor(0xFFA4C400L),
            "crimson" to XamlColor(0xFFA20025L),
            "dodgerblue" to XamlColor(0xFF1E90FFL),
            "steelblue" to XamlColor(0xFF4682B4L),
            "cornflowerblue" to XamlColor(0xFF6495EDL),
            "gray" to XamlColor(0xFF808080L),
            "grey" to XamlColor(0xFF808080L),
            "darkgray" to XamlColor(0xFF555555L),
            "lightgray" to XamlColor(0xFFD3D3D3L),
            "silver" to XamlColor(0xFFC0C0C0L),
            "whitesmoke" to XamlColor(0xFFF5F5F5L),
            "dimgray" to XamlColor(0xFF696969L),
            "navy" to XamlColor(0xFF000080L),
            "gold" to XamlColor(0xFFFFD700L),
        )

        fun parse(raw: String?): XamlColor? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.startsWith('#')) {
                val hex = trimmed.substring(1)
                return when (hex.length) {
                    8 -> hex.toLongOrNull(16)?.let { XamlColor(it and 0xFFFFFFFFL) }
                    6 -> hex.toLongOrNull(16)?.let { XamlColor(0xFF000000L or it) }
                    4 -> {
                        val v = hex.toIntOrNull(16) ?: return null
                        val a = ((v ushr 12) and 0xf) * 17
                        val r = ((v ushr 8) and 0xf) * 17
                        val g = ((v ushr 4) and 0xf) * 17
                        val b = (v and 0xf) * 17
                        XamlColor(((a.toLong() shl 24) or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()) and 0xFFFFFFFFL)
                    }
                    3 -> {
                        val v = hex.toIntOrNull(16) ?: return null
                        val r = ((v ushr 8) and 0xf) * 17
                        val g = ((v ushr 4) and 0xf) * 17
                        val b = (v and 0xf) * 17
                        XamlColor((0xFF000000L or (r.toLong() shl 16) or (g.toLong() shl 8) or b.toLong()) and 0xFFFFFFFFL)
                    }
                    else -> null
                }
            }
            return NAMED[trimmed.lowercase()]
        }
    }
}

sealed class GridTrackLength {
    data object Auto : GridTrackLength()
    data class Star(val weight: Float = 1f) : GridTrackLength()
    data class Pixels(val value: Float) : GridTrackLength()

    companion object {
        fun parse(raw: String?): GridTrackLength {
            if (raw.isNullOrBlank() || raw.equals("Auto", ignoreCase = true)) return Auto
            val t = raw.trim()
            if (t == "*") return Star(1f)
            if (t.endsWith("*")) {
                val w = t.removeSuffix("*").trim().toFloatOrNull() ?: 1f
                return Star(w.coerceAtLeast(0.01f))
            }
            val px = t.toFloatOrNull()
            return if (px != null) Pixels(px) else Star(1f)
        }
    }
}

data class AppBarAction(
    val id: Int,
    var text: String,
    val iconUri: String? = null,
    val isMenuItem: Boolean = false,
    var isEnabled: Boolean = true,
    var clickHandlerName: String? = null,
)

data class XamlStyle(
    val targetType: String? = null,
    val setters: Map<String, String> = emptyMap(),
    val controlTemplateXml: String? = null,
)

/**
 * Reusable `DataTemplate` parsed from a page/App resource dictionary.
 * [rootXml] is re-instantiated once per item with a fresh binding scope.
 */
data class XamlDataTemplate(
    val key: String? = null,
    val rootXml: String,
)

/** CLR object declared in XAML `<Application.Resources>` / `<Page.Resources>` (e.g., an `IValueConverter`). */
data class XamlClrResource(
    val clrTypeFullName: String,
)

/** One parsed `{Binding}` expression stored on a XAML node. */
data class XamlBinding(
    val path: String? = null,
    val elementName: String? = null,
    val mode: String = "OneWay",
    val stringFormat: String? = null,
    val converterKey: String? = null,
    val converterParameter: String? = null,
    val fallbackValue: String? = null,
    val targetProperty: String = "Text",
)

/**
 * Windows Phone 8.1 Silverlight resource dictionary with built-in Metro theme
 * brushes, font sizes and text styles, merged with `App.xaml` and page resources.
 */
class XamlResourceDictionary(parent: XamlResourceDictionary? = null) {
    private val parentDict: XamlResourceDictionary? = parent
    private val entries = LinkedHashMap<String, Any?>()

    operator fun get(key: String): Any? =
        entries[key]
            ?: entries.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
            ?: parentDict?.get(key)

    operator fun set(key: String, value: Any?) {
        entries[key] = value
    }

    fun contains(key: String): Boolean = get(key) != null

    fun keys(): Set<String> = entries.keys + (parentDict?.keys() ?: emptySet())

    fun localEntries(): Map<String, Any?> = LinkedHashMap(entries)

    fun mergeFrom(other: XamlResourceDictionary) {
        entries.putAll(other.entries)
    }

    companion object {
        fun createWp81ThemeDefaults(localizedStrings: Map<String, String> = emptyMap()): XamlResourceDictionary {
            val dict = XamlResourceDictionary()
            // Brushes & Colors
            dict["PhoneBackgroundBrush"] = XamlColor.Black
            dict["PhoneForegroundBrush"] = XamlColor.White
            dict["PhoneAccentBrush"] = XamlColor.PhoneAccent
            dict["PhoneChromeBrush"] = XamlColor.PhoneChrome
            dict["PhoneSubtleBrush"] = XamlColor.PhoneSubtle
            dict["PhoneContrastBackgroundBrush"] = XamlColor.White
            dict["PhoneContrastForegroundBrush"] = XamlColor.Black
            dict["PhoneBorderBrush"] = XamlColor(0xBFFFFFFFL)
            dict["PhoneTextBoxBrush"] = XamlColor(0xBFFFFFFFL)
            dict["PhoneDisabledBrush"] = XamlColor(0x66FFFFFFL)
            dict["TransparentBrush"] = XamlColor.Transparent

            // Font sizes (WP8.1 Metro scale)
            dict["PhoneFontSizeSmall"] = 14f
            dict["PhoneFontSizeNormal"] = 20f
            dict["PhoneFontSizeMedium"] = 22.6f
            dict["PhoneFontSizeMediumLarge"] = 25.3f
            dict["PhoneFontSizeLarge"] = 32f
            dict["PhoneFontSizeExtraLarge"] = 42.6f
            dict["PhoneFontSizeExtraExtraLarge"] = 56f
            dict["PhoneFontSizeHuge"] = 72f

            // Built-in TextBlock Styles
            dict["PhoneTextNormalStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "20", "Foreground" to "#FFFFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextSubtleStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "20", "Foreground" to "#99FFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextSmallStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "14", "Foreground" to "#99FFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextTitle1Style"] = XamlStyle("TextBlock", mapOf("FontSize" to "52", "Foreground" to "#FFFFFFFF", "Margin" to "12,-6,12,0"))
            dict["PhoneTextTitle2Style"] = XamlStyle("TextBlock", mapOf("FontSize" to "32", "Foreground" to "#FFFFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextTitle3Style"] = XamlStyle("TextBlock", mapOf("FontSize" to "25", "Foreground" to "#FFFFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextLargeStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "32", "Foreground" to "#FFFFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextExtraLargeStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "42", "Foreground" to "#FFFFFFFF", "Margin" to "12,0,12,0"))
            dict["PhoneTextGroupHeaderStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "25", "Foreground" to "#FF0078D7", "Margin" to "12,6,12,6"))
            dict["PhoneTextAccentStyle"] = XamlStyle("TextBlock", mapOf("FontSize" to "20", "Foreground" to "#FF0078D7", "FontWeight" to "SemiBold"))

            for ((k, v) in localizedStrings) {
                dict["LocalizedResources.$k"] = v
            }
            return dict
        }
    }
}

/** Live visual element in the Silverlight visual tree. */
class XamlNode(
    val id: Int = NEXT_ID.incrementAndGet(),
    val tag: String,
    val namespaceUri: String? = null,
    val xClass: String? = null,
    var name: String? = null,
) {
    var text: String = ""
    var header: String = ""
    var title: String = ""
    var placeholder: String = ""
    var fontSize: Float? = null
    var fontWeightBold: Boolean = false
    var foreground: XamlColor? = null
    var background: XamlColor? = null
    var borderBrush: XamlColor? = null
    var borderThickness: XamlThickness = XamlThickness.Zero
    var margin: XamlThickness = XamlThickness.Zero
    var padding: XamlThickness = XamlThickness.Zero
    var width: Float? = null
    var height: Float? = null
    var minWidth: Float? = null
    var minHeight: Float? = null
    var maxWidth: Float? = null
    var maxHeight: Float? = null
    var horizontalAlignment: String = "Stretch"
    var verticalAlignment: String = "Stretch"
    var horizontalContentAlignment: String = "Center"
    var verticalContentAlignment: String = "Center"
    var textAlignment: String = "Left"
    var textWrapping: Boolean = true
    var orientation: String = "Vertical"
    var horizontalScrollBarVisibility: String = "Disabled"
    var verticalScrollBarVisibility: String = "Auto"
    var itemsPanelOrientation: String? = null
    var visible: Boolean = true
    var isEnabled: Boolean = true
    var isHitTestVisible: Boolean = true
    var isReadOnly: Boolean = false
    var isChecked: Boolean = false
    var isOpen: Boolean = false
    var minimum: Double = 0.0
    var maximum: Double = 100.0
    var numericValue: Double = 0.0
    var isIndeterminate: Boolean = false
    var imageSource: String? = null
    var htmlContent: String? = null
    var mediaState: String = "Stopped"
    var itemTemplateXml: String? = null
    var controlTemplateXml: String? = null
    val rawBindings: MutableMap<String, String> = LinkedHashMap()
    /** Geometry parameters of Blend/Silverlight shapes (`PointCount`, `InnerRadius`, `ArrowheadAngle`, `StartAngle`, ...). */
    val shapeProps: MutableMap<String, String> = LinkedHashMap()
    var navigateUri: String? = null
    var selectedIndex: Int = if (tag in setOf("ListBox", "LongListSelector", "ListView", "GridView")) -1 else 0
    var gridRow: Int = 0
    var gridColumn: Int = 0
    var gridRowSpan: Int = 1
    var gridColumnSpan: Int = 1
    var canvasLeft: Float? = null
    var canvasTop: Float? = null
    var canvasZIndex: Int = 0
    var translateX: Float = 0f
    var translateY: Float = 0f
    var opacity: Float = 1f
    var cornerRadius: Float = 0f
    var stretch: String = "Uniform"

    // WebBrowser / WebView state
    var isScriptEnabled: Boolean = true
    var browserBase: String = ""
    var browserCanGoBack: Boolean = false
    var browserCanGoForward: Boolean = false
    var browserCommandSeq: Int = 0
    var browserPendingCommand: String? = null

    // VisualStateManager state (stateName -> targetElementName -> propertyName -> value)
    var currentVisualState: String? = null
    val visualStates: MutableMap<String, MutableMap<String, MutableMap<String, String>>> = LinkedHashMap()

    val rowDefinitions: MutableList<GridTrackLength> = ArrayList()
    val columnDefinitions: MutableList<GridTrackLength> = ArrayList()
    val children: MutableList<XamlNode> = ArrayList()
    val items: MutableList<String> = ArrayList()
    val appBarActions: MutableList<AppBarAction> = ArrayList()
    val resources: XamlResourceDictionary = XamlResourceDictionary()

    var clickHandlerName: String? = null
    var textChangedHandlerName: String? = null
    var checkedHandlerName: String? = null
    var uncheckedHandlerName: String? = null
    var valueChangedHandlerName: String? = null
    var selectionChangedHandlerName: String? = null
    var loadedHandlerName: String? = null
    var backKeyPressHandlerName: String? = null
    var navigatingHandlerName: String? = null
    var navigatedHandlerName: String? = null
    var loadCompletedHandlerName: String? = null
    var navigationFailedHandlerName: String? = null
    var scriptNotifyHandlerName: String? = null

    /**
     * When this node came from expanding a custom UserControl, the root of that expansion and the control's
     * XAML namespace/tag. Event handlers declared in the control's XAML belong to the control's code-behind
     * class, not to the page that hosts it.
     */
    var ownerRoot: XamlNode? = null
    var ownerNs: String? = null
    var ownerTag: String? = null
    var holdHandlerName: String? = null
    var keyUpHandlerName: String? = null
    var sizeChangedHandlerName: String? = null
    var manipulationStartedHandlerName: String? = null
    var manipulationDeltaHandlerName: String? = null
    var manipulationCompletedHandlerName: String? = null
    var mouseLeftButtonDownHandlerName: String? = null
    var mouseLeftButtonUpHandlerName: String? = null
    var mouseMoveHandlerName: String? = null
    var mouseEnterHandlerName: String? = null
    var mouseLeaveHandlerName: String? = null

    val programmaticDelegates: MutableMap<String, MutableList<Any>> = LinkedHashMap()
    var tagValue: Any? = null
    var dataContext: Any? = null

    /** Bindings declared on this node, keyed by target property. */
    val bindings: MutableMap<String, XamlBinding> = LinkedHashMap()
    /** Applied ItemTemplate (expanded per ItemsSource item). */
    var itemTemplate: XamlDataTemplate? = null
    /** Source collection assigned through `ItemsSource`. */
    var itemsSource: Any? = null
    /** Source collection currently rendered from (for change detection). */
    var renderedItemsSource: Any? = null
    /** True when this node was generated from a DataTemplate. */
    var isGeneratedItem: Boolean = false

    fun findByName(targetName: String): XamlNode? {
        if (name != null && name.equals(targetName, ignoreCase = false)) return this
        for (child in children) {
            val found = child.findByName(targetName)
            if (found != null) return found
        }
        return null
    }

    fun findById(targetId: Int): XamlNode? {
        if (id == targetId) return this
        for (child in children) {
            val found = child.findById(targetId)
            if (found != null) return found
        }
        return null
    }

    /** Applies a declared VisualState by name (updating Visibility/Opacity on target elements). */
    fun applyVisualState(stateName: String): Boolean {
        val targets = visualStates[stateName]
            ?: visualStates.entries.firstOrNull { it.key.equals(stateName, ignoreCase = true) }?.value
            ?: return false
        currentVisualState = stateName
        for ((targetName, props) in targets) {
            val targetNode = if (targetName.isEmpty() || targetName == name) this else findByName(targetName)
            if (targetNode != null) {
                for ((prop, rawVal) in props) {
                    val cleanProp = prop.substringAfterLast('.').removePrefix("(").removeSuffix(")")
                    when (cleanProp) {
                        "Visibility" -> targetNode.visible = !rawVal.equals("Collapsed", ignoreCase = true)
                        "Opacity" -> rawVal.toFloatOrNull()?.let { targetNode.opacity = it.coerceIn(0f, 1f) }
                        "IsEnabled" -> targetNode.isEnabled = !rawVal.equals("false", ignoreCase = true)
                        "Background" -> XamlColor.parse(rawVal)?.let { targetNode.background = it }
                        "Foreground" -> XamlColor.parse(rawVal)?.let { targetNode.foreground = it }
                    }
                }
            }
        }
        return true
    }

    fun toSnapshot(): XamlNodeSnapshot = XamlNodeSnapshot(
        id = id,
        tag = tag,
        name = name,
        text = text,
        header = header,
        title = title,
        placeholder = placeholder,
        fontSize = fontSize,
        fontWeightBold = fontWeightBold,
        foreground = foreground,
        background = background,
        borderBrush = borderBrush,
        borderThickness = borderThickness,
        margin = margin,
        padding = padding,
        width = width,
        height = height,
        minWidth = minWidth,
        minHeight = minHeight,
        maxWidth = maxWidth,
        maxHeight = maxHeight,
        horizontalAlignment = horizontalAlignment,
        verticalAlignment = verticalAlignment,
        horizontalContentAlignment = horizontalContentAlignment,
        verticalContentAlignment = verticalContentAlignment,
        textAlignment = textAlignment,
        textWrapping = textWrapping,
        orientation = orientation,
        horizontalScrollBarVisibility = horizontalScrollBarVisibility,
        verticalScrollBarVisibility = verticalScrollBarVisibility,
        itemsPanelOrientation = itemsPanelOrientation,
        visible = visible,
        isEnabled = isEnabled,
        isHitTestVisible = isHitTestVisible,
        isReadOnly = isReadOnly,
        isChecked = isChecked,
        isOpen = isOpen,
        shapeProps = shapeProps.toMap(),
        minimum = minimum,
        maximum = maximum,
        numericValue = numericValue,
        isIndeterminate = isIndeterminate,
        imageSource = imageSource,
        htmlContent = htmlContent,
        mediaState = mediaState,
        navigateUri = navigateUri,
        selectedIndex = selectedIndex,
        gridRow = gridRow,
        gridColumn = gridColumn,
        gridRowSpan = gridRowSpan,
        gridColumnSpan = gridColumnSpan,
        canvasLeft = canvasLeft,
        canvasTop = canvasTop,
        canvasZIndex = canvasZIndex,
        translateX = translateX,
        translateY = translateY,
        rowDefinitions = rowDefinitions.toList(),
        columnDefinitions = columnDefinitions.toList(),
        children = children.map { it.toSnapshot() },
        items = items.toList(),
        appBarActions = appBarActions.map { it.copy() },
        hasClickHandler = clickHandlerName != null || !programmaticDelegates["Click"].isNullOrEmpty() || !programmaticDelegates["Tap"].isNullOrEmpty() || navigateUri != null,
        itemTemplate = itemTemplate,
        bindings = bindings.toMap(),
        hasHoldHandler = holdHandlerName != null || !programmaticDelegates["Hold"].isNullOrEmpty(),
        hasKeyUpHandler = keyUpHandlerName != null || !programmaticDelegates["KeyUp"].isNullOrEmpty() || !programmaticDelegates["KeyDown"].isNullOrEmpty(),
        opacity = opacity,
        cornerRadius = cornerRadius,
        stretch = stretch,
        isScriptEnabled = isScriptEnabled,
        browserCanGoBack = browserCanGoBack,
        browserCanGoForward = browserCanGoForward,
        browserCommandSeq = browserCommandSeq,
        browserPendingCommand = browserPendingCommand,
        currentVisualState = currentVisualState,
    )

    companion object {
        private val NEXT_ID = AtomicInteger(0)
        fun nextActionId(): Int = NEXT_ID.incrementAndGet()
    }
}

/** Immutable UI snapshot rendered by Jetpack Compose. */
data class XamlNodeSnapshot(
    val id: Int,
    val tag: String,
    val name: String?,
    val text: String,
    val header: String,
    val title: String,
    val placeholder: String,
    val fontSize: Float?,
    val fontWeightBold: Boolean,
    val foreground: XamlColor?,
    val background: XamlColor?,
    val borderBrush: XamlColor?,
    val borderThickness: XamlThickness,
    val margin: XamlThickness,
    val padding: XamlThickness,
    val width: Float?,
    val height: Float?,
    val horizontalAlignment: String,
    val verticalAlignment: String,
    val textAlignment: String,
    val textWrapping: Boolean,
    val orientation: String,
    val visible: Boolean,
    val isEnabled: Boolean,
    val isReadOnly: Boolean,
    val isChecked: Boolean,
    val minimum: Double,
    val maximum: Double,
    val numericValue: Double,
    val isIndeterminate: Boolean,
    val imageSource: String?,
    val htmlContent: String?,
    val mediaState: String,
    val navigateUri: String?,
    val selectedIndex: Int,
    val gridRow: Int,
    val gridColumn: Int,
    val gridRowSpan: Int,
    val gridColumnSpan: Int,
    val canvasLeft: Float? = null,
    val canvasTop: Float? = null,
    val rowDefinitions: List<GridTrackLength>,
    val columnDefinitions: List<GridTrackLength>,
    val children: List<XamlNodeSnapshot>,
    val items: List<String>,
    val appBarActions: List<AppBarAction>,
    val hasClickHandler: Boolean,
    val itemTemplate: XamlDataTemplate? = null,
    val bindings: Map<String, XamlBinding> = emptyMap(),
    val hasHoldHandler: Boolean = false,
    val hasKeyUpHandler: Boolean = false,
    val opacity: Float = 1f,
    val cornerRadius: Float = 0f,
    val stretch: String = "Uniform",
    val minWidth: Float? = null,
    val minHeight: Float? = null,
    val maxWidth: Float? = null,
    val maxHeight: Float? = null,
    val horizontalContentAlignment: String = "Center",
    val verticalContentAlignment: String = "Center",
    val horizontalScrollBarVisibility: String = "Disabled",
    val verticalScrollBarVisibility: String = "Auto",
    val itemsPanelOrientation: String? = null,
    val isHitTestVisible: Boolean = true,
    val isOpen: Boolean = false,
    val canvasZIndex: Int = 0,
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val isScriptEnabled: Boolean = true,
    val browserCanGoBack: Boolean = false,
    val browserCanGoForward: Boolean = false,
    val browserCommandSeq: Int = 0,
    val browserPendingCommand: String? = null,
    val currentVisualState: String? = null,
    val shapeProps: Map<String, String> = emptyMap(),
)
