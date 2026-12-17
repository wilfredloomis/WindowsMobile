package org.lumiax.packages

import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.binary.BinaryScanner
import org.lumiax.packages.binary.NativeBinaryAnalyzer
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.manifest.AppxManifest
import org.lumiax.packages.manifest.AppxManifestParser
import org.lumiax.packages.manifest.AppxBundleManifestParser
import org.lumiax.packages.manifest.BundlePackageInfo
import org.lumiax.packages.manifest.ManifestParsing
import org.lumiax.packages.manifest.WmAppManifestParser
import org.lumiax.packages.xml.Xml
import org.lumiax.packages.xml.attr
import java.io.ByteArrayInputStream
import java.io.InputStream

internal class Inspection(val info: WpPackageInfo, val icon: ByteArray?)

internal class XapPackageInspector(private val binaries: NativeBinaryAnalyzer) {
    fun inspect(archive: PackageArchive, fileName: String): Inspection {
        val entry = archive.named("WMAppManifest.xml")
            ?: throw PackageInspectionException(archive.missingManifestMessage("WMAppManifest.xml"))
        if (!entry.complete) throw PackageInspectionException("WMAppManifest.xml is too large to inspect.")
        val manifest = ManifestParsing.parse { WmAppManifestParser.parse(entry.data) }
        val problems = ArrayList<String>()
        val nativeBinaries = BinaryScanner.scan(archive, binaries, problems)
        val managed = nativeBinaries.filter { it.isManaged }
        val type = FrameworkResolver.fromRuntimeType(manifest.runtimeType)
            ?: if (managed.isEmpty() && nativeBinaries.isNotEmpty()) FrameworkType.NATIVE else FrameworkType.UNKNOWN
        val icon = manifest.iconPath
            ?.takeUnless { manifest.iconIsResource }
            ?.let { archive.named(it) }
            ?.takeIf { it.complete }
            ?.data
        return Inspection(
            info = WpPackageInfo(
                format = PackageFormat.XAP,
                fileName = fileName,
                identity = manifest.identity,
                framework = FrameworkRequirement(type, manifest.platformVersion),
                architecture = ArchitectureResolver.resolve(nativeBinaries, manifestHint = null),
                dependencies = PackageDependencies(
                    assemblies = archive.fileNames.filter { BinaryScanner.isManagedAssemblyName(it) },
                    referencedAssemblies = BinaryScanner.referencedAssemblies(nativeBinaries),
                ),
                capabilities = manifest.capabilities,
                screenResolutions = manifest.screenResolutions,
                entryPoint = manifest.entryPoint ?: resolveAppManifestEntryPoint(archive, manifest.hasDefaultTask),
                iconPath = manifest.iconPath,
                nativeBinaries = nativeBinaries,
                childPackages = emptyList(),
                fileCount = archive.fileCount,
                problems = problems + archive.problems,
                isWindowsPhonePackage = true,
            ),
            icon = icon,
        )
    }

