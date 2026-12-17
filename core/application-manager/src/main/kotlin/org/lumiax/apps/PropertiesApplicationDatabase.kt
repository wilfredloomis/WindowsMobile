package org.lumiax.apps

import org.lumiax.vfs.VirtualFileSystem
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Properties

/**
 * Application database kept as a UTF-8 properties file inside the virtual
 * filesystem. Product IDs become hexadecimal key prefixes, so any character in
 * an ID is safe. Updates rewrite the file through a temporary file.
 */
class PropertiesApplicationDatabase(
    private val vfs: VirtualFileSystem,
    private val path: String = "registry/applications.properties",
) : ApplicationDatabase {

    override fun load(): List<InstalledApplication> {
        val properties = read()
        return properties.stringPropertyNames()
            .filter { it.startsWith(PREFIX) && it.endsWith(".$FIELD_PRODUCT_ID") }
            .sortedWith(
                compareBy<String> { key ->
                    val prefix = key.removeSuffix(FIELD_PRODUCT_ID)
                    properties.getProperty(prefix + FIELD_SEQ)?.toLongOrNull() ?: Long.MAX_VALUE
                }.thenBy { it },
            )
            .mapNotNull { key ->
                decodeKey(key.removePrefix(PREFIX).removeSuffix(".$FIELD_PRODUCT_ID"))
                    ?.let { decode(properties, it) }
            }
    }

    override fun save(application: InstalledApplication) {
        val properties = read()
        val prefix = prefixOf(application.productId)
        val existingSeq = properties.getProperty(prefix + FIELD_SEQ)?.toLongOrNull()
        val nextSeq = existingSeq ?: ((properties.stringPropertyNames()
            .filter { it.startsWith(PREFIX) && it.endsWith(".$FIELD_SEQ") }
            .mapNotNull { properties.getProperty(it)?.toLongOrNull() }
            .maxOrNull() ?: 0L) + 1L)
        properties.setProperty(prefix + FIELD_SEQ, nextSeq.toString())
        properties.setProperty(prefix + FIELD_PRODUCT_ID, application.productId)
        properties.setProperty(prefix + "title", application.title)
        properties.setProperty(prefix + "publisher", application.publisher)
        properties.setProperty(prefix + "version", application.version)
        properties.setProperty(prefix + "format", application.format)
        properties.setProperty(prefix + "framework", application.framework)
        properties.setProperty(prefix + "architecture", application.architecture)
        properties.setProperty(prefix + "installedAt", application.installedAtEpochMillis.toString())
        properties.setProperty(prefix + "packagePath", application.packagePath)
        properties.setProperty(prefix + "iconPath", application.iconPath.orEmpty())
        write(properties)
    }

    override fun delete(productId: String) {
        val properties = read()
        val prefix = prefixOf(productId)
        for (key in properties.stringPropertyNames().filter { it.startsWith(prefix) }) {
            properties.remove(key)
        }
        write(properties)
    }

    private fun read(): Properties = Properties().apply {
        if (vfs.exists(path)) {
            vfs.open(path).use { load(InputStreamReader(it, Charsets.UTF_8)) }
        }
    }

    private fun write(properties: Properties) {
        val bytes = ByteArrayOutputStream().also { out ->
            properties.store(OutputStreamWriter(out, Charsets.UTF_8), null)
        }.toByteArray()
        val parent = path.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) vfs.mkdirs(parent)
        val temporary = "$path.tmp"
        vfs.write(temporary, bytes)
        vfs.move(temporary, path)
    }

    private fun decode(properties: Properties, productId: String): InstalledApplication? {
        val prefix = prefixOf(productId)
        val title = properties.getProperty(prefix + "title") ?: return null
        return InstalledApplication(
            productId = productId,
            title = title,
            publisher = properties.getProperty(prefix + "publisher").orEmpty(),
            version = properties.getProperty(prefix + "version").orEmpty(),
            format = properties.getProperty(prefix + "format").orEmpty(),
            framework = properties.getProperty(prefix + "framework").orEmpty(),
            architecture = properties.getProperty(prefix + "architecture").orEmpty(),
            installedAtEpochMillis = properties.getProperty(prefix + "installedAt")?.toLongOrNull() ?: return null,
            packagePath = properties.getProperty(prefix + "packagePath") ?: return null,
            iconPath = properties.getProperty(prefix + "iconPath")?.takeIf { it.isNotEmpty() },
        )
    }

    private fun prefixOf(productId: String): String =
        PREFIX + productId.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it.toInt() and 0xff) } + "."

    private fun decodeKey(hex: String): String? = try {
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_8)
    } catch (e: NumberFormatException) {
        null
    }

    private companion object {
        const val PREFIX = "app."
        const val FIELD_PRODUCT_ID = "id"
        const val FIELD_SEQ = "seq"
    }
}
