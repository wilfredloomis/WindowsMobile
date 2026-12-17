package org.lumiax.compat.lab

import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.compat.CompatibilityLab
import org.lumiax.compat.CompatibilityLabDiff
import org.lumiax.compat.CompatibilityLabReport
import org.lumiax.compat.CompatibilityRuntimeProbe
import org.lumiax.compat.LabCheckStatus
import org.lumiax.compat.LabOverall
import org.lumiax.runtime.DiagnosticCategory
import org.lumiax.emulator.cpu.arm.ArmEmulationException
import org.lumiax.packages.InProcessServerRegistration
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.manifest.AppxInProcessServerParser
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtimes.native.NativeApiSetResolver
import org.lumiax.runtimes.native.NativeDependencyService
import org.lumiax.runtimes.native.NativeModuleSource
import org.lumiax.runtimes.native.NativeProcess
import org.lumiax.runtimes.native.Win32ImportResolver
import org.lumiax.runtimes.native.pe.NativePeImage
import org.lumiax.runtimes.winrt.WinRtActivationRegistry
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.activation.WinRtComponentActivator
import org.lumiax.runtimes.winrt.metadata.WinMdCatalog
import org.lumiax.runtimes.winrt.metadata.WinMdMetadata
import org.lumiax.runtimes.winrt.metadata.WinMdReader
import org.lumiax.vfs.VirtualFileSystem

enum class DependencyNodeKind {
    MANAGED_ASSEMBLY,
    WINMD_METADATA,
    NATIVE_ARM_DLL,
    HOST_API_SET,
    FRAMEWORK_ASSEMBLY,
    MISSING,
}

enum class DependencyEdgeKind {
    MANAGED_REF,
    PINVOKE,
    WINMD_ACTIVATION,
    NATIVE_IMPORT,
    NATIVE_DELAY_IMPORT,
}

data class DependencyNode(
    val id: String,
    val kind: DependencyNodeKind,
    val canonicalTarget: String? = null,
)

data class DependencyEdge(
    val from: String,
    val to: String,
    val kind: DependencyEdgeKind,
)

data class UnifiedDependencyGraph(
    val nodes: Map<String, DependencyNode>,
    val edges: List<DependencyEdge>,
    val topologicalOrder: List<String>,
    val missingNodes: List<String>,
    val apiSetMappings: Map<String, String>,
    val cycles: List<List<String>>,
)

data class WinMdModuleAnalysis(
    val path: String,
    val moduleName: String,
    val assemblyName: String,
    val runtimeClasses: List<String>,
    val interfaces: List<String>,
    val delegates: List<String>,
    val structs: List<String>,
    val enums: List<String>,
    val referencedAssemblies: List<String>,
)

data class NativeModuleAnalysis(
    val path: String,
    val fileName: String,
    val machine: Int,
    val isDll: Boolean,
    val normalImportCount: Int,
    val delayImportCount: Int,
    val exportCount: Int,
    val forwardedExportCount: Int,
    val hasDllGetActivationFactory: Boolean,
    val hasTlsCallbacks: Boolean,
)

data class MissingNativeExport(
    val importer: String,
    val targetModule: String,
    val canonicalModule: String,
    val symbolName: String?,
    val ordinal: Int?,
    val isDelayLoad: Boolean,
    val reason: String,
) {
    val label: String get() = "$canonicalModule!${symbolName ?: "#$ordinal"}"
}

data class MissingRuntimeClass(
    val className: String,
    val referencedBy: String,
    val reason: String,
)

enum class NativeActivationFailureStage {
    MISSING_DLL,
    LOAD_FAILED,
    MISSING_FACTORY_EXPORT,
    FACTORY_FAILED,
    ACTIVATION_FAILED,
    CPU_EMULATION_ERROR,
}

data class NativeActivationFailure(
    val className: String,
    val serverDll: String,
    val stage: NativeActivationFailureStage,
    val hresult: Int,
    val detail: String,
) {
    val hexHResult: String get() = "0x" + hresult.toUInt().toString(16).uppercase().padStart(8, '0')
}

