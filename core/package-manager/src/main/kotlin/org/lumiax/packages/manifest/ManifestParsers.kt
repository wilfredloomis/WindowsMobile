package org.lumiax.packages.manifest

import org.lumiax.packages.ActivatableClassRegistration
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.AppxApplicationDeclaration
import org.lumiax.packages.AppxApplicationExtension
import org.lumiax.packages.InProcessServerRegistration
import org.lumiax.packages.PackageInspectionException
import org.lumiax.packages.ScreenResolution
import org.lumiax.packages.xml.Xml
import org.lumiax.packages.xml.attr
import org.lumiax.packages.xml.child
import org.lumiax.packages.xml.children
import org.lumiax.packages.xml.localName
import org.lumiax.packages.xml.text
import org.xml.sax.SAXException

/** Values read from a XAP's WMAppManifest.xml. */
internal data class WmAppManifest(
    val identity: AppIdentity,
    val platformVersion: String?,
    val runtimeType: String?,
    val entryPoint: String?,
    val iconPath: String?,
    val iconIsResource: Boolean,
    val capabilities: List<String>,
    val screenResolutions: List<ScreenResolution>,
    val hasDefaultTask: Boolean = false,
)

/** Values read from an APPX's AppxManifest.xml. */
internal data class AppxManifest(
    val identity: AppIdentity,
    val processorArchitecture: String?,
    val osMinVersion: String?,
    val osMaxVersionTested: String?,
    val runtimeType: String?,
    val isFramework: Boolean,
    val executable: String?,
    val entryPoint: String?,
    val logoPath: String?,
    val tileLogoPath: String?,
    val capabilities: List<String>,
    val packageDependencies: List<String>,
    val frameworkDependencies: List<String>,
    val phoneProductId: String?,
    val inProcessServers: List<InProcessServerRegistration> = emptyList(),
    val applications: List<AppxApplicationDeclaration> = emptyList(),
)

/** Values read from an APPXBUNDLE's AppxMetadata/BundleManifest.xml. */
internal data class AppxBundleManifest(
    val identity: AppIdentity,
    val packages: List<BundlePackageInfo>,
)

internal data class BundlePackageInfo(
    val type: String?,
    val version: String?,
    val architecture: String?,
    val fileName: String?,
)

/** Turns XML parser failures into [PackageInspectionException]. */
internal object ManifestParsing {
    fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: SAXException) {
        throw PackageInspectionException("The manifest is not well-formed XML: ${e.message}")
    } catch (e: java.io.IOException) {
        throw PackageInspectionException("The manifest could not be read: ${e.message}")
    }
}

internal object WmAppManifestParser {
    fun parse(bytes: ByteArray): WmAppManifest {
        val root = Xml.parse(bytes).documentElement
        val app = root.child("App") ?: throw PackageInspectionException("WMAppManifest.xml has no <App> element.")
        val icon = app.child("IconPath")
        val capabilities = app.child("Capabilities")?.children("Capability").orEmpty().mapNotNull { it.attr("Name") }
        val resolutions = app.child("ScreenResolutions")?.children("ScreenResolution").orEmpty()
            .mapNotNull { ScreenResolution.fromManifestName(it.attr("Name")) }
        return WmAppManifest(
            identity = AppIdentity(
                productId = app.attr("ProductID") ?: "",
                title = app.attr("Title") ?: "",
                publisher = app.attr("Publisher") ?: "",
                publisherId = app.attr("PublisherID"),
                version = app.attr("Version") ?: "",
                author = app.attr("Author"),
                description = app.attr("Description"),
                genre = app.attr("Genre"),
            ),
            platformVersion = app.attr("AppPlatformVersion") ?: root.attr("AppPlatformVersion"),
            runtimeType = app.attr("RuntimeType") ?: root.attr("RuntimeType"),
            entryPoint = app.child("Tasks")?.child("DefaultTask")?.attr("NavigationPage")?.takeIf { it.isNotBlank() },
            iconPath = icon?.text()?.takeIf { it.isNotEmpty() },
            iconIsResource = icon?.attr("IsResource")?.equals("true", ignoreCase = true) == true,
            capabilities = capabilities,
            screenResolutions = resolutions,
            hasDefaultTask = app.child("Tasks")?.child("DefaultTask") != null,
        )
    }
}

