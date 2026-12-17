package org.lumiax.runtimes.silverlight.xaml

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import org.lumiax.runtimes.silverlight.host.BindingEngine

/**
 * Parses Windows Phone 8.0 / 8.1 Silverlight `App.xaml`, page XAML, and
 * `UserControl` XAML into a [XamlNode] visual tree and [XamlResourceDictionary].
 */
private val customExpansionStack: ThreadLocal<ArrayList<String>> = ThreadLocal.withInitial { ArrayList<String>() }

object XamlParser {
    private const val XAML_2006_NS = "http://schemas.microsoft.com/winfx/2006/xaml"

    fun parseApplicationResources(
        xaml: String,
        baseDictionary: XamlResourceDictionary = XamlResourceDictionary.createWp81ThemeDefaults(),
        resolveExternalXaml: ((String) -> String?)? = null,
    ): Pair<String?, XamlResourceDictionary> {
        val root = parseXmlRoot(xaml)
        val appClass = findXAttribute(root, "Class")
        val dict = XamlResourceDictionary(baseDictionary)
        for (child in elementChildren(root)) {
            val local = localTag(child)
            if (local.endsWith(".Resources") || local == "ResourceDictionary") {
                populateResourceDictionary(child, dict, resolveExternalXaml)
            }
        }
        return appClass to dict
    }

    /**
     * Reads `Application.ApplicationLifetimeObjects` from App.xaml: the handler method names declared
     * on the `PhoneApplicationService`, keyed by event (Launching, Activated, Deactivated, Closing).
     */
    fun parseLifetimeHandlers(xaml: String): Map<String, String> {
        val root = parseXmlRoot(xaml)
        val handlers = LinkedHashMap<String, String>()
        for (lifetime in elementChildren(root)) {
            if (!localTag(lifetime).endsWith(".ApplicationLifetimeObjects")) continue
            for (service in elementChildren(lifetime)) {
                if (localTag(service) != "PhoneApplicationService") continue
                for (event in LIFETIME_EVENTS) {
                    attrValue(service, event)?.trim()?.takeIf { it.isNotEmpty() }?.let { handlers[event] = it }
                }
            }
        }
        return handlers
    }

    private val LIFETIME_EVENTS = listOf("Launching", "Activated", "Deactivated", "Closing")

    fun parsePage(
        xaml: String,
        appResources: XamlResourceDictionary = XamlResourceDictionary.createWp81ThemeDefaults(),
        resolveExternalXaml: ((String) -> String?)? = null,
        resolveUserControlXaml: ((namespaceUri: String?, localName: String) -> String?)? = null,
        onUnsupportedElement: ((tagName: String, namespaceUri: String?) -> Unit)? = null,
        onUnsupportedProperty: ((tagName: String, propertyName: String) -> Unit)? = null,
    ): XamlNode {
        val root = parseXmlRoot(xaml)
        return buildNode(
            root,
            XamlResourceDictionary(appResources),
            resolveExternalXaml,
            resolveUserControlXaml,
            onUnsupportedElement,
            onUnsupportedProperty,
            depth = 0,
        )
    }

    private fun buildNode(
        element: Element,
        scopeResources: XamlResourceDictionary,
        resolveExternalXaml: ((String) -> String?)?,
        resolveUserControlXaml: ((String?, String) -> String?)?,
        onUnsupportedElement: ((tagName: String, namespaceUri: String?) -> Unit)?,
        onUnsupportedProperty: ((tagName: String, propertyName: String) -> Unit)?,
        depth: Int,
    ): XamlNode {
        val tag = localTag(element)
        val ns = element.namespaceURI
        val xClass = findXAttribute(element, "Class")
        val xName = findXAttribute(element, "Name") ?: attrValue(element, "Name")
        val node = XamlNode(tag = tag, namespaceUri = ns, xClass = xClass, name = xName)
        val localResources = XamlResourceDictionary(scopeResources)

        // First pass over property elements for local .Resources so StaticResource works on this node & children.
        val childElements = elementChildren(element)
        for (child in childElements) {
            val childTag = localTag(child)
            if (childTag.endsWith(".Resources")) {
                populateResourceDictionary(child, localResources, resolveExternalXaml)
            }
        }
        node.resources.mergeFrom(localResources)

        // Apply implicit Style matching TargetType first (e.g. <Style TargetType="Button"> without x:Key).
        (localResources["__implicit_style__:$tag"] as? XamlStyle)?.let { implicitStyle ->
            for ((prop, setterVal) in implicitStyle.setters) {
                applyAttribute(node, prop, setterVal, localResources, null)
            }
            if (implicitStyle.controlTemplateXml != null) {
                node.controlTemplateXml = implicitStyle.controlTemplateXml
            }
        }

        // Apply Style attribute next so explicit attributes on the element override style setters.
        attrValue(element, "Style")?.let { styleRaw ->
            val resolved = resolveMarkupValue(styleRaw, localResources)
            if (resolved is XamlStyle) {
                for ((prop, setterVal) in resolved.setters) {
                    applyAttribute(node, prop, setterVal, localResources, null)
                }
                if (resolved.controlTemplateXml != null) {
                    node.controlTemplateXml = resolved.controlTemplateXml
                }
            }
        }

        // Apply element attributes
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val attrLocal = attr.localName ?: attr.nodeName.substringAfter(':')
            val fullAttrName = attr.nodeName
            if (fullAttrName == "xmlns" || fullAttrName.startsWith("xmlns:")) continue
            if (attr.namespaceURI == XAML_2006_NS && (attrLocal == "Class" || attrLocal == "Name" || attrLocal == "Key")) continue
            if (attrLocal == "Style") continue
            val key = if (fullAttrName.contains('.')) {
                fullAttrName.substringAfter(':')
            } else {
                attrLocal
            }
            val attrVal = attr.nodeValue ?: ""
            extractBindingPath(attrVal)?.let { path -> node.rawBindings[key] = path }
            applyAttribute(node, key, attrVal, localResources, onUnsupportedProperty)
        }

        // Direct text content (e.g. <TextBlock>Hello</TextBlock> or <Button>Tap</Button>)
        val directText = directTextContent(element)
        if (directText.isNotEmpty() && node.text.isEmpty()) {
            node.text = resolveStringValue(directText, localResources)
        }