data class DeepCompatibilityReport(
    val baseReport: CompatibilityLabReport,
    val dependencyGraph: UnifiedDependencyGraph,
    val managedAssemblies: List<ManagedAssemblyAnalysis>,
    val winMdModules: List<WinMdModuleAnalysis>,
    val nativeModules: List<NativeModuleAnalysis>,
    val inProcessServers: List<InProcessServerRegistration>,
    val missingExports: List<MissingNativeExport>,
    val missingRuntimeClasses: List<MissingRuntimeClass>,
    val armInstructionScans: List<ArmInstructionScanReport>,
    val activationFailures: List<NativeActivationFailure>,
    val activatedNativeClasses: List<String>,
) {
    val totalUnsupportedArmInstructions: Int
        get() = armInstructionScans.sumOf { it.unsupportedCount }

    fun format(): String = buildString {
        appendLine(baseReport.format())
        appendLine()
        appendLine("=== Deep Compatibility Analysis ===")
        appendLine("Managed Assemblies:     ${managedAssemblies.size}")
        appendLine("WinMD Modules:          ${winMdModules.size}")
        appendLine("Native ARM Modules:     ${nativeModules.size}")
        appendLine("InProcessServer DLLs:   ${inProcessServers.size}")
        appendLine("Dependency Graph Nodes: ${dependencyGraph.nodes.size} (${dependencyGraph.missingNodes.size} missing)")
        appendLine("Missing Native Exports: ${missingExports.size}")
        appendLine("Missing Runtime Classes:${missingRuntimeClasses.size}")
        appendLine("Unsupported ARM Ops:    $totalUnsupportedArmInstructions")
        appendLine("Native Activations:     ${activatedNativeClasses.size} succeeded, ${activationFailures.size} failed")

        if (dependencyGraph.missingNodes.isNotEmpty()) {
            appendLine()
            appendLine("Missing Transitive Dependencies:")
            for (m in dependencyGraph.missingNodes) appendLine("- $m")
        }
        if (missingExports.isNotEmpty()) {
            appendLine()
            appendLine("Missing Native Exports:")
            for (e in missingExports) {
                val kind = if (e.isDelayLoad) " [delay-load]" else ""
                appendLine("- ${e.importer} -> ${e.label}$kind (${e.reason})")
            }
        }
        if (missingRuntimeClasses.isNotEmpty()) {
            appendLine()
            appendLine("Missing WinRT Runtime Classes:")
            for (c in missingRuntimeClasses) {
                appendLine("- ${c.className} (ref: ${c.referencedBy}; ${c.reason})")
            }
        }
        val badScans = armInstructionScans.filter { it.hasUnsupportedInstructions }
        if (badScans.isNotEmpty()) {
            appendLine()
            appendLine("Unsupported ARM CPU Instructions:")
            for (scan in badScans) {
                appendLine("- ${scan.moduleName}: ${scan.unsupportedCount}/${scan.totalInstructionsScanned} unsupported")
                for (ins in scan.unsupportedInstructions.take(10)) {
                    appendLine("    ${ins.sectionName}@${ins.hexRva} [${ins.isaMode}] ${ins.hexEncoding}: ${ins.category}")
                }
            }
        }
        if (activationFailures.isNotEmpty()) {
            appendLine()
            appendLine("Native Component Activation Failures:")
            for (f in activationFailures) {
                appendLine("- ${f.className} (${f.serverDll}) [${f.stage}] HR=${f.hexHResult}: ${f.detail}")
            }
        }
    }.trimEnd()

    fun toJson(): String {
        fun esc(s: String): String = buildString(s.length + 8) {
            append('"')
            for (ch in s) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 32) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
                }
            }
            append('"')
        }
        return buildString {
            append("{")
            append("\"baseReport\":").append(baseReport.toJson()).append(",")
            append("\"summary\":{")
            append("\"managedAssemblies\":").append(managedAssemblies.size).append(",")
            append("\"winMdModules\":").append(winMdModules.size).append(",")
            append("\"nativeModules\":").append(nativeModules.size).append(",")
            append("\"dependencyNodes\":").append(dependencyGraph.nodes.size).append(",")
            append("\"missingDependencies\":").append(dependencyGraph.missingNodes.size).append(",")
            append("\"missingExports\":").append(missingExports.size).append(",")
            append("\"missingRuntimeClasses\":").append(missingRuntimeClasses.size).append(",")
            append("\"unsupportedArmInstructions\":").append(totalUnsupportedArmInstructions).append(",")
            append("\"activatedNativeClasses\":").append(activatedNativeClasses.size).append(",")
            append("\"activationFailures\":").append(activationFailures.size)
            append("},")
            append("\"missingDependencies\":[").append(dependencyGraph.missingNodes.joinToString(",") { esc(it) }).append("],")
            append("\"missingExports\":[").append(
                missingExports.joinToString(",") { e ->
                    "{\"importer\":${esc(e.importer)},\"symbol\":${esc(e.label)},\"delayLoad\":${e.isDelayLoad},\"reason\":${esc(e.reason)}}"
                },
            ).append("],")
            append("\"missingRuntimeClasses\":[").append(
                missingRuntimeClasses.joinToString(",") { c ->
                    "{\"className\":${esc(c.className)},\"referencedBy\":${esc(c.referencedBy)},\"reason\":${esc(c.reason)}}"
                },
            ).append("],")
            append("\"unsupportedArmInstructions\":[").append(
                armInstructionScans.flatMap { scan ->
                    scan.unsupportedInstructions.map { ins ->
                        "{\"module\":${esc(scan.moduleName)},\"section\":${esc(ins.sectionName)},\"rva\":${esc(ins.hexRva)},\"isa\":${esc(ins.isaMode.name)},\"encoding\":${esc(ins.hexEncoding)},\"category\":${esc(ins.category)}}"
                    }
                }.joinToString(","),
            ).append("],")
            append("\"activationFailures\":[").append(
                activationFailures.joinToString(",") { f ->
                    "{\"className\":${esc(f.className)},\"serverDll\":${esc(f.serverDll)},\"stage\":${esc(f.stage.name)},\"hresult\":${esc(f.hexHResult)},\"detail\":${esc(f.detail)}}"
                },
            ).append("]")
            append("}")
        }
    }
}

data class DeepCompatibilityDiff(
    val baseDiff: CompatibilityLabDiff,
    val resolvedMissingExports: List<String>,
    val newlyMissingExports: List<String>,
    val resolvedRuntimeClasses: List<String>,
    val newlyMissingRuntimeClasses: List<String>,
    val resolvedActivationFailures: List<String>,
    val newlyFailingActivations: List<String>,
    val unsupportedArmInstructionDelta: Int,
) {
    val improved: Boolean
        get() = !regressed && (
            baseDiff.improved ||
                resolvedMissingExports.isNotEmpty() ||
                resolvedRuntimeClasses.isNotEmpty() ||
                resolvedActivationFailures.isNotEmpty() ||
                unsupportedArmInstructionDelta < 0
            )

    val regressed: Boolean
        get() = baseDiff.regressed ||
            newlyMissingExports.isNotEmpty() ||
            newlyMissingRuntimeClasses.isNotEmpty() ||
            newlyFailingActivations.isNotEmpty() ||
            unsupportedArmInstructionDelta > 0
}