internal object AppxManifestParser {
    fun parse(bytes: ByteArray): AppxManifest {
        val root = Xml.parse(bytes).documentElement
        if (root.localName() != "Package") throw PackageInspectionException("AppxManifest.xml has no <Package> root element.")
        val identity = root.child("Identity")
            ?: throw PackageInspectionException("AppxManifest.xml has no <Identity> element.")
        val properties = root.child("Properties")
        val application = root.child("Applications")?.child("Application")
        val visualElements = application?.children("VisualElements")?.firstOrNull()
        val dependencies = root.child("Dependencies")
        val capabilities = root.child("Capabilities")?.children("Capability", "DeviceCapability").orEmpty()
        return AppxManifest(
            identity = AppIdentity(
                productId = root.child("PhoneIdentity")?.attr("PhoneProductId") ?: identity.attr("Name") ?: "",
                title = visualElements?.attr("DisplayName") ?: properties?.child("DisplayName")?.text()
                    ?: identity.attr("Name") ?: "",
                publisher = properties?.child("PublisherDisplayName")?.text() ?: identity.attr("Publisher") ?: "",
                publisherId = root.child("PhoneIdentity")?.attr("PhonePublisherId") ?: identity.attr("Publisher"),
                version = identity.attr("Version") ?: "",
                description = visualElements?.attr("Description") ?: properties?.child("Description")?.text(),
                genre = null,
            ),
            processorArchitecture = identity.attr("ProcessorArchitecture"),
            osMinVersion = root.child("Prerequisites")?.child("OSMinVersion")?.text()?.takeIf { it.isNotEmpty() },
            osMaxVersionTested = root.child("Prerequisites")?.child("OSMaxVersionTested")?.text()?.takeIf { it.isNotEmpty() },
            runtimeType = application?.attr("RuntimeType"),
            isFramework = properties?.child("Framework")?.text()?.equals("true", ignoreCase = true) == true,
            executable = application?.attr("Executable"),
            entryPoint = application?.attr("EntryPoint") ?: application?.attr("StartPage"),
            logoPath = properties?.child("Logo")?.text()?.takeIf { it.isNotEmpty() },
            tileLogoPath = visualElements?.attr("Square150x150Logo") ?: visualElements?.attr("Square71x71Logo"),
            capabilities = capabilities.mapNotNull { it.attr("Name") },
            packageDependencies = dependencies?.children("PackageDependency").orEmpty().mapNotNull { it.attr("Name") },
            frameworkDependencies = dependencies?.children("FrameworkDependency").orEmpty().mapNotNull { it.attr("Name") },
            phoneProductId = root.child("PhoneIdentity")?.attr("PhoneProductId"),
            inProcessServers = parseInProcessServers(root),
            applications = parseApplications(root),
        )
    }
    internal fun parseInProcessServers(root: org.w3c.dom.Element): List<InProcessServerRegistration> {
        val result = ArrayList<InProcessServerRegistration>()
        val extensions = root.child("Extensions")?.children("Extension").orEmpty()
        for (ext in extensions) {
            val category = ext.attr("Category") ?: ""
            if (!category.equals("windows.activatableClass.inProcessServer", ignoreCase = true) &&
                ext.child("InProcessServer") == null
            ) {
                continue
            }
            for (server in ext.children("InProcessServer")) {
                val dllPath = server.child("Path")?.text()?.trim().orEmpty()
                if (dllPath.isEmpty()) continue
                val classes = server.children("ActivatableClass").mapNotNull { cls ->
                    val id = cls.attr("ActivatableClassId")?.trim().orEmpty()
                    if (id.isEmpty()) null
                    else ActivatableClassRegistration(
                        activatableClassId = id,
                        threadingModel = cls.attr("ThreadingModel")?.trim()?.ifEmpty { "both" } ?: "both",
                    )
                }
                result += InProcessServerRegistration(dllPath = dllPath, activatableClasses = classes)
            }
        }
        return result
    }

