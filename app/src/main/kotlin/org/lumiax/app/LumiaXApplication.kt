package org.lumiax.app

import android.app.Application
import org.lumiax.apps.ApplicationRepository
import org.lumiax.apps.PropertiesApplicationDatabase
import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.nativebridge.NativePeAnalyzer
import org.lumiax.packages.PackageInspector
import org.lumiax.packages.binary.JvmPeBinaryAnalyzer
import org.lumiax.packages.binary.NativeBinaryAnalyzer
import org.lumiax.runtime.RuntimeManager
import org.lumiax.runtimes.native.NativeRuntime
import org.lumiax.runtimes.silverlight.SilverlightRuntime
import org.lumiax.runtimes.winrt.WinRtRuntime
import org.lumiax.runtimes.xna.XnaRuntime
import org.lumiax.shell.lumia.WindowsPhoneSystemEnvironment
import org.lumiax.vfs.FileVirtualFileSystem
import java.io.File

class LumiaXApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(filesDir)
    }
}

/** Assembles the core modules. Nothing here depends on Android UI classes. */
class AppContainer(filesDir: File) {
    private val vfs = FileVirtualFileSystem(File(filesDir, "lumiax"))

    private val nativeAnalyzer = NativePeAnalyzer()

    /** True when the C++ engine is loaded; false on devices without an ARM64 build of the library. */
    val nativeAnalysisAvailable: Boolean = nativeAnalyzer.isAvailable

    private val binaryAnalyzer: NativeBinaryAnalyzer =
        if (nativeAnalysisAvailable) nativeAnalyzer else JvmPeBinaryAnalyzer

    val inspector = PackageInspector(binaryAnalyzer)

    val compatibility = CompatibilityAnalyzer()

    val systemEnvironment = WindowsPhoneSystemEnvironment(vfs = vfs)

    val runtimeManager = RuntimeManager(listOf(SilverlightRuntime, WinRtRuntime, XnaRuntime, NativeRuntime))

    val applications = ApplicationRepository(
        vfs = vfs,
        database = PropertiesApplicationDatabase(vfs),
        inspector = inspector,
        analyzer = compatibility,
    )
}
