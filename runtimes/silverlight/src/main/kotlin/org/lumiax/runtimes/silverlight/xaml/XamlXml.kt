package org.lumiax.runtimes.silverlight.xaml

import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Android-safe secure XML parsing for guest XAML.
 *
 * Android's DOM parser does not implement the Apache Xerces feature names used
 * by the JVM, and throws `ParserConfigurationException`/`IllegalArgumentException`
 * when they are set. Hardening is attempted where supported and a no-op entity
 * resolver blocks external entities regardless of the underlying parser.
 */
internal object XamlXml {
    fun newSecureBuilder(): DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            tryFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            tryFeature("http://xml.org/sax/features/external-general-entities", false)
            tryFeature("http://xml.org/sax/features/external-parameter-entities", false)
            tryFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        }
        return factory.newDocumentBuilder().apply {
            setEntityResolver { _, _ -> InputSource(StringReader("")) }
        }
    }

    private fun DocumentBuilderFactory.tryFeature(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: Exception) {
            // Feature unsupported by this parser; the entity resolver still blocks XXE.
        }
    }
}