        // Second pass over child elements (property elements & visual children)
        for (child in childElements) {
            val childTag = localTag(child)
            when {
                childTag.endsWith(".Resources") -> Unit
                childTag.endsWith(".RowDefinitions") -> {
                    for (rd in elementChildren(child)) {
                        if (localTag(rd) == "RowDefinition") {
                            node.rowDefinitions += GridTrackLength.parse(attrValue(rd, "Height"))
                        }
                    }
                }
                childTag.endsWith(".ColumnDefinitions") -> {
                    for (cd in elementChildren(child)) {
                        if (localTag(cd) == "ColumnDefinition") {
                            node.columnDefinitions += GridTrackLength.parse(attrValue(cd, "Width"))
                        }
                    }
                }
                childTag.endsWith(".ApplicationBar") || childTag == "ApplicationBar" ||
                    childTag.endsWith(".BottomAppBar") || childTag == "CommandBar" -> {
                    val appBarElem = if (childTag == "ApplicationBar" || childTag == "CommandBar") child else elementChildren(child).firstOrNull()
                    if (appBarElem != null) {
                        parseApplicationBar(appBarElem, node.appBarActions)
                    }
                }
                childTag.endsWith(".ItemTemplate") || childTag.endsWith(".ContentTemplate") -> {
                    val dt = elementChildren(child).firstOrNull { localTag(it) == "DataTemplate" }
                    val templateRoot = dt?.let { elementChildren(it).firstOrNull() }
                    if (templateRoot != null) {
                        val xml = serializeElementToXml(templateRoot)
                        node.itemTemplateXml = xml
                        node.itemTemplate = XamlDataTemplate(rootXml = xml)
                    } else if (dt != null) {
                        val xml = serializeElementToXml(dt)
                        node.itemTemplateXml = xml
                        node.itemTemplate = XamlDataTemplate(rootXml = xml)
                    } else {
                        val templateRef = attrValue(child, "Template") ?: directTextContent(child)
                        if (templateRef.isNotBlank()) {
                            val resolved = resolveMarkupValue(templateRef, localResources)
                            if (resolved is XamlDataTemplate) {
                                node.itemTemplate = resolved
                                node.itemTemplateXml = resolved.rootXml
                            }
                        }
                    }
                }
                childTag.endsWith(".Inlines") -> {
                    val sb = StringBuilder(node.text)
                    collectInlineText(child, sb, localResources)
                    node.text = sb.toString()
                }
                childTag.endsWith(".Title") -> {
                    val innerText = extractHeaderOrText(child, localResources)
                    if (innerText.isNotEmpty()) node.title = innerText
                }
                childTag.endsWith(".Header") -> {
                    val innerText = extractHeaderOrText(child, localResources)
                    if (innerText.isNotEmpty()) node.header = innerText
                }
                childTag.endsWith(".Content") || childTag.endsWith(".Child") -> {
                    val innerChildren = elementChildren(child)
                    if (innerChildren.isEmpty()) {
                        val txt = directTextContent(child)
                        if (txt.isNotEmpty()) node.text = resolveStringValue(txt, localResources)
                    } else {
                        for (ic in innerChildren) {
                            node.children += buildNode(ic, localResources, resolveExternalXaml, resolveUserControlXaml, onUnsupportedElement, onUnsupportedProperty, depth + 1)
                        }
                    }
                }
                childTag.endsWith(".Items") -> {
                    for (itemElem in elementChildren(child)) {
                        val itemTag = localTag(itemElem)
                        if (itemTag == "ListBoxItem" || itemTag == "ComboBoxItem") {
                            val content = attrValue(itemElem, "Content") ?: directTextContent(itemElem)
                            if (content.isNotBlank()) node.items += resolveStringValue(content, localResources)
                            else node.children += buildNode(itemElem, localResources, resolveExternalXaml, resolveUserControlXaml, onUnsupportedElement, onUnsupportedProperty, depth + 1)
                        } else {
                            val textVal = directTextContent(itemElem)
                            if (textVal.isNotBlank()) node.items += textVal
                            else node.children += buildNode(itemElem, localResources, resolveExternalXaml, resolveUserControlXaml, onUnsupportedElement, onUnsupportedProperty, depth + 1)
                        }
                    }
                }
                childTag.contains('.') -> {
                    // Other attached/template property elements (.ItemTemplate, .Background, .RenderTransform, etc.)
                    if (childTag.endsWith(".Background") || childTag.endsWith(".Fill")) {
                        val brush = elementChildren(child).firstOrNull()
                        if (brush != null) {
                            when (localTag(brush)) {
                                "SolidColorBrush" -> {
                                    resolveColor(attrValue(brush, "Color"), localResources)?.let { node.background = it }
                                }
                                "LinearGradientBrush", "RadialGradientBrush" -> {
                                    val stops = elementChildren(brush).filter { localTag(it) == "GradientStop" }
                                        .ifEmpty {
                                            elementChildren(brush)
                                                .firstOrNull { localTag(it).endsWith(".GradientStops") }
                                                ?.let { elementChildren(it) }
                                                .orEmpty()
                                        }
                                    val firstColor = stops.firstNotNullOfOrNull { resolveColor(attrValue(it, "Color"), localResources) }
                                    if (firstColor != null) node.background = firstColor
                                }
                                "ImageBrush" -> {
                                    attrValue(brush, "ImageSource")?.takeIf { !it.trim().startsWith('{') }?.let {
                                        if (node.imageSource == null) node.imageSource = it.trim()
                                    }
                                }
                            }
                        }
                    }
                    if (childTag.endsWith(".Stroke") || childTag.endsWith(".BorderBrush")) {
                        val brush = elementChildren(child).firstOrNull()
                        if (brush != null && localTag(brush) == "SolidColorBrush") {
                            resolveColor(attrValue(brush, "Color"), localResources)?.let { node.borderBrush = it }
                        }
                    }
                    if (childTag.endsWith(".ItemTemplate") || childTag.endsWith(".ContentTemplate")) {
                        val templateElement = elementChildren(child).firstOrNull {
                            localTag(it) == "DataTemplate"
                        }
                        if (templateElement != null) {
                            val content = elementChildren(templateElement).firstOrNull()
                            node.itemTemplate = XamlDataTemplate(
                                rootXml = if (content != null) serializeElement(content) else serializeElement(templateElement),
                            )
                        } else {
                            val templateRef = attrValue(child, "Template") ?: directTextContent(child)
                            if (templateRef.isNotBlank()) {
                                val resolved = resolveMarkupValue(templateRef, localResources)
                                if (resolved is XamlDataTemplate) node.itemTemplate = resolved
                            }
                        }
                    }
                    if (childTag.endsWith(".ItemsSource")) {
                        val sourceRef = elementChildren(child).firstOrNull()?.let { directTextContent(it) }
                            ?: directTextContent(child)
                        if (sourceRef.isNotBlank()) {
                            val resolved = resolveMarkupValue(sourceRef, localResources)
                            // ItemsSource bindings are expanded when items are bound at the session level.
                            if (resolved is String && resolved.isNotBlank()) {
                                node.bindings["ItemsSource"] = XamlBinding(path = resolved, targetProperty = "ItemsSource")
                            }
                        }
                    }
                    if (childTag.endsWith(".RenderTransform")) {
                        val tf = elementChildren(child).firstOrNull()
                        if (tf != null) {
                            when (localTag(tf)) {
                                "TranslateTransform", "CompositeTransform" -> {
                                    resolveFloat(attrValue(tf, "X") ?: attrValue(tf, "TranslateX") ?: "", localResources)?.let { node.translateX = it }
                                    resolveFloat(attrValue(tf, "Y") ?: attrValue(tf, "TranslateY") ?: "", localResources)?.let { node.translateY = it }
                                }
                            }
                        }
                    }
                    if (childTag.endsWith(".ItemsPanel")) {
                        val ipt = elementChildren(child).firstOrNull { localTag(it) == "ItemsPanelTemplate" }
                        val panel = ipt?.let { elementChildren(it).firstOrNull() }
                        val orient = panel?.let { attrValue(it, "Orientation") }
                        if (!orient.isNullOrBlank()) {
                            node.itemsPanelOrientation = orient.trim()
                        }
                    }
                    if (childTag.endsWith(".Template")) {
                        val ct = elementChildren(child).firstOrNull { localTag(it) == "ControlTemplate" }
                        val ctRoot = ct?.let { elementChildren(it).firstOrNull() }
                        if (ctRoot != null) {
                            node.controlTemplateXml = serializeElementToXml(ctRoot)
                        }
                    }
                    if (childTag == "VisualStateManager.VisualStateGroups") {
                        parseVisualStateGroups(child, node)
                    }
                }
                childTag == "Run" -> {
                    val runText = attrValue(child, "Text") ?: directTextContent(child)
                    node.text += resolveStringValue(runText, localResources)
                }
                childTag == "LineBreak" -> {
                    node.text += "\n"
                }
                else -> {
                    // Check if this is a custom UserControl defined in the guest assemblies
                    // A fixed depth of 8 was too small for real pages (deeply nested app bars/templates left their
                    // UserControls unexpanded). Real cycles are cut by the expansion stack instead.
                    val expansionKey = "${child.namespaceURI}|$childTag"
                    val stack = customExpansionStack.get()
                    val customXaml = if (depth < 64 && !isStandardControl(childTag) && expansionKey !in stack) {
                        resolveUserControlXaml?.invoke(child.namespaceURI, childTag)
                    } else {
                        null
                    }
                    if (customXaml != null) {
                        stack.add(expansionKey)
                        val expanded = try {
                            buildNode(
                                parseXmlRoot(customXaml),
                                localResources,
                                resolveExternalXaml,
                                resolveUserControlXaml,
                                onUnsupportedElement,
                                onUnsupportedProperty,
                                depth + 1,
                            )
                        } finally {
                            stack.removeAt(stack.size - 1)
                        }
                        val childName = findXAttribute(child, "Name") ?: attrValue(child, "Name")
                        // The page's x:Name must stay reachable even when the control's own root is already named
                        // (e.g. "LayoutRoot"); otherwise the page's field for it is never bound.
                        val result = if (childName != null && expanded.name != null && expanded.name != childName) {
                            XamlNode(tag = childTag, namespaceUri = child.namespaceURI, name = childName).also { it.children += expanded }
                        } else {
                            if (expanded.name == null) expanded.name = childName
                            expanded
                        }
                        markOwner(result, result, child.namespaceURI, childTag)
                        for (fwdAttr in listOf(
                            "Grid.Row", "Grid.Column", "Grid.RowSpan", "Grid.ColumnSpan",
                            "Canvas.Left", "Canvas.Top", "Margin", "Width", "Height",
                            "Visibility", "Opacity", "HorizontalAlignment", "VerticalAlignment",
                            "Tap", "Click", "Hold", "DataContext",
                            "SizeChanged", "ManipulationStarted", "ManipulationDelta", "ManipulationCompleted",
                            "MouseLeftButtonDown", "MouseLeftButtonUp", "MouseMove", "MouseEnter", "MouseLeave",
                        )) {
                            attrValue(child, fwdAttr)?.let { v -> applyAttribute(result, fwdAttr, v, localResources, null) }
                        }
                        node.children += result
                    } else {
                        if (!isStandardControl(childTag) && !isAdSdkElement(childTag, child.namespaceURI) &&
                            !isHostHandledTelerikOverlay(childTag, child.namespaceURI)
                        ) {
                            onUnsupportedElement?.invoke(childTag, child.namespaceURI)
                        }
                        node.children += buildNode(child, localResources, resolveExternalXaml, resolveUserControlXaml, onUnsupportedElement, onUnsupportedProperty, depth + 1)
                    }
                }
            }
        }