/**
 * Phase 6 Compatibility Lab engine: performs deep static and isolated runtime
 * analysis across managed assemblies, WinMD metadata, native ARM PE DLLs,
 * transitive dependency graphs, missing exports/runtime classes, unsupported
 * ARMv7/Thumb-2 CPU instructions, and native WinRT component activation.
 */
class DeepCompatibilityLab(
    private val lumiaXVersion: String = "0.6.5-dev fix18",
    private val baseLab: CompatibilityLab = CompatibilityLab(lumiaXVersion = lumiaXVersion),
) {
    /** Convenience overload reading package files from a [VirtualFileSystem] directory. */
    fun analyzeFromVfs(
        packageInfo: WpPackageInfo,
        vfs: VirtualFileSystem,
        rootDir: String,
        probe: CompatibilityRuntimeProbe? = null,
    ): DeepCompatibilityReport {
        val files = LinkedHashMap<String, ByteArray>()
        fun walk(dir: String) {
            for (entry in vfs.list(dir)) {
                val full = if (dir.endsWith("/")) "$dir$entry" else "$dir/$entry"
                if (vfs.isDirectory(full)) {
                    walk(full)
                } else {
                    val rel = full.removePrefix(rootDir).removePrefix("/")
                    runCatching { vfs.read(full) }.getOrNull()?.let { files[rel] = it }
                }
            }
        }
        if (vfs.exists(rootDir)) walk(rootDir)
        return analyze(packageInfo, files, probe)
    }

    /** Full Phase 6 deep compatibility analysis on an extracted package file table. */
    fun analyze(
        packageInfo: WpPackageInfo,
        packageFiles: Map<String, ByteArray>,
        probe: CompatibilityRuntimeProbe? = null,
    ): DeepCompatibilityReport {
        val baseReport = baseLab.evaluate(packageInfo, probe)

        // 1. Collect InProcessServer declarations from packageInfo + AppxManifest.xml
        val serversByDll = LinkedHashMap<String, InProcessServerRegistration>()
        for (srv in packageInfo.inProcessServers) {
            serversByDll[normalizeName(srv.dllPath)] = srv
        }
        val manifestEntry = packageFiles.entries.firstOrNull { (k, _) ->
            k.substringAfterLast('/').substringAfterLast('\\').equals("AppxManifest.xml", ignoreCase = true)
        }
        if (manifestEntry != null) {
            val parsed = runCatching { AppxInProcessServerParser.parse(manifestEntry.value) }.getOrDefault(emptyList())
            for (srv in parsed) {
                serversByDll.putIfAbsent(normalizeName(srv.dllPath), srv)
            }
        }
        val inProcessServers = serversByDll.values.toList()

        // 2. Analyze WinMD, managed assemblies, and native ARM PE images
        val winMdCatalog = WinMdCatalog()
        val winMdModules = ArrayList<WinMdModuleAnalysis>()
        val managedAssemblies = ArrayList<ManagedAssemblyAnalysis>()
        val nativeImagesByKey = LinkedHashMap<String, Pair<String, NativePeImage>>()
        val nativeModules = ArrayList<NativeModuleAnalysis>()
        val armInstructionScans = ArrayList<ArmInstructionScanReport>()
        val rawFilesByLowerName = LinkedHashMap<String, ByteArray>()

        for ((path, bytes) in packageFiles) {
            val fileName = path.substringAfterLast('/').substringAfterLast('\\')
            rawFilesByLowerName[fileName.lowercase()] = bytes
            rawFilesByLowerName[path.replace('\\', '/').lowercase()] = bytes

            if (fileName.endsWith(".winmd", ignoreCase = true)) {
                val md: WinMdMetadata? = runCatching { winMdCatalog.addWinMd(bytes) }.getOrNull()
                if (md != null) {
                    winMdModules += WinMdModuleAnalysis(
                        path = path,
                        moduleName = md.moduleName,
                        assemblyName = md.assemblyName,
                        runtimeClasses = md.runtimeClasses().map { it.fullName },
                        interfaces = md.interfaces().map { it.fullName },
                        delegates = md.delegates().map { it.fullName },
                        structs = md.structs().map { it.fullName },
                        enums = md.enums().map { it.fullName },
                        referencedAssemblies = md.referencedAssemblies,
                    )
                }
                continue
            }

            if (fileName.endsWith(".dll", ignoreCase = true) || fileName.endsWith(".exe", ignoreCase = true)) {
                val managed = runCatching { ManagedCliInspector.inspect(path, bytes) }.getOrNull()
                if (managed != null) {
                    managedAssemblies += managed
                    continue
                }
                val nativeImg = runCatching { NativePeImage.parse(bytes) }.getOrNull()
                if (nativeImg != null && !nativeImg.hasClrHeader && nativeImg.isArm) {
                    val key = normalizeName(fileName)
                    nativeImagesByKey[key] = path to nativeImg
                    nativeModules += NativeModuleAnalysis(
                        path = path,
                        fileName = fileName,
                        machine = nativeImg.machine,
                        isDll = nativeImg.isDll,
                        normalImportCount = nativeImg.imports.size,
                        delayImportCount = nativeImg.delayImports.size,
                        exportCount = nativeImg.exports.size,
                        forwardedExportCount = nativeImg.exports.count { it.forwarder != null },
                        hasDllGetActivationFactory = nativeImg.exports.any {
                            it.name.equals("DllGetActivationFactory", ignoreCase = true)
                        },
                        hasTlsCallbacks = !nativeImg.tlsDirectory?.callbackRvas.isNullOrEmpty(),
                    )
                    armInstructionScans += ArmInstructionScanner.scanImage(path, nativeImg)
                }
            }
        }

        // 3. Build unified transitive dependency graph
        val dependencyGraph = buildUnifiedDependencyGraph(
            managedAssemblies = managedAssemblies,
            winMdModules = winMdModules,
            nativeImagesByKey = nativeImagesByKey,
            inProcessServers = inProcessServers,
            rawFilesByLowerName = rawFilesByLowerName,
        )

        // 4. Identify missing native exports (native PE imports + managed P/Invoke)
        val missingExports = detectMissingExports(
            managedAssemblies = managedAssemblies,
            nativeImagesByKey = nativeImagesByKey,
        )

        // 5. Identify missing WinRT runtime classes
        val virtualOs = DefaultLumiaVirtualOs()
        val managedWinRtRegistry = WinRtActivationRegistry(virtualOs)
        val missingRuntimeClasses = detectMissingRuntimeClasses(
            managedAssemblies = managedAssemblies,
            winMdCatalog = winMdCatalog,
            inProcessServers = inProcessServers,
            nativeImagesByKey = nativeImagesByKey,
            managedWinRtRegistry = managedWinRtRegistry,
        )

        // 6. Probe native component activation for all AppxManifest InProcessServer classes
        val (activatedClasses, activationFailures) = probeNativeActivations(
            inProcessServers = inProcessServers,
            nativeImagesByKey = nativeImagesByKey,
            rawFilesByLowerName = rawFilesByLowerName,
            winMdCatalog = winMdCatalog,
        )

        // Separate native dependency resolution, native module loading, and native instruction
        // execution honestly: static dependency inspection must NEVER be reported as native
        // execution PASS when zero native modules were actually loaded/executed or when the
        // instruction scanner found unsupported ARM/NEON opcodes.
        val totalUnsupportedArm = armInstructionScans.sumOf { it.unsupportedCount }
        val depsResolved = missingExports.isEmpty() &&
            missingRuntimeClasses.isEmpty() &&
            dependencyGraph.missingNodes.isEmpty() &&
            baseReport.diagnostics.none { it.category == DiagnosticCategory.MISSING_NATIVE_DEPENDENCY }

        val nativeDepStatus = when {
            nativeModules.isEmpty() && depsResolved -> baseReport.nativeDependencies
            !depsResolved -> LabCheckStatus.FAIL
            else -> LabCheckStatus.PASS
        }
        val nativeLoadStatus = when {
            nativeModules.isEmpty() -> baseReport.nativeModuleLoading
            activationFailures.isNotEmpty() -> if (activatedClasses.isNotEmpty()) LabCheckStatus.PARTIAL else LabCheckStatus.FAIL
            activatedClasses.isNotEmpty() -> LabCheckStatus.PASS
            else -> LabCheckStatus.SKIPPED // Native modules present in package, but not loaded/activated.
        }
        val nativeExecStatus = when {
            nativeModules.isEmpty() -> baseReport.nativeInstructionExecution
            activationFailures.isNotEmpty() -> LabCheckStatus.FAIL
            activatedClasses.isEmpty() -> if (totalUnsupportedArm > 0) LabCheckStatus.WARNING else LabCheckStatus.SKIPPED
            totalUnsupportedArm > 0 -> LabCheckStatus.PARTIAL
            else -> LabCheckStatus.PASS
        }

        val gradedBase = if (nativeModules.isNotEmpty()) {
            val allChecks = listOf(
                baseReport.packageAnalysis, baseReport.assemblyLoading, baseReport.cilExecution,
                baseReport.bclCompatibility, baseReport.xamlParsing, baseReport.xamlRendering,
                baseReport.controlFunctionality, baseReport.networking,
                nativeDepStatus, nativeLoadStatus, nativeExecStatus,
                baseReport.completeApplicationWorkflow,
            )
            val newOverall = when {
                baseReport.crashed || LabCheckStatus.FAIL in allChecks -> LabOverall.FAILED
                baseReport.overall == LabOverall.NOT_PROBED -> LabOverall.NOT_PROBED
                allChecks.any { it == LabCheckStatus.PARTIAL || it == LabCheckStatus.WARNING } -> LabOverall.PARTIAL
                nativeLoadStatus != LabCheckStatus.PASS || nativeExecStatus != LabCheckStatus.PASS -> LabOverall.PARTIAL
                else -> LabOverall.PASSED_PROBE
            }
            baseReport.copy(
                nativeDependencies = nativeDepStatus,
                nativeModuleLoading = nativeLoadStatus,
                nativeInstructionExecution = nativeExecStatus,
                overall = newOverall,
            )
        } else baseReport

        return DeepCompatibilityReport(
            baseReport = gradedBase,
            dependencyGraph = dependencyGraph,
            managedAssemblies = managedAssemblies,
            winMdModules = winMdModules,
            nativeModules = nativeModules,
            inProcessServers = inProcessServers,
            missingExports = missingExports,
            missingRuntimeClasses = missingRuntimeClasses,
            armInstructionScans = armInstructionScans,
            activationFailures = activationFailures,
            activatedNativeClasses = activatedClasses,
        )
    }

    private fun buildUnifiedDependencyGraph(
        managedAssemblies: List<ManagedAssemblyAnalysis>,
        winMdModules: List<WinMdModuleAnalysis>,
        nativeImagesByKey: Map<String, Pair<String, NativePeImage>>,
        inProcessServers: List<InProcessServerRegistration>,
        rawFilesByLowerName: Map<String, ByteArray>,
    ): UnifiedDependencyGraph {
        val nodes = LinkedHashMap<String, DependencyNode>()
        val edges = ArrayList<DependencyEdge>()
        val missing = LinkedHashSet<String>()
        val apiSetMappings = LinkedHashMap<String, String>()

        val bundledManagedNames = managedAssemblies.map { it.assemblyName.lowercase() }.toSet()
        val bundledWinMdNames = winMdModules.map { it.assemblyName.lowercase() }.toSet()

        for (asm in managedAssemblies) {
            val id = asm.assemblyName
            nodes[id] = DependencyNode(id, DependencyNodeKind.MANAGED_ASSEMBLY)
        }
        for (wmd in winMdModules) {
            val id = wmd.assemblyName
            nodes[id] = DependencyNode(id, DependencyNodeKind.WINMD_METADATA)
        }
        for ((key, pair) in nativeImagesByKey) {
            nodes[key] = DependencyNode(key, DependencyNodeKind.NATIVE_ARM_DLL)
        }

        // Managed -> Managed / WinMD / Framework / Missing edges
        for (asm in managedAssemblies) {
            for (ref in asm.assemblyReferences) {
                val lower = ref.lowercase()
                val targetId = when {
                    lower in bundledManagedNames -> managedAssemblies.first { it.assemblyName.equals(ref, ignoreCase = true) }.assemblyName
                    lower in bundledWinMdNames -> winMdModules.first { it.assemblyName.equals(ref, ignoreCase = true) }.assemblyName
                    isKnownFrameworkAssembly(ref) -> {
                        nodes.putIfAbsent(ref, DependencyNode(ref, DependencyNodeKind.FRAMEWORK_ASSEMBLY))
                        ref
                    }
                    else -> {
                        nodes.putIfAbsent(ref, DependencyNode(ref, DependencyNodeKind.MISSING))
                        missing += ref
                        ref
                    }
                }
                edges += DependencyEdge(asm.assemblyName, targetId, DependencyEdgeKind.MANAGED_REF)
            }
            // Managed -> P/Invoke native DLL edges
            for (pi in asm.pinvokeImports) {
                val targetKey = resolveNativeNode(pi.moduleName, nativeImagesByKey, nodes, missing, apiSetMappings)
                edges += DependencyEdge(asm.assemblyName, targetKey, DependencyEdgeKind.PINVOKE)
            }
        }

        // WinMD -> referenced assemblies
        for (wmd in winMdModules) {
            for (ref in wmd.referencedAssemblies) {
                val lower = ref.lowercase()
                val targetId = when {
                    lower in bundledWinMdNames -> winMdModules.first { it.assemblyName.equals(ref, ignoreCase = true) }.assemblyName
                    lower in bundledManagedNames -> managedAssemblies.first { it.assemblyName.equals(ref, ignoreCase = true) }.assemblyName
                    isKnownFrameworkAssembly(ref) -> {
                        nodes.putIfAbsent(ref, DependencyNode(ref, DependencyNodeKind.FRAMEWORK_ASSEMBLY))
                        ref
                    }
                    else -> {
                        nodes.putIfAbsent(ref, DependencyNode(ref, DependencyNodeKind.MISSING))
                        missing += ref
                        ref
                    }
                }
                edges += DependencyEdge(wmd.assemblyName, targetId, DependencyEdgeKind.MANAGED_REF)
            }
        }

        // InProcessServer activation edges (WinMD/ActivatableClass -> Native DLL)
        for (srv in inProcessServers) {
            val targetKey = resolveNativeNode(srv.dllPath, nativeImagesByKey, nodes, missing, apiSetMappings)
            for (cls in srv.activatableClasses) {
                val classNodeId = "winrt:${cls.activatableClassId}"
                nodes.putIfAbsent(classNodeId, DependencyNode(classNodeId, DependencyNodeKind.WINMD_METADATA))
                edges += DependencyEdge(classNodeId, targetKey, DependencyEdgeKind.WINMD_ACTIVATION)
            }
        }

        // Native ARM DLL transitive imports via NativeDependencyService
        val probeProcess = NativeProcess()
        val depService = NativeDependencyService(
            process = probeProcess,
            moduleSource = NativeModuleSource { modName ->
                val clean = modName.substringAfterLast('/').substringAfterLast('\\').lowercase()
                rawFilesByLowerName[clean] ?: rawFilesByLowerName["$clean.dll"]
            },
        )
        for ((key, pair) in nativeImagesByKey) {
            val (_, img) = pair
            val nativeGraph = depService.buildDependencyGraph(key, img.bytes)
            apiSetMappings.putAll(nativeGraph.apiSetMappings)
            for (m in nativeGraph.missingDependencies) {
                val mKey = normalizeName(m)
                nodes.putIfAbsent(mKey, DependencyNode(mKey, DependencyNodeKind.MISSING))
                missing += mKey
            }
            for (imp in img.imports) {
                val targetKey = resolveNativeNode(imp.module, nativeImagesByKey, nodes, missing, apiSetMappings)
                edges += DependencyEdge(key, targetKey, DependencyEdgeKind.NATIVE_IMPORT)
            }
            for (dimp in img.delayImports) {
                val targetKey = resolveNativeNode(dimp.module, nativeImagesByKey, nodes, missing, apiSetMappings)
                edges += DependencyEdge(key, targetKey, DependencyEdgeKind.NATIVE_DELAY_IMPORT)
            }
        }

        val uniqueEdges = edges.distinct()
        val (topoOrder, cycles) = computeTopologicalOrderAndCycles(nodes.keys, uniqueEdges)

        return UnifiedDependencyGraph(
            nodes = nodes,
            edges = uniqueEdges,
            topologicalOrder = topoOrder,
            missingNodes = missing.toList(),
            apiSetMappings = apiSetMappings,
            cycles = cycles,
        )
    }

    private fun resolveNativeNode(
        rawModuleName: String,
        nativeImagesByKey: Map<String, Pair<String, NativePeImage>>,
        nodes: MutableMap<String, DependencyNode>,
        missing: MutableSet<String>,
        apiSetMappings: MutableMap<String, String>,
    ): String {
        val clean = rawModuleName.substringAfterLast('/').substringAfterLast('\\').lowercase()
        val key = clean.removeSuffix(".dll")
        val canonical = NativeApiSetResolver.canonicalModuleName(rawModuleName)
        if (key != canonical) {
            apiSetMappings[clean] = "$canonical.dll"
        }
        return when {
            key in nativeImagesByKey -> key
            canonical in nativeImagesByKey -> canonical
            NativeApiSetResolver.isHostProvidedModule(rawModuleName) -> {
                nodes.putIfAbsent(canonical, DependencyNode(canonical, DependencyNodeKind.HOST_API_SET, "$canonical.dll"))
                canonical
            }
            else -> {
                nodes.putIfAbsent(key, DependencyNode(key, DependencyNodeKind.MISSING))
                missing += key
                key
            }
        }
    }

    private fun detectMissingExports(
        managedAssemblies: List<ManagedAssemblyAnalysis>,
        nativeImagesByKey: Map<String, Pair<String, NativePeImage>>,
    ): List<MissingNativeExport> {
        val result = ArrayList<MissingNativeExport>()
        val seen = HashSet<String>()

        fun checkImport(
            importer: String,
            targetModule: String,
            symbolName: String?,
            ordinal: Int?,
            isDelayLoad: Boolean,
        ) {
            val canonical = NativeApiSetResolver.canonicalModuleName(targetModule)
            val key = normalizeName(targetModule)
            val dedup = "$importer->$canonical:${symbolName ?: "#$ordinal"}:$isDelayLoad"
            if (!seen.add(dedup)) return

            // 1. Check bundled native ARM DLL exports first
            val bundled = nativeImagesByKey[key]?.second ?: nativeImagesByKey[canonical]?.second
            if (bundled != null) {
                val found = when {
                    symbolName != null -> bundled.exports.any { it.name.equals(symbolName, ignoreCase = true) }
                    ordinal != null -> bundled.exports.any { it.ordinal == ordinal }
                    else -> false
                }
                if (!found) {
                    result += MissingNativeExport(
                        importer = importer,
                        targetModule = targetModule,
                        canonicalModule = canonical,
                        symbolName = symbolName,
                        ordinal = ordinal,
                        isDelayLoad = isDelayLoad,
                        reason = "Export not present in bundled native DLL",
                    )
                }
                return
            }

            // 2. Check host Win32/CRT/COM implementation table
            if (NativeApiSetResolver.isHostProvidedModule(targetModule)) {
                if (!Win32ImportResolver.isHostExportImplemented(symbolName, canonicalMod = canonical, ordinal = ordinal)) {
                    result += MissingNativeExport(
                        importer = importer,
                        targetModule = targetModule,
                        canonicalModule = canonical,
                        symbolName = symbolName,
                        ordinal = ordinal,
                        isDelayLoad = isDelayLoad,
                        reason = "Host Win32/CRT/COM export is not implemented in LumiaX",
                    )
                }
                return
            }

            // 3. Target module is missing altogether
            result += MissingNativeExport(
                importer = importer,
                targetModule = targetModule,
                canonicalModule = canonical,
                symbolName = symbolName,
                ordinal = ordinal,
                isDelayLoad = isDelayLoad,
                reason = "Target native DLL not found in package or host libraries",
            )
        }

        for ((key, pair) in nativeImagesByKey) {
            val (path, img) = pair
            for (imp in img.imports) {
                checkImport(path, imp.module, imp.name, imp.ordinal, isDelayLoad = false)
            }
            for (dimp in img.delayImports) {
                checkImport(path, dimp.module, dimp.name, dimp.ordinal, isDelayLoad = true)
            }
        }
        for (asm in managedAssemblies) {
            for (pi in asm.pinvokeImports) {
                checkImport(asm.path, pi.moduleName, pi.entryPoint, ordinal = null, isDelayLoad = false)
            }
        }
        return result
    }

    private fun detectMissingRuntimeClasses(
        managedAssemblies: List<ManagedAssemblyAnalysis>,
        winMdCatalog: WinMdCatalog,
        inProcessServers: List<InProcessServerRegistration>,
        nativeImagesByKey: Map<String, Pair<String, NativePeImage>>,
        managedWinRtRegistry: WinRtActivationRegistry,
    ): List<MissingRuntimeClass> {
        val result = ArrayList<MissingRuntimeClass>()
        val seen = HashSet<String>()
        val inProcessMap = LinkedHashMap<String, String>()
        for (srv in inProcessServers) {
            for (cls in srv.activatableClasses) {
                inProcessMap[cls.activatableClassId] = srv.dllPath
            }
        }

        // 1. Validate every AppxManifest <InProcessServer>/<ActivatableClass>
        for ((className, dllPath) in inProcessMap) {
            val dllKey = normalizeName(dllPath)
            val img = nativeImagesByKey[dllKey]?.second
            if (img == null && className in HOST_PROVIDED_RUNTIME_CLASSES) {
                // Host supplies a stub (see WinRtComponentActivator.hostFallbackFactories).
            } else if (img == null) {
                if (seen.add(className)) {
                    result += MissingRuntimeClass(
                        className = className,
                        referencedBy = "AppxManifest.xml ($dllPath)",
                        reason = "Backing InProcessServer ARM DLL '$dllPath' is missing from package",
                    )
                }
            } else if (img.exports.none { it.name.equals("DllGetActivationFactory", ignoreCase = true) }) {
                if (seen.add(className)) {
                    result += MissingRuntimeClass(
                        className = className,
                        referencedBy = "AppxManifest.xml ($dllPath)",
                        reason = "Backing InProcessServer DLL '$dllPath' does not export DllGetActivationFactory",
                    )
                }
            }
        }

        // 2. Validate Windows.* WinRT runtime class TypeRefs in managed assemblies
        for (asm in managedAssemblies) {
            for (typeRef in asm.typeReferences) {
                if (!typeRef.startsWith("Windows.")) continue
                val simpleName = typeRef.substringAfterLast('.').substringBefore('`')
                // Skip WinRT interfaces (I*), EventArgs, Handler/Delegate types, and well-known value structs
                if (simpleName.length > 1 && simpleName[0] == 'I' && simpleName[1].isUpperCase()) continue
                if (simpleName.endsWith("EventArgs") || simpleName.endsWith("EventHandler") || simpleName.endsWith("Handler")) continue
                // WinRT metadata attributes (e.g. DefaultOverloadAttribute) are compile-time only; there is no runtime class to activate.
                if (typeRef.startsWith("Windows.Foundation.Metadata.") && simpleName.endsWith("Attribute")) continue
                if (typeRef in KNOWN_WINRT_FOUNDATION_TYPES) continue

                val knownInWinMd = winMdCatalog.findType(typeRef) != null
                val knownInHost = managedWinRtRegistry.isRegistered(typeRef)
                val knownInProcess = typeRef in inProcessMap
                if (!knownInWinMd && !knownInHost && !knownInProcess) {
                    if (seen.add(typeRef)) {
                        result += MissingRuntimeClass(
                            className = typeRef,
                            referencedBy = asm.path,
                            reason = "WinRT runtime class is not implemented in LumiaX host projections or bundled WinMD",
                        )
                    }
                }
            }
        }
        return result
    }

    private fun probeNativeActivations(
        inProcessServers: List<InProcessServerRegistration>,
        nativeImagesByKey: Map<String, Pair<String, NativePeImage>>,
        rawFilesByLowerName: Map<String, ByteArray>,
        winMdCatalog: WinMdCatalog,
    ): Pair<List<String>, List<NativeActivationFailure>> {
        val succeeded = ArrayList<String>()
        val failures = ArrayList<NativeActivationFailure>()
        if (inProcessServers.isEmpty()) return succeeded to failures

        val virtualOs = DefaultLumiaVirtualOs()
        val process = NativeProcess(virtualOs = virtualOs)
        val probeLogs = ArrayList<String>()
        process.onLog = { msg -> if (probeLogs.size < 32) probeLogs += msg }
        val depService = NativeDependencyService(
            process = process,
            moduleSource = NativeModuleSource { name ->
                val clean = name.substringAfterLast('/').substringAfterLast('\\').lowercase()
                rawFilesByLowerName[clean] ?: rawFilesByLowerName["$clean.dll"]
            },
        )
        val activator = WinRtComponentActivator(
            virtualOs = virtualOs,
            catalog = winMdCatalog,
            nativeDependencyService = depService,
        )
        activator.registerInProcessServers(inProcessServers)

        for (srv in inProcessServers) {
            val dllKey = normalizeName(srv.dllPath)
            val imgPair = nativeImagesByKey[dllKey]
            for (cls in srv.activatableClasses) {
                val className = cls.activatableClassId
                if (imgPair == null && activator.hasHostFallback(className)) {
                    // Package omits the backing DLL, but the host supplies this service itself.
                    val (hr, f) = activator.getActivationFactory(className)
                    if (WinRtHResult.succeeded(hr) && f != null) {
                        f.release()
                        succeeded += className
                        continue
                    }
                }
                if (imgPair == null) {
                    failures += NativeActivationFailure(
                        className = className,
                        serverDll = srv.dllPath,
                        stage = NativeActivationFailureStage.MISSING_DLL,
                        hresult = WinRtHResult.CLASS_E_CLASSNOTAVAILABLE,
                        detail = "InProcessServer DLL '${srv.dllPath}' not found in package",
                    )
                    continue
                }
                val (_, img) = imgPair
                if (img.exports.none { it.name.equals("DllGetActivationFactory", ignoreCase = true) }) {
                    failures += NativeActivationFailure(
                        className = className,
                        serverDll = srv.dllPath,
                        stage = NativeActivationFailureStage.MISSING_FACTORY_EXPORT,
                        hresult = WinRtHResult.CLASS_E_CLASSNOTAVAILABLE,
                        detail = "Server DLL '${srv.dllPath}' does not export DllGetActivationFactory",
                    )
                    continue
                }

                var phase = "getFactory"
                try {
                    val diagBefore = virtualOs.diagnostics.snapshot().size
                    val logBefore = probeLogs.size
                    val (factoryHr, factory) = activator.getActivationFactory(className)
                    if (WinRtHResult.failed(factoryHr) || factory == null) {
                        val newDiags = virtualOs.diagnostics.snapshot().drop(diagBefore)
                            .filter { !it.symbol.endsWith("!DllGetActivationFactory($className)") }
                            .takeLast(2)
                            .map { "${it.symbol}: ${it.detail}" }
                        val newLogs = probeLogs.drop(logBefore).takeLast(2)
                        val traceSuffix = (newLogs + newDiags).joinToString(" | ").take(260)
                        val detailMsg = if (traceSuffix.isNotEmpty()) {
                            "DllGetActivationFactory failed for $className [$traceSuffix]"
                        } else {
                            "DllGetActivationFactory failed for $className"
                        }
                        failures += NativeActivationFailure(
                            className = className,
                            serverDll = srv.dllPath,
                            stage = NativeActivationFailureStage.FACTORY_FAILED,
                            hresult = factoryHr,
                            detail = detailMsg,
                        )
                        continue
                    }
                    phase = "activateInstance"
                    val (actHr, instance) = try {
                        factory.activateInstance()
                    } finally {
                        // Release must not overwrite `phase`: if ActivateInstance threw, the catch
                        // blocks below need to report that phase, not "releaseFactory".
                        runCatching { factory.release() }
                    }
                    if (actHr == WinRtHResult.E_NOTIMPL && instance == null) {
                        // Factory loaded and answered; the class just has no default constructor
                        // (C++/CX throws NotImplementedException from ActivateInstance). Such
                        // classes are created through their own factory interfaces instead.
                        succeeded += className
                    } else if (WinRtHResult.failed(actHr) || instance == null) {
                        failures += NativeActivationFailure(
                            className = className,
                            serverDll = srv.dllPath,
                            stage = NativeActivationFailureStage.ACTIVATION_FAILED,
                            hresult = actHr,
                            detail = "IActivationFactory::ActivateInstance failed for $className",
                        )
                    } else {
                        instance.release()
                        succeeded += className
                    }
                } catch (e: ArmEmulationException) {
                    failures += NativeActivationFailure(
                        className = className,
                        serverDll = srv.dllPath,
                        stage = NativeActivationFailureStage.CPU_EMULATION_ERROR,
                        hresult = WinRtHResult.E_FAIL,
                        detail = "[$phase] " + (e.message ?: "ARM emulation error during activation"),
                    )
                } catch (t: Throwable) {
                    failures += NativeActivationFailure(
                        className = className,
                        serverDll = srv.dllPath,
                        stage = NativeActivationFailureStage.LOAD_FAILED,
                        hresult = WinRtHResult.fromThrowable(t),
                        detail = "[$phase] " + (t.message ?: t::class.java.simpleName),
                    )
                }
            }
        }
        return succeeded to failures
    }

    private fun computeTopologicalOrderAndCycles(
        nodeIds: Set<String>,
        edges: List<DependencyEdge>,
    ): Pair<List<String>, List<List<String>>> {
        val adj = LinkedHashMap<String, MutableList<String>>()
        for (id in nodeIds) adj[id] = ArrayList()
        for (e in edges) adj.getOrPut(e.from) { ArrayList() }.add(e.to)

        val state = HashMap<String, Int>() // 0 = unvisited, 1 = visiting, 2 = done
        val stack = ArrayList<String>()
        val postOrder = ArrayList<String>()
        val cycles = ArrayList<List<String>>()

        fun dfs(u: String) {
            state[u] = 1
            stack += u
            for (v in adj[u].orEmpty()) {
                when (state[v] ?: 0) {
                    0 -> dfs(v)
                    1 -> {
                        val idx = stack.indexOf(v)
                        if (idx >= 0) cycles += stack.subList(idx, stack.size) + v
                    }
                }
            }
            stack.removeAt(stack.lastIndex)
            state[u] = 2
            postOrder += u
        }

        for (id in nodeIds) {
            if ((state[id] ?: 0) == 0) dfs(id)
        }
        return postOrder to cycles
    }

    private fun normalizeName(path: String): String =
        path.substringAfterLast('/').substringAfterLast('\\').lowercase().removeSuffix(".dll")

    private fun isKnownFrameworkAssembly(name: String): Boolean {
        val lower = name.lowercase()
        return lower == "mscorlib" ||
            lower == "mscorlib.extensions" ||
            lower == "microsoft.csharp" ||
            lower == "platform" ||
            lower == "system" ||
            lower.startsWith("system.") ||
            lower.startsWith("microsoft.phone") ||
            lower.startsWith("microsoft.xna.") ||
            lower.startsWith("microsoft.devices") ||
            lower.startsWith("windows")
    }

    companion object {
        private val HOST_PROVIDED_RUNTIME_CLASSES = setOf("AgHost.BackgroundTask")

        private val KNOWN_WINRT_FOUNDATION_TYPES = setOf(
            "Windows.Foundation.Point",
            "Windows.Foundation.Rect",
            "Windows.Foundation.Size",
            "Windows.Foundation.DateTime",
            "Windows.Foundation.TimeSpan",
            "Windows.Foundation.AsyncStatus",
            "Windows.Foundation.PropertyType",
            "Windows.UI.Color",
            "Windows.UI.Xaml.Thickness",
            "Windows.UI.Xaml.Visibility",
            "Windows.UI.Xaml.CornerRadius",
            "Windows.UI.Xaml.GridLength",
            "Windows.UI.Xaml.HorizontalAlignment",
            "Windows.UI.Xaml.VerticalAlignment",
        )

        fun diff(baseline: DeepCompatibilityReport, current: DeepCompatibilityReport): DeepCompatibilityDiff {
            val baseDiff = CompatibilityLab.compare(baseline.baseReport, current.baseReport)
            val baseExp = baseline.missingExports.map { it.label }.toSet()
            val currExp = current.missingExports.map { it.label }.toSet()
            val baseCls = baseline.missingRuntimeClasses.map { it.className }.toSet()
            val currCls = current.missingRuntimeClasses.map { it.className }.toSet()
            val baseFail = baseline.activationFailures.map { "${it.className}:${it.stage}" }.toSet()
            val currFail = current.activationFailures.map { "${it.className}:${it.stage}" }.toSet()

            return DeepCompatibilityDiff(
                baseDiff = baseDiff,
                resolvedMissingExports = (baseExp - currExp).toList(),
                newlyMissingExports = (currExp - baseExp).toList(),
                resolvedRuntimeClasses = (baseCls - currCls).toList(),
                newlyMissingRuntimeClasses = (currCls - baseCls).toList(),
                resolvedActivationFailures = (baseFail - currFail).toList(),
                newlyFailingActivations = (currFail - baseFail).toList(),
                unsupportedArmInstructionDelta = current.totalUnsupportedArmInstructions - baseline.totalUnsupportedArmInstructions,
            )
        }
    }
}
