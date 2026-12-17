package org.lumiax.packages.xml

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory


/**
 * Minimal DOM helpers. Elements are matched by local name, so different
 * manifest namespace revisions (and prefixed elements such as `m3:VisualElements`)
 * resolve the same way.
 */
internal object Xml {
    private val SECURE_FEATURES = listOf(
        "http://apache.org/xml/features/disallow-doctype-decl" to true,
        "http://xml.org/sax/features/external-general-entities" to false,
        "http://xml.org/sax/features/external-parameter-entities" to false,
    )

    fun parse(bytes: ByteArray): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isExpandEntityReferences = false
        for ((feature, enabled) in SECURE_FEATURES) {
            try {
                factory.setFeature(feature, enabled)
            } catch (_: Exception) {
                // The Android and JDK parsers support different hardening feature sets; enable what exists.
            }
        }
        return factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> InputSource(java.io.StringReader("")) }
        }.parse(InputSource(ByteArrayInputStream(bytes)))
    }
}

internal fun Element.child(vararg names: String): Element? = children(*names).firstOrNull()

internal fun Element.children(vararg names: String): List<Element> {
    val result = ArrayList<Element>()
    val nodes = childNodes
    for (i in 0 until nodes.length) {
        val node = nodes.item(i)
        if (node is Element && node.localName() in names) result += node
    }
    return result
}

internal fun Element.attr(name: String): String? = getAttribute(name).trim().takeIf { it.isNotEmpty() }

internal fun Element.text(): String = textContent?.trim().orEmpty()

internal fun Node.localName(): String = nodeName.substringAfter(':')