        // If a Style or inline .Template supplied a ControlTemplate for a templated control with no explicit visual children
        // (or a ContentControl/Button whose content should be placed inside <ContentPresenter/>), instantiate it with {TemplateBinding}.
        val tplXml = node.controlTemplateXml
        if (tplXml != null && depth < 32 && tag !in setOf("PhoneApplicationPage", "Page", "Grid", "StackPanel", "Canvas", "ScrollViewer", "WebBrowser", "WebView")) {
            runCatching {
                val resolvedXml = substituteTemplateBindings(tplXml, node)
                val tplRoot = buildNode(
                    parseXmlRoot(resolvedXml),
                    localResources,
                    resolveExternalXaml,
                    resolveUserControlXaml,
                    onUnsupportedElement,
                    onUnsupportedProperty,
                    depth + 1,
                )
                val origChildren = node.children.toList()
                val origText = node.text
                if (injectIntoContentPresenter(tplRoot, origChildren, origText)) {
                    node.children.clear()
                    node.children += tplRoot
                } else if (origChildren.isEmpty()) {
                    node.children += tplRoot
                }
            }
        }

        // Overlay-style controls (modal windows, busy indicators) are hidden until opened/running; their
        // templates are not instantiated here, so showing the raw children would cover the whole page.
        if (node.tag in OVERLAY_TAGS && !node.isOpen) node.visible = false