    private fun resolveAppManifestEntryPoint(archive: PackageArchive, hasDefaultTask: Boolean): String? {
        if (!hasDefaultTask) return null
        val appManifest = archive.named("AppManifest.xaml")?.takeIf { it.complete } ?: return null
        return runCatching {
            val root = Xml.parse(appManifest.data).documentElement
            root.attr("EntryPointType")?.takeIf { it.isNotBlank() }
                ?: root.attr("EntryPointAssembly")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}

internal class AppxPackageInspector(private val binaries: NativeBinaryAnalyzer) {
    fun inspect(archive: PackageArchive, fileName: String): Inspection {
        val entry = archive.named("AppxManifest.xml")
            ?: throw PackageInspectionException(archive.missingManifestMessage("AppxManifest.xml"))
        if (!entry.complete) throw PackageInspectionException("AppxManifest.xml is too large to inspect.")
        val manifest = ManifestParsing.parse { AppxManifestParser.parse(entry.data) }
        val problems = ArrayList<String>()
        val nativeBinaries = BinaryScanner.scan(archive, binaries, problems)
        val info = build(manifest, nativeBinaries, archive.fileCount, problems + archive.problems)
        val icon = info.iconPath?.let { archive.named(it) }?.takeIf { it.complete }?.data
        return Inspection(info, icon)
    }

    fun build(
        manifest: AppxManifest,
        nativeBinaries: List<NativeBinaryInfo>,
        fileCount: Int,
        problems: List<String>,
    ): WpPackageInfo {
        val managed = nativeBinaries.filter { it.isManaged }
        val isAgHostSilverlight = manifest.executable?.equals("AGHost.exe", ignoreCase = true) == true
        val hasWinRtMetadataOrServers = manifest.inProcessServers.isNotEmpty() ||
            nativeBinaries.any { it.path.endsWith(".winmd", ignoreCase = true) } ||
            !manifest.entryPoint.isNullOrBlank()
        val type = FrameworkResolver.fromRuntimeType(manifest.runtimeType)
            ?: if (isAgHostSilverlight) FrameworkType.SILVERLIGHT
            else if (hasWinRtMetadataOrServers) FrameworkType.WINRT
            else if (managed.isEmpty() && nativeBinaries.isNotEmpty()) FrameworkType.NATIVE
            else FrameworkType.WINRT
        return WpPackageInfo(
            format = PackageFormat.APPX,
            fileName = "",
            identity = manifest.identity,
            framework = FrameworkRequirement(type, ArchitectureResolver.platformLabel(manifest.osMinVersion)),
            architecture = ArchitectureResolver.resolve(nativeBinaries, manifest.processorArchitecture),
            dependencies = PackageDependencies(
                frameworkPackages = (manifest.packageDependencies + manifest.frameworkDependencies).distinct(),
                assemblies = nativeBinaries.filter { it.isManaged }.map { it.path.substringAfterLast('/') },
                referencedAssemblies = BinaryScanner.referencedAssemblies(nativeBinaries),
            ),
            capabilities = manifest.capabilities,
            screenResolutions = emptyList(),
            entryPoint = manifest.entryPoint,
            iconPath = manifest.tileLogoPath ?: manifest.logoPath,
            nativeBinaries = nativeBinaries,
            childPackages = emptyList(),
            fileCount = fileCount,
            problems = problems,
            isWindowsPhonePackage = manifest.phoneProductId != null || type == FrameworkType.SILVERLIGHT,
            inProcessServers = manifest.inProcessServers,
            applications = manifest.applications,
        )
    }
}

internal class AppxBundleInspector(private val binaries: NativeBinaryAnalyzer) {
    private val appx = AppxPackageInspector(binaries)

    fun inspect(archive: PackageArchive, fileName: String): Inspection {
        val entry = archive.named("AppxMetadata/BundleManifest.xml")
            ?: throw PackageInspectionException(archive.missingManifestMessage("AppxMetadata/BundleManifest.xml"))
        if (!entry.complete) throw PackageInspectionException("BundleManifest.xml is too large to inspect.")
        val bundle = ManifestParsing.parse { AppxBundleManifestParser.parse(entry.data) }
        val problems = ArrayList<String>()
        val children = ArrayList<ChildPackageInfo>()
        val nativeBinaries = ArrayList<NativeBinaryInfo>()
        val frameworkPackages = LinkedHashSet<String>()
        val assemblies = LinkedHashSet<String>()
        val referencedAssemblies = LinkedHashSet<String>()
        var primary: Inspection? = null
        var fileCount = 0
        for (child in bundle.packages) {
            val childName = child.fileName ?: continue
            if (!childName.endsWith(".appx", ignoreCase = true)) continue
            val childEntry = archive.named(childName)
            if (childEntry == null || !childEntry.complete) {
                if (childEntry == null) problems += "Bundled package $childName is missing from the archive."
                children += toChildInfo(child, CpuArchitecture.fromManifestValue(child.architecture) ?: CpuArchitecture.UNKNOWN)
                continue
            }
            val childArchive = ZipArchiveReader.read(ByteArrayInputStream(childEntry.data))
            val inspection = try {
                appx.inspect(childArchive, childName)
            } catch (e: PackageInspectionException) {
                problems += "$childName: ${e.message}"
                null
            }
            if (inspection == null) {
                children += toChildInfo(child, CpuArchitecture.fromManifestValue(child.architecture) ?: CpuArchitecture.UNKNOWN)
                continue
            }
            val info = inspection.info
            children += toChildInfo(child, info.architecture)
            fileCount += info.fileCount
            if (primary == null || isApplication(child.type)) {
                primary = Inspection(info, inspection.icon)
            }
            if (info.isWindowsPhonePackage || primary?.info === info) {
                nativeBinaries.addAll(info.nativeBinaries)
                frameworkPackages.addAll(info.dependencies.frameworkPackages)
                assemblies.addAll(info.dependencies.assemblies)
                referencedAssemblies.addAll(info.dependencies.referencedAssemblies)
            }
        }
        val base = primary ?: throw PackageInspectionException("The bundle contains no inspectable application package.")
        val info = base.info
        return Inspection(
            info = info.copy(
                format = PackageFormat.APPXBUNDLE,
                fileName = fileName,
                identity = info.identity.copy(productId = info.identity.productId.ifEmpty { bundle.identity.productId }),
                architecture = resolveBundleArchitecture(children),
                dependencies = info.dependencies.copy(
                    frameworkPackages = frameworkPackages.toList(),
                    assemblies = assemblies.toList(),
                    referencedAssemblies = referencedAssemblies.sorted(),
                ),
                childPackages = children,
                fileCount = fileCount,
                problems = problems + archive.problems,
            ),
            icon = base.icon,
        )
    }

    private fun isApplication(type: String?): Boolean = type.equals("application", ignoreCase = true)

    private fun toChildInfo(child: BundlePackageInfo, architecture: CpuArchitecture) =
        ChildPackageInfo(child.fileName ?: "", child.type, child.version, architecture)

    private fun resolveBundleArchitecture(children: List<ChildPackageInfo>): CpuArchitecture {
        val architectures = children.filter { isApplication(it.type) }.map { it.architecture }.toSet()
        return when (architectures.size) {
            0 -> CpuArchitecture.UNKNOWN
            1 -> architectures.single()
            else -> CpuArchitecture.MIXED
        }
    }
}