    internal fun parseApplications(root: org.w3c.dom.Element): List<AppxApplicationDeclaration> {
        val apps = root.child("Applications")?.children("Application").orEmpty()
        return apps.mapIndexed { idx, app ->
            val visual = app.children("VisualElements").firstOrNull()
            val splash = visual?.children("SplashScreen")?.firstOrNull()
            val exts = app.child("Extensions")?.children("Extension").orEmpty().mapNotNull { ext ->
                val cat = ext.attr("Category")?.trim().orEmpty()
                if (cat.isEmpty()) null
                else {
                    val attrs = LinkedHashMap<String, String>()
                    val named = ext.attributes
                    for (i in 0 until named.length) {
                        val node = named.item(i)
                        attrs[node.nodeName] = node.nodeValue ?: ""
                    }
                    AppxApplicationExtension(
                        category = cat,
                        entryPoint = ext.attr("EntryPoint")?.takeIf { it.isNotBlank() },
                        executable = ext.attr("Executable")?.takeIf { it.isNotBlank() },
                        attributes = attrs,
                    )
                }
            }
            AppxApplicationDeclaration(
                id = app.attr("Id")?.takeIf { it.isNotBlank() } ?: "App$idx",
                executable = app.attr("Executable")?.takeIf { it.isNotBlank() },
                entryPoint = app.attr("EntryPoint")?.takeIf { it.isNotBlank() },
                startPage = app.attr("StartPage")?.takeIf { it.isNotBlank() },
                runtimeType = app.attr("RuntimeType")?.takeIf { it.isNotBlank() },
                displayName = visual?.attr("DisplayName")?.takeIf { it.isNotBlank() },
                description = visual?.attr("Description")?.takeIf { it.isNotBlank() },
                square150x150Logo = visual?.attr("Square150x150Logo")?.takeIf { it.isNotBlank() },
                square71x71Logo = visual?.attr("Square71x71Logo")?.takeIf { it.isNotBlank() },
                splashScreenImage = splash?.attr("Image")?.takeIf { it.isNotBlank() },
                backgroundColor = visual?.attr("BackgroundColor")?.takeIf { it.isNotBlank() },
                extensions = exts,
            )
        }
    }
}

/** Public helper for parsing complete <Applications><Application> declarations from AppxManifest.xml. */
object AppxApplicationsParser {
    fun parse(xmlBytes: ByteArray): List<AppxApplicationDeclaration> =
        ManifestParsing.parse {
            val root = Xml.parse(xmlBytes).documentElement
            AppxManifestParser.parseApplications(root)
        }
}

/** Public helper for parsing WinRT InProcessServer (DLLServer) registrations from AppxManifest.xml. */
object AppxInProcessServerParser {
    fun parse(xmlBytes: ByteArray): List<InProcessServerRegistration> =
        ManifestParsing.parse {
            val root = Xml.parse(xmlBytes).documentElement
            AppxManifestParser.parseInProcessServers(root)
        }
}

internal object AppxBundleManifestParser {
    fun parse(bytes: ByteArray): AppxBundleManifest {
        val root = Xml.parse(bytes).documentElement
        val identity = root.child("Identity")
            ?: throw PackageInspectionException("BundleManifest.xml has no <Identity> element.")
        return AppxBundleManifest(
            identity = AppIdentity(
                productId = identity.attr("Name") ?: "",
                title = identity.attr("Name") ?: "",
                publisher = identity.attr("Publisher") ?: "",
                publisherId = identity.attr("Publisher"),
                version = identity.attr("Version") ?: "",
            ),
            packages = root.child("Packages")?.children("Package").orEmpty().map {
                BundlePackageInfo(
                    type = it.attr("Type"),
                    version = it.attr("Version"),
                    architecture = it.attr("Architecture"),
                    fileName = it.attr("FileName"),
                )
            },
        )
    }
}