        return node
    }

    private val OVERLAY_TAGS = setOf(
        "RadModalWindow", "RadWindow", "RadBusyIndicator", "BusyIndicatorAnimation",
        "RadMessageBox", "RadContextMenu", "RadPickerBox", "ProgressOverlay",
    )

    private fun parseVisualStateGroups(groupsElem: Element, hostNode: XamlNode) {
        for (group in elementChildren(groupsElem)) {
            val statesContainer = elementChildren(group).firstOrNull { localTag(it).endsWith(".States") } ?: group
            for (stateElem in elementChildren(statesContainer)) {
                if (localTag(stateElem) != "VisualState") continue
                val stateName = findXAttribute(stateElem, "Name") ?: attrValue(stateElem, "Name") ?: continue
                val stateMap = hostNode.visualStates.getOrPut(stateName) { LinkedHashMap() }
                val sb = elementChildren(stateElem).firstOrNull { localTag(it) == "Storyboard" } ?: continue
                for (anim in elementChildren(sb)) {
                    val targetName = attrValue(anim, "Storyboard.TargetName") ?: ""
                    val targetProp = attrValue(anim, "Storyboard.TargetProperty") ?: continue
                    val targetProps = stateMap.getOrPut(targetName) { LinkedHashMap() }
                    val animTag = localTag(anim)
                    if (animTag == "DoubleAnimation") {
                        attrValue(anim, "To")?.let { targetProps[targetProp] = it }
                    } else if (animTag == "ObjectAnimationUsingKeyFrames") {
                        val kf = elementChildren(anim).firstOrNull { localTag(it).endsWith("KeyFrame") }
                        kf?.let { attrValue(it, "Value") }?.let { targetProps[targetProp] = it }
                    }
                }
            }
        }
    }

    private fun substituteTemplateBindings(templateXml: String, host: XamlNode): String {
        return Regex("""\{\s*TemplateBinding\s+([A-Za-z0-9_.]+)\s*\}""").replace(templateXml) { m ->
            val prop = m.groupValues[1]
            when (prop) {
                "Background" -> host.background?.let { "#%08X".format(it.argb.toInt()) } ?: "Transparent"
                "Foreground" -> host.foreground?.let { "#%08X".format(it.argb.toInt()) } ?: "#FFFFFFFF"
                "BorderBrush" -> host.borderBrush?.let { "#%08X".format(it.argb.toInt()) } ?: "Transparent"
                "Padding" -> "${host.padding.left},${host.padding.top},${host.padding.right},${host.padding.bottom}"
                "Margin" -> "${host.margin.left},${host.margin.top},${host.margin.right},${host.margin.bottom}"
                "Content", "Text" -> host.text
                "Header" -> host.header
                "FontSize" -> (host.fontSize ?: 20f).toString()
                else -> ""
            }
        }
    }

    private fun injectIntoContentPresenter(node: XamlNode, origChildren: List<XamlNode>, origText: String): Boolean {
        if (node.tag == "ContentPresenter") {
            if (origChildren.isNotEmpty()) {
                node.children.addAll(origChildren)
            } else if (origText.isNotEmpty() && node.text.isEmpty()) {
                node.text = origText
            }
            return true
        }
        var injected = false
        for (c in node.children) {
            if (injectIntoContentPresenter(c, origChildren, origText)) injected = true
        }
        return injected
    }

    private fun markOwner(node: XamlNode, root: XamlNode, ns: String?, tag: String) {
        if (node.ownerRoot == null) {
            node.ownerRoot = root
            node.ownerNs = ns
            node.ownerTag = tag
        }
        for (c in node.children) markOwner(c, root, ns, tag)
    }

    private fun extractHeaderOrText(container: Element, dict: XamlResourceDictionary): String {
        val inner = elementChildren(container)
        if (inner.isEmpty()) return resolveStringValue(directTextContent(container), dict)
        val first = inner.first()
        val attrTxt = attrValue(first, "Text") ?: attrValue(first, "Content")
        if (!attrTxt.isNullOrBlank()) return resolveStringValue(attrTxt, dict)
        return resolveStringValue(directTextContent(first), dict)
    }

    private fun collectInlineText(parent: Element, sb: StringBuilder, dict: XamlResourceDictionary) {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val item = children.item(i)
            if (item.nodeType == Node.TEXT_NODE) {
                val trimmed = item.nodeValue?.trim() ?: ""
                if (trimmed.isNotEmpty()) sb.append(trimmed)
            } else if (item.nodeType == Node.ELEMENT_NODE) {
                val elem = item as Element
                when (localTag(elem)) {
                    "Run" -> sb.append(resolveStringValue(attrValue(elem, "Text") ?: directTextContent(elem), dict))
                    "LineBreak" -> sb.append('\n')
                    else -> collectInlineText(elem, sb, dict)
                }
            }
        }
    }

    private fun parseApplicationBar(appBar: Element, target: MutableList<AppBarAction>) {
        for (child in elementChildren(appBar)) {
            when (localTag(child)) {
                "ApplicationBarIconButton", "AppBarButton" -> {
                    target += AppBarAction(
                        id = XamlNode.nextActionId(),
                        text = attrValue(child, "Text") ?: attrValue(child, "Label") ?: "Action",
                        iconUri = attrValue(child, "IconUri") ?: attrValue(child, "Icon"),
                        isMenuItem = false,
                        isEnabled = attrValue(child, "IsEnabled")?.equals("false", ignoreCase = true) != true,
                        clickHandlerName = attrValue(child, "Click"),
                    )
                }
                "ApplicationBarMenuItem" -> {
                    target += AppBarAction(
                        id = XamlNode.nextActionId(),
                        text = attrValue(child, "Text") ?: "Menu",
                        iconUri = null,
                        isMenuItem = true,
                        isEnabled = attrValue(child, "IsEnabled")?.equals("false", ignoreCase = true) != true,
                        clickHandlerName = attrValue(child, "Click"),
                    )
                }
                "ApplicationBar.Buttons", "ApplicationBar.MenuItems",
                "CommandBar.PrimaryCommands", "CommandBar.SecondaryCommands" -> {
                    parseApplicationBar(child, target)
                }
            }
        }
    }

    private fun populateResourceDictionary(
        container: Element,
        target: XamlResourceDictionary,
        resolveExternalXaml: ((String) -> String?)?,
    ) {
        val containerTag = localTag(container)
        if (containerTag == "ResourceDictionary") {
            val source = attrValue(container, "Source")
            if (!source.isNullOrBlank() && resolveExternalXaml != null) {
                val extXaml = resolveExternalXaml(source)
                if (extXaml != null) {
                    runCatching { populateResourceDictionary(parseXmlRoot(extXaml), target, resolveExternalXaml) }
                }
            }
        }
        for (child in elementChildren(container)) {
            val tag = localTag(child)
            if (tag == "ResourceDictionary" || tag.endsWith(".MergedDictionaries")) {
                populateResourceDictionary(child, target, resolveExternalXaml)
                continue
            }
            val explicitKey = findXAttribute(child, "Key") ?: findXAttribute(child, "Name")
            val key = explicitKey ?: if (tag == "Style") {
                val tt = attrValue(child, "TargetType")?.substringAfter(':')?.trim()
                if (!tt.isNullOrBlank()) "__implicit_style__:$tt" else continue
            } else {
                continue
            }
            when (tag) {
                "SolidColorBrush" -> resolveColor(attrValue(child, "Color"), target)?.let { target[key] = it }
                "Color" -> XamlColor.parse(directTextContent(child))?.let { target[key] = it }
                "Style" -> {
                    val setters = LinkedHashMap<String, String>()
                    var controlTplXml: String? = null
                    attrValue(child, "BasedOn")?.let { baseRaw ->
                        val baseStyle = resolveMarkupValue(baseRaw, target) as? XamlStyle
                        if (baseStyle != null) {
                            setters.putAll(baseStyle.setters)
                            controlTplXml = baseStyle.controlTemplateXml
                        }
                    }
                    for (setter in elementChildren(child)) {
                        if (localTag(setter) == "Setter") {
                            val prop = attrValue(setter, "Property")
                            if (prop == "Template") {
                                val setterVal = elementChildren(setter).firstOrNull { localTag(it).endsWith(".Value") } ?: setter
                                val ct = elementChildren(setterVal).firstOrNull { localTag(it) == "ControlTemplate" }
                                val ctRoot = ct?.let { elementChildren(it).firstOrNull() }
                                if (ctRoot != null) {
                                    controlTplXml = serializeElementToXml(ctRoot)
                                }
                            } else {
                                val value = attrValue(setter, "Value") ?: directTextContent(setter)
                                if (!prop.isNullOrBlank()) setters[prop] = value
                            }
                        }
                    }
                    target[key] = XamlStyle(attrValue(child, "TargetType"), setters, controlTplXml)
                }
                "DataTemplate" -> {
                    val content = elementChildren(child).firstOrNull()
                    target[key] = XamlDataTemplate(
                        key = key,
                        rootXml = if (content != null) serializeElementToXml(content) else serializeElementToXml(child),
                    )
                }
                "Double" -> directTextContent(child).toFloatOrNull()?.let { target[key] = it }
                "Int32" -> directTextContent(child).toIntOrNull()?.let { target[key] = it }
                "Thickness" -> target[key] = XamlThickness.parse(directTextContent(child))
                "String" -> target[key] = directTextContent(child)
                else -> {
                    val nsUri = child.namespaceURI
                    if (nsUri != null && nsUri.startsWith("clr-namespace:")) {
                        val clrNs = nsUri.removePrefix("clr-namespace:").substringBefore(';').trim()
                        val fullType = if (clrNs.isNotEmpty()) "$clrNs.$tag" else tag
                        target[key] = XamlClrResource(fullType)
                    } else {
                        val txt = directTextContent(child)
                        if (txt.isNotEmpty()) target[key] = txt
                    }
                }
            }
        }
    }

    /** Phase 7: parses a `{Binding ...}` markup extension into a [XamlBinding]. */
    fun parseBinding(raw: String, targetProperty: String = "Text"): XamlBinding? {
        val parser = BindingEngine()
        val desc = parser.parse(raw) ?: return null
        return XamlBinding(
            path = desc.path,
            elementName = desc.elementName,
            mode = desc.mode,
            stringFormat = desc.stringFormat,
            converterKey = desc.converter.converterKey,
            converterParameter = desc.converter.parameter,
            fallbackValue = desc.fallbackValue,
            targetProperty = targetProperty,
        )
    }

    /** Serializes an element (including namespaces) for deferred DataTemplate expansion. */
    private fun serializeElement(element: Element): String {
        val out = StringBuilder()
        appendElement(element, out)
        return out.toString()
    }

    private fun appendElement(element: Element, out: StringBuilder) {
        out.append('<').append(element.tagName)
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            out.append(' ').append(a.nodeName).append("=\"")
                .append((a.nodeValue ?: "").replace("&", "&amp;").replace("\"", "&quot;"))
                .append('"')
        }
        val children = element.childNodes
        val hasElementChildren = (0 until children.length).any { children.item(it).nodeType == Node.ELEMENT_NODE }
        if (!hasElementChildren) {
            val text = directTextContent(element)
            if (text.isNotEmpty()) {
                out.append('>').append(text.replace("&", "&amp;").replace("<", "&lt;"))
                out.append("</").append(element.tagName).append('>')
                return
            }
            out.append("/>")
            return
        }
        out.append('>')
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == Node.ELEMENT_NODE) appendElement(child as Element, out)
            else if (child.nodeType == Node.TEXT_NODE && child.nodeValue?.isNotBlank() == true) {
                out.append(child.nodeValue!!.replace("&", "&amp;").replace("<", "&lt;"))
            }
        }
        out.append("</").append(element.tagName).append('>')
    }

    private fun applyAttribute(
        node: XamlNode,
        name: String,
        rawValue: String,
        dict: XamlResourceDictionary,
        onUnsupportedProperty: ((tagName: String, propertyName: String) -> Unit)? = null,
    ) {
        if (rawValue.trimStart().startsWith("{Binding", ignoreCase = true)) {
            val binding = parseBinding(rawValue, name)
            if (binding != null && binding.path?.startsWith("LocalizedResources.", ignoreCase = true) != true) {
                node.bindings[name] = binding
                return
            }
        }
        when (name) {
            "Text", "Content" -> node.text = resolveStringValue(rawValue, dict)
            "Header", "Hint" -> node.header = resolveStringValue(rawValue, dict)
            "Title" -> node.title = resolveStringValue(rawValue, dict)
            "PlaceholderText", "Watermark" -> node.placeholder = resolveStringValue(rawValue, dict)
            "IsActive" -> node.isIndeterminate = rawValue.trim().equals("true", ignoreCase = true)
            "FontSize" -> resolveFloat(rawValue, dict)?.let { node.fontSize = it }
            "FontWeight" -> {
                val v = resolveStringValue(rawValue, dict).lowercase()
                node.fontWeightBold = v == "bold" || v == "semibold" || v == "extrabold" || v == "black"
            }
            "Foreground" -> resolveColor(rawValue, dict)?.let { node.foreground = it }
            "Background", "Fill" -> resolveColor(rawValue, dict)?.let { node.background = it }
            "BorderBrush", "Stroke" -> resolveColor(rawValue, dict)?.let { node.borderBrush = it }
            "BorderThickness" -> node.borderThickness = resolveThickness(rawValue, dict)
            "StrokeThickness" -> resolveFloat(rawValue, dict)?.let { node.borderThickness = XamlThickness(it, it, it, it) }
            "Margin" -> node.margin = resolveThickness(rawValue, dict)
            "Padding" -> node.padding = resolveThickness(rawValue, dict)
            "Width" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.width = it }
            "Height" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.height = it }
            "HorizontalAlignment" -> node.horizontalAlignment = rawValue.trim()
            "VerticalAlignment" -> node.verticalAlignment = rawValue.trim()
            "TextAlignment" -> node.textAlignment = rawValue.trim()
            "TextWrapping" -> node.textWrapping = !rawValue.trim().equals("NoWrap", ignoreCase = true)
            "Orientation" -> { node.orientation = rawValue.trim(); if (node.tag == "BlockArrow") node.shapeProps["Orientation"] = rawValue.trim() }
            "Visibility" -> node.visible = !rawValue.trim().equals("Collapsed", ignoreCase = true)
            "Opacity" -> resolveFloat(rawValue, dict)?.let { node.opacity = it.coerceIn(0f, 1f) }
            "CornerRadius" -> {
                val firstPart = rawValue.trim().split(',', ' ').firstOrNull()?.toFloatOrNull()
                if (firstPart != null && firstPart >= 0f) node.cornerRadius = firstPart
            }
            "Stretch" -> node.stretch = rawValue.trim()
            "IsEnabled" -> node.isEnabled = !rawValue.trim().equals("false", ignoreCase = true)
            "IsReadOnly" -> node.isReadOnly = rawValue.trim().equals("true", ignoreCase = true)
            "IsChecked" -> node.isChecked = rawValue.trim().equals("true", ignoreCase = true)
            "Minimum" -> rawValue.toDoubleOrNull()?.let { node.minimum = it }
            "Maximum" -> rawValue.toDoubleOrNull()?.let { node.maximum = it }
            "Value" -> rawValue.toDoubleOrNull()?.let { node.numericValue = it }
            "IsIndeterminate" -> node.isIndeterminate = rawValue.trim().equals("true", ignoreCase = true)
            "Source" -> if (!rawValue.trim().startsWith('{')) {
                val trimmed = rawValue.trim()
                if (node.tag == "WebBrowser" || node.tag == "WebView") {
                    node.navigateUri = trimmed
                } else {
                    node.imageSource = trimmed
                }
            }
            "NavigateUri" -> node.navigateUri = rawValue.trim()
            "SelectedIndex" -> rawValue.toIntOrNull()?.let { node.selectedIndex = it }
            "ItemsSource" -> {
                val resolved = resolveMarkupValue(rawValue, dict)
                if (resolved is XamlDataTemplate) node.itemTemplate = resolved
            }
            "ItemTemplate" -> {
                val resolved = resolveMarkupValue(rawValue, dict)
                if (resolved is XamlDataTemplate) node.itemTemplate = resolved
            }
            "Grid.Row" -> rawValue.toIntOrNull()?.let { node.gridRow = it.coerceAtLeast(0) }
            "Grid.Column" -> rawValue.toIntOrNull()?.let { node.gridColumn = it.coerceAtLeast(0) }
            "Grid.RowSpan" -> rawValue.toIntOrNull()?.let { node.gridRowSpan = it.coerceAtLeast(1) }
            "Grid.ColumnSpan" -> rawValue.toIntOrNull()?.let { node.gridColumnSpan = it.coerceAtLeast(1) }
            "Canvas.Left" -> resolveFloat(rawValue, dict)?.let { node.canvasLeft = it }
            "Canvas.Top" -> resolveFloat(rawValue, dict)?.let { node.canvasTop = it }
            "Tag" -> node.tagValue = resolveStringValue(rawValue, dict)
            "Click", "Tap" -> node.clickHandlerName = rawValue.trim()
            "TextChanged", "PasswordChanged" -> node.textChangedHandlerName = rawValue.trim()
            "Checked" -> node.checkedHandlerName = rawValue.trim()
            "Unchecked" -> node.uncheckedHandlerName = rawValue.trim()
            "ValueChanged" -> node.valueChangedHandlerName = rawValue.trim()
            "SelectionChanged" -> node.selectionChangedHandlerName = rawValue.trim()
            "Loaded" -> node.loadedHandlerName = rawValue.trim()
            "BackKeyPress" -> node.backKeyPressHandlerName = rawValue.trim()
            "Hold" -> node.holdHandlerName = rawValue.trim()
            "KeyUp", "KeyDown" -> node.keyUpHandlerName = rawValue.trim()
            "SizeChanged" -> node.sizeChangedHandlerName = rawValue.trim()
            "ManipulationStarted" -> node.manipulationStartedHandlerName = rawValue.trim()
            "ManipulationDelta" -> node.manipulationDeltaHandlerName = rawValue.trim()
            "ManipulationCompleted" -> node.manipulationCompletedHandlerName = rawValue.trim()
            "MouseLeftButtonDown" -> node.mouseLeftButtonDownHandlerName = rawValue.trim()
            "MouseLeftButtonUp" -> node.mouseLeftButtonUpHandlerName = rawValue.trim()
            "MouseMove" -> node.mouseMoveHandlerName = rawValue.trim()
            "MouseEnter" -> node.mouseEnterHandlerName = rawValue.trim()
            "MouseLeave" -> node.mouseLeaveHandlerName = rawValue.trim()
            "MinWidth" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.minWidth = it }
            "MinHeight" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.minHeight = it }
            "MaxWidth" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.maxWidth = it }
            "MaxHeight" -> resolveFloat(rawValue, dict)?.takeIf { !it.isNaN() }?.let { node.maxHeight = it }
            "HorizontalContentAlignment" -> node.horizontalContentAlignment = rawValue.trim()
            "VerticalContentAlignment" -> node.verticalContentAlignment = rawValue.trim()
            "HorizontalScrollBarVisibility", "ScrollViewer.HorizontalScrollBarVisibility" -> node.horizontalScrollBarVisibility = rawValue.trim()
            "VerticalScrollBarVisibility", "ScrollViewer.VerticalScrollBarVisibility" -> node.verticalScrollBarVisibility = rawValue.trim()
            "Canvas.ZIndex" -> rawValue.toIntOrNull()?.let { node.canvasZIndex = it }
            "IsHitTestVisible" -> node.isHitTestVisible = !rawValue.trim().equals("false", ignoreCase = true)
            "IsOpen", "IsRunning", "IsBusy" -> node.isOpen = rawValue.trim().equals("true", ignoreCase = true)
            "IsScriptEnabled" -> node.isScriptEnabled = !rawValue.trim().equals("false", ignoreCase = true)
            "Base" -> node.browserBase = resolveStringValue(rawValue, dict)
            "Navigating" -> node.navigatingHandlerName = rawValue.trim()
            "Navigated" -> node.navigatedHandlerName = rawValue.trim()
            "LoadCompleted" -> node.loadCompletedHandlerName = rawValue.trim()
            "NavigationFailed" -> node.navigationFailedHandlerName = rawValue.trim()
            "ScriptNotify" -> node.scriptNotifyHandlerName = rawValue.trim()
            // Geometry parameters of Expression Blend / Silverlight shapes are kept for the host renderer.
            "StartAngle", "EndAngle", "ArcThickness", "ArcThicknessUnit", "InnerRadius", "PointCount", "Sides", "ArrowheadAngle",
            "UseLargeArc", "ArrowSize", "Corners",
            "StrokeStartLineCap", "StrokeEndLineCap", "StrokeLineJoin", "StrokeDashCap", "StrokeDashArray", "StrokeDashOffset" -> node.shapeProps[name] = rawValue.trim()
            "Name", "DataContext", "Command", "CommandParameter", "InputScope", "AcceptsReturn",
            "FontFamily", "FontStyle", "TextTrimming", "LineHeight", "CacheMode", "UseLayoutRounding",
            "SupportedOrientations", "Orientation.Portrait", "IsVisible", "SystemTray.IsVisible",
            "Ignorable", "DesignHeight", "DesignWidth", "TitleTemplate", "HeaderTemplate",
            "SelectionMode", "IsTabStop", "TabIndex", "MaxLength", "GroupName", "SmallChange",
            "LargeChange", "IsGeolocationEnabled", "IsColorFontEnabled", "ManipulationMode",
            "RenderTransformOrigin", "ScrollViewer.ManipulationMode", "TiltEffect.IsTiltEnabled",
            "Data", "Points", "X1", "Y1", "X2", "Y2",
            "RadiusX", "RadiusY", "FlowDirection", "CharacterSpacing",
            // Ad-SDK controls (GoogleAds.AdView, AdDuplex, InMobi, MobFox) are intentionally inert.
            "ClassModifier", "FieldModifier", "Subclass",
            // Blend/Telerik design-time & interaction attributes that do not affect static layout.
            "LayoutOverrides", "InteractionEffectManager.IsInteractionEnabled", "ContentTemplate",
            "Placement", "WindowOpened", "WindowClosed", "WindowSizeMode", "IsFullScreen",
            "Orientation.Landscape", "IsClosedOnBackButton", "IsClosedOnOutsideTap", "IsAnimationEnabled",
            "OpenAnimation", "CloseAnimation", "IsBackgroundDimmed", "IsModal", "DimmedOverlayBrush", "Format", "AdUnitID", "AdUnitId", "AppId", "ApplicationId", "AdUnit", "PubId", "SlotId",
            "IsAutoRefreshEnabled", "RefreshInterval", "TestMode", "IsTest", "AdLoaded", "AdFailed" -> Unit
            else -> {
                if (!name.startsWith("d:") && !name.startsWith("mc:")) {
                    onUnsupportedProperty?.invoke(node.tag, name)
                }
            }
        }
    }

    private fun resolveMarkupValue(raw: String, dict: XamlResourceDictionary): Any? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return trimmed
        val body = trimmed.substring(1, trimmed.length - 1).trim()
        return when {
            body.equals("x:Null", ignoreCase = true) -> null
            body.startsWith("StaticResource ", ignoreCase = true) -> {
                val key = body.substring("StaticResource ".length).trim()
                dict[key]
            }
            body.startsWith("ThemeResource ", ignoreCase = true) -> {
                val key = body.substring("ThemeResource ".length).trim()
                dict[key]
            }
            body.startsWith("Binding", ignoreCase = true) -> {
                val args = body.substring("Binding".length).trim()
                val pathPart = args.split(',')
                    .map { it.trim() }
                    .firstOrNull { !it.contains('=') || it.startsWith("Path=", ignoreCase = true) }
                    ?.removePrefix("Path=")
                    ?.removePrefix("path=")
                    ?.trim()
                if (pathPart.isNullOrEmpty()) return ""
                val localizedKey = if (pathPart.startsWith("LocalizedResources.", ignoreCase = true)) {
                    "LocalizedResources.${pathPart.substringAfter('.').lowercase()}"
                } else {
                    null
                }
                if (localizedKey != null) {
                    dict[localizedKey] ?: humanizeIdentifier(pathPart.substringAfterLast('.'))
                } else {
                    dict[pathPart] ?: ""
                }
            }
            else -> null
        }
    }

    private fun resolveStringValue(raw: String, dict: XamlResourceDictionary): String {
        if (raw.startsWith("{}") && raw.length >= 2) return raw.substring(2)
        val resolved = resolveMarkupValue(raw, dict)
        return when (resolved) {
            null -> ""
            is String -> resolved
            else -> resolved.toString()
        }
    }

    private fun resolveFloat(raw: String, dict: XamlResourceDictionary): Float? {
        val resolved = resolveMarkupValue(raw, dict)
        return when (resolved) {
            is Number -> resolved.toFloat()
            is String -> resolved.toFloatOrNull()
            else -> null
        }
    }

    private fun resolveThickness(raw: String, dict: XamlResourceDictionary): XamlThickness {
        val resolved = resolveMarkupValue(raw, dict)
        return when (resolved) {
            is XamlThickness -> resolved
            is String -> XamlThickness.parse(resolved)
            else -> XamlThickness.Zero
        }
    }

    private fun resolveColor(raw: String?, dict: XamlResourceDictionary): XamlColor? {
        if (raw.isNullOrBlank()) return null
        val resolved = resolveMarkupValue(raw, dict)
        return when (resolved) {
            is XamlColor -> resolved
            is String -> XamlColor.parse(resolved)
            else -> null
        }
    }

    private fun humanizeIdentifier(id: String): String =
        id.replace(Regex("([a-z])([A-Z])"), "$1 $2")

    private fun isStandardControl(tag: String): Boolean = tag in STANDARD_TAGS

    /**
     * Telerik overlay controls (`RadModalWindow`, `RadBusyIndicator`, `BusyIndicatorAnimation`, ...) have their visual
     * tree in a `Themes/Generic.xaml` template that the host does not instantiate. They are handled structurally
     * instead: hidden until `IsOpen`/`IsRunning`/`IsBusy`, and otherwise rendering their own children. They are
     * deliberately not treated as "standard" so a guest `UserControl` of the same name can still be expanded.
     */
    private fun isHostHandledTelerikOverlay(tag: String, nsUri: String?): Boolean =
        tag in OVERLAY_TAGS && nsUri.orEmpty().contains("Telerik", ignoreCase = true)

    /**
     * Third-party advertising controls. They have no on-device ad network behind them, so they are
     * parsed as zero-impact placeholders rather than reported as unsupported XAML.
     */
    private fun isAdSdkElement(tag: String, nsUri: String?): Boolean {
        val ns = nsUri.orEmpty()
        if (ns.contains("GoogleAds", ignoreCase = true) || ns.contains("AdDuplex", ignoreCase = true) ||
            ns.contains("InMobi", ignoreCase = true) || ns.contains("MobFox", ignoreCase = true) ||
            ns.contains("Microsoft.Advertising", ignoreCase = true)
        ) return true
        return tag in setOf("AdView", "AdControl", "AdRotator", "AdGroup", "BannerAd")
    }

    private val STANDARD_TAGS = setOf(
        "PhoneApplicationPage", "Page", "Frame", "UserControl", "Grid", "StackPanel", "Canvas", "Border",
        "ScrollViewer", "Viewbox", "WrapPanel", "ContentPresenter", "ContentControl",
        "TextBlock", "RichTextBlock", "Button", "HyperlinkButton", "RepeatButton", "ToggleButton",
        "CheckBox", "RadioButton", "ToggleSwitch", "TextBox", "PasswordBox", "PhoneTextBox", "ComboBox", "ListPicker", "AutoCompleteBox", "SearchBox",
        "Slider", "ProgressBar", "PerformanceProgressBar", "ProgressRing", "Image",
        // Nokia PureView settings selector: host it as a list-style control rather than reporting a missing template.
        "SettingsListPicker",
        "ListBox", "ListBoxItem", "ListView", "ListViewItem", "GridView", "GridViewItem",
        "ItemsControl", "LongListSelector", "Pivot", "PivotItem", "Panorama", "PanoramaItem",
        "Hub", "HubSection", "CommandBar", "AppBarButton", "WebBrowser", "WebView", "MediaElement",
        "Rectangle", "Ellipse", "Arc", "Path", "Line", "Polygon", "Polyline",
        "Popup", "Hyperlink", "RichTextBox", "Paragraph", "Span", "Bold", "Italic", "Underline",
        "Separator", "Thumb", "FlipView", "Flyout", "MenuFlyout", "MenuFlyoutItem", "ContentDialog",
        "ItemsPresenter", "VirtualizingStackPanel", "RelativePanel", "DatePicker", "TimePicker",
        "InkPresenter", "Map", "ViewportControl",
        // Microsoft.Expression.Shapes (Blend) shapes, drawn by the host from `shapeProps`.
        "BlockArrow", "RegularPolygon",
        // Framework scroll bars have no layout of their own here (ScrollViewer scrolls natively).
        "ScrollBar",
    )

    fun extractBindingPath(raw: String): String? {
        val t = raw.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) return null
        val body = t.substring(1, t.length - 1).trim()
        if (!body.startsWith("Binding", ignoreCase = true)) return null
        val args = body.substring("Binding".length).trim()
        if (args.isEmpty()) return "."
        val part = args.split(',')
            .map { it.trim() }
            .firstOrNull { !it.contains('=') || it.startsWith("Path=", ignoreCase = true) }
            ?.removePrefix("Path=")
            ?.removePrefix("path=")
            ?.trim()
        return part?.takeIf { it.isNotEmpty() && !it.startsWith("LocalizedResources.", ignoreCase = true) }
    }

    private fun serializeElementToXml(element: Element): String {
        val sb = StringBuilder()
        appendElementXml(element, sb, isRoot = true)
        return sb.toString()
    }

    private fun appendElementXml(element: Element, sb: StringBuilder, isRoot: Boolean) {
        val tag = localTag(element)
        sb.append('<').append(tag)
        if (isRoot) {
            sb.append(" xmlns=\"http://schemas.microsoft.com/winfx/2006/xaml/presentation\"")
            sb.append(" xmlns:x=\"http://schemas.microsoft.com/winfx/2006/xaml\"")
        }
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val name = a.nodeName
            if (name == "xmlns" || name.startsWith("xmlns:")) continue
            val local = a.localName ?: name.substringAfter(':')
            val outName = if (a.namespaceURI == XAML_2006_NS) "x:$local" else if (name.contains('.')) name.substringAfter(':') else local
            val escaped = (a.nodeValue ?: "")
                .replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
            sb.append(' ').append(outName).append("=\"").append(escaped).append('"')
        }
        val elemChildren = elementChildren(element)
        val txt = directTextContent(element)
        if (elemChildren.isEmpty() && txt.isEmpty()) {
            sb.append("/>")
        } else {
            sb.append('>')
            if (txt.isNotEmpty()) {
                sb.append(txt.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
            }
            for (c in elemChildren) appendElementXml(c, sb, isRoot = false)
            sb.append("</").append(tag).append('>')
        }
    }

    private fun parseXmlRoot(xaml: String): Element {
        val cleaned = xaml.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return XamlXml.newSecureBuilder()
            .parse(ByteArrayInputStream(cleaned.toByteArray(StandardCharsets.UTF_8)))
            .documentElement
    }

    private fun localTag(element: Element): String =
        element.localName ?: element.tagName.substringAfter(':')

    private fun findXAttribute(element: Element, localName: String): String? {
        val nsVal = element.getAttributeNS(XAML_2006_NS, localName)
        if (!nsVal.isNullOrEmpty()) return nsVal
        val prefixed = element.getAttribute("x:$localName")
        return prefixed.takeIf { it.isNotEmpty() }
    }

    private fun attrValue(element: Element, name: String): String? {
        if (element.hasAttribute(name)) return element.getAttribute(name)
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            val local = a.localName ?: a.nodeName.substringAfter(':')
            if (local == name || a.nodeName == name) return a.nodeValue
        }
        return null
    }

    private fun elementChildren(parent: Element): List<Element> {
        val list = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.ELEMENT_NODE) list += n as Element
        }
        return list
    }

    private fun directTextContent(parent: Element): String {
        val sb = StringBuilder()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val n = nodes.item(i)
            if (n.nodeType == Node.TEXT_NODE || n.nodeType == Node.CDATA_SECTION_NODE) {
                sb.append(n.nodeValue ?: "")
            }
        }
        return sb.toString().trim()
    }
}
