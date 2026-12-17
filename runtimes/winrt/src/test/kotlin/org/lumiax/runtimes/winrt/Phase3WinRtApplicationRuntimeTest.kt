package org.lumiax.runtimes.winrt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.lumiax.emulator.cpu.CpuArchitecture
import org.lumiax.packages.AppIdentity
import org.lumiax.packages.AppxApplicationDeclaration
import org.lumiax.packages.FrameworkRequirement
import org.lumiax.packages.FrameworkType
import org.lumiax.packages.PackageDependencies
import org.lumiax.packages.PackageFormat
import org.lumiax.packages.WpPackageInfo
import org.lumiax.packages.binary.NativeBinaryInfo
import org.lumiax.packages.binary.PeMachine
import org.lumiax.packages.manifest.AppxApplicationsParser
import org.lumiax.runtime.DefaultLumiaVirtualOs
import org.lumiax.runtimes.winrt.abi.WinRtException
import org.lumiax.runtimes.winrt.abi.WinRtGuid
import org.lumiax.runtimes.winrt.abi.WinRtHResult
import org.lumiax.runtimes.winrt.app.LaunchActivatedEventArgs
import org.lumiax.runtimes.winrt.app.SuspendingDeferral
import org.lumiax.runtimes.winrt.app.SuspendingEventArgs
import org.lumiax.runtimes.winrt.app.WinRtActivationResult
import org.lumiax.runtimes.winrt.app.WinRtApplicationHostCallbacks
import org.lumiax.runtimes.winrt.app.WinRtApplicationLifecycleState
import org.lumiax.runtimes.winrt.app.WinRtApplicationSession
import org.lumiax.runtimes.winrt.async.AsyncStatus
import org.lumiax.runtimes.winrt.async.CoreDispatcherPriority
import org.lumiax.runtimes.winrt.async.WinRtAsyncAction
import org.lumiax.runtimes.winrt.async.WinRtAsyncOperationImpl
import org.lumiax.runtimes.winrt.async.WinRtCoreDispatcher
import org.lumiax.runtimes.winrt.projection.WinRtDelegate
import org.lumiax.runtimes.winrt.xaml.WinRtObservableObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Independent automated test suite for Phase 3 — WinRT Application Runtime.
 */
class Phase3WinRtApplicationRuntimeTest {

    @Test
    fun `parses complete AppxManifest multi-application declarations and extensions`() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest">
              <Identity Name="Contoso.Suite" Publisher="CN=Contoso" Version="1.0.0.0" ProcessorArchitecture="arm" />
              <Applications>
                <Application Id="PrimaryApp" Executable="Contoso.exe" EntryPoint="Contoso.App">
                  <VisualElements DisplayName="Contoso Mail" Description="Mail client"
                      Square150x150Logo="Assets/Logo.png" Square71x71Logo="Assets/Small.png" BackgroundColor="#1BA1E2">
                    <SplashScreen Image="Assets/Splash.png" />
                  </VisualElements>
                  <Extensions>
                    <Extension Category="windows.backgroundTasks" EntryPoint="Contoso.SyncTask" />
                  </Extensions>
                </Application>
                <Application Id="CalendarApp" Executable="Contoso.exe" EntryPoint="Contoso.CalendarApp">
                  <VisualElements DisplayName="Contoso Calendar" Square150x150Logo="Assets/Cal.png" />
                </Application>
              </Applications>
            </Package>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val apps = AppxApplicationsParser.parse(xml)
        assertEquals(2, apps.size)
        assertEquals("PrimaryApp", apps[0].id)
        assertEquals("Contoso.App", apps[0].entryPoint)
        assertEquals("Contoso Mail", apps[0].displayName)
        assertEquals("Assets/Splash.png", apps[0].splashScreenImage)
        assertEquals(1, apps[0].extensions.size)
        assertEquals("windows.backgroundTasks", apps[0].extensions[0].category)
        assertEquals("Contoso.SyncTask", apps[0].extensions[0].entryPoint)

        assertEquals("CalendarApp", apps[1].id)
        assertEquals("Contoso.CalendarApp", apps[1].entryPoint)
    }

    @Test
    fun `activates multiple managed WinRT application entry points and manages suspend resume with deferrals`() {
        val pkg = samplePackage(
            applications = listOf(
                AppxApplicationDeclaration(id = "MainApp", executable = "App.exe", entryPoint = "Demo.MainApp"),
                AppxApplicationDeclaration(id = "SettingsApp", executable = "App.exe", entryPoint = "Demo.SettingsApp"),
            ),
        )
        val session = WinRtApplicationSession(pkg)
        val events = ArrayList<String>()
        var heldDeferral: SuspendingDeferral? = null

        session.registerApplicationCallbacks(
            "MainApp",
            object : WinRtApplicationHostCallbacks {
                override fun onLaunched(args: LaunchActivatedEventArgs, session: WinRtApplicationSession) {
                    events += "launched:${args.applicationId}:${args.arguments}"
                }
                override fun onSuspending(args: SuspendingEventArgs, session: WinRtApplicationSession) {
                    events += "suspending"
                    heldDeferral = args.getDeferral()
                }
                override fun onResuming(session: WinRtApplicationSession) {
                    events += "resuming"
                }
            },
        )
        session.registerApplicationCallbacks(
            "SettingsApp",
            object : WinRtApplicationHostCallbacks {
                override fun onLaunched(args: LaunchActivatedEventArgs, session: WinRtApplicationSession) {
                    events += "launched:${args.applicationId}"
                }
            },
        )

        val r1 = session.activateApplication("MainApp", launchArguments = "open=inbox")
        assertTrue(r1.succeeded)
        assertEquals(WinRtActivationResult.Mode.MANAGED_WINRT, r1.activationMode)
        assertEquals(WinRtApplicationLifecycleState.RUNNING, session.lifecycleState)
        assertEquals(listOf("launched:MainApp:open=inbox"), events)

        // Suspend with deferral: must remain SUSPENDING until deferral completes
        val suspArgs = session.suspend()
        assertEquals(1, suspArgs.activeDeferralCount)
        assertEquals(WinRtApplicationLifecycleState.SUSPENDING, session.lifecycleState)

        heldDeferral!!.complete()
        assertEquals(0, suspArgs.activeDeferralCount)
        assertEquals(WinRtApplicationLifecycleState.SUSPENDED, session.lifecycleState)

        // Resume transitions SUSPENDED -> RESUMING -> RUNNING
        assertTrue(session.resume())
        assertEquals(WinRtApplicationLifecycleState.RUNNING, session.lifecycleState)
        assertEquals(listOf("launched:MainApp:open=inbox", "suspending", "resuming"), events)

        // Activate second entry point declared in the same AppxManifest
        val r2 = session.activateApplication("SettingsApp")
        assertTrue(r2.succeeded)
        assertEquals("SettingsApp", session.activeDeclaration?.id)
        assertTrue("launched:SettingsApp" in events)
    }

    @Test
    fun `activates native CoreApplication ARM image and fails honestly when image is missing`() {
        val nativeExeBytes = buildMinimalNativeCoreAppArmExe(imageBase = 0x00540000, returnCode = 77)
        val pkg = samplePackage(
            applications = listOf(
                AppxApplicationDeclaration(id = "NativeApp", executable = "GameNative.exe", entryPoint = null),
                AppxApplicationDeclaration(id = "MissingApp", executable = "Missing.exe", entryPoint = null),
            ),
            nativeBinaries = listOf(
                NativeBinaryInfo(path = "GameNative.exe", machine = PeMachine.ARM, isManaged = false, ilOnly = false, requires32Bit = true, isDll = false),
            ),
        )
        val session = WinRtApplicationSession(
            packageInfo = pkg,
            moduleSource = { name ->
                if (name.equals("GameNative.exe", ignoreCase = true) || name.equals("GameNative", ignoreCase = true)) {
                    nativeExeBytes
                } else null
            },
        )

        val ok = session.activateApplication("NativeApp")
        assertTrue(ok.succeeded)
        assertEquals(WinRtActivationResult.Mode.NATIVE_CORE_APPLICATION, ok.activationMode)
        assertEquals(77, ok.nativeExitCode)
        assertEquals(WinRtApplicationLifecycleState.RUNNING, session.lifecycleState)

        val missing = session.activateApplication("MissingApp")
        assertFalse(missing.succeeded)
        assertEquals(WinRtHResult.CLASS_E_CLASSNOTAVAILABLE, missing.hresult)
        assertEquals(WinRtApplicationLifecycleState.FAULTED, session.lifecycleState)
    }

    @Test
    fun `executes WinRT async operations with progress cancellation and priority-ordered CoreDispatcher`() {
        val op = WinRtAsyncOperationImpl<String, Int>("String")
        val progressLog = ArrayList<Int>()
        var completedStatus: AsyncStatus? = null
        op.onProgress { _, p -> progressLog += p }
        op.onCompleted { _, st -> completedStatus = st }

        op.reportProgress(25)
        op.reportProgress(100)
        assertEquals(AsyncStatus.STARTED, op.status)
        assertTrue(op.complete("Done"))
        assertEquals(AsyncStatus.COMPLETED, completedStatus)
        assertEquals("Done", op.getResults())
        assertEquals(listOf(25, 100), progressLog)

        // Duplicate completed handler throws E_ILLEGAL_DELEGATE_ASSIGNMENT
        val dupEx = assertThrows(WinRtException::class.java) { op.onCompleted { _, _ -> } }
        assertEquals(WinRtHResult.E_ILLEGAL_DELEGATE_ASSIGNMENT, dupEx.hresult)

        // Canceled action throws E_ABORT
        val canceled = WinRtAsyncAction()
        canceled.cancel()
        assertEquals(AsyncStatus.CANCELED, canceled.status)
        val cancelEx = assertThrows(WinRtException::class.java) { canceled.getResults() }
        assertEquals(WinRtHResult.E_ABORT, cancelEx.hresult)

        // CoreDispatcher executes strictly in HIGH(FIFO) -> NORMAL -> LOW -> IDLE order
        val dispatcher = WinRtCoreDispatcher()
        assertTrue(dispatcher.hasThreadAccess)
        val order = ArrayList<String>()
        val aIdle = dispatcher.runAsync(CoreDispatcherPriority.IDLE) { order += "idle" }
        val aLow = dispatcher.runAsync(CoreDispatcherPriority.LOW) { order += "low" }
        val aHigh1 = dispatcher.runAsync(CoreDispatcherPriority.HIGH) { order += "high1" }
        val aNorm = dispatcher.runAsync(CoreDispatcherPriority.NORMAL) { order += "normal" }
        val aHigh2 = dispatcher.runAsync(CoreDispatcherPriority.HIGH) { order += "high2" }

        assertEquals(5, dispatcher.processEvents())
        assertEquals(listOf("high1", "high2", "normal", "low", "idle"), order)
        assertEquals(AsyncStatus.COMPLETED, aHigh1.status)
        assertEquals(AsyncStatus.COMPLETED, aHigh2.status)
        assertEquals(AsyncStatus.COMPLETED, aNorm.status)
        assertEquals(AsyncStatus.COMPLETED, aLow.status)
        assertEquals(AsyncStatus.COMPLETED, aIdle.status)
    }

    @Test
    fun `parses WinRT XAML controls binds OneWay and TwoWay properties and navigates Frame`() {
        val xaml = """
            <Page xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                  xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml">
              <StackPanel>
                <TextBlock x:Name="HeaderText" Text="{Binding Title, Mode=OneWay}" />
                <TextBox x:Name="NameBox" Text="{Binding User.DisplayName, Mode=TwoWay}" />
                <ToggleSwitch x:Name="ThemeToggle" IsOn="{Binding DarkMode, Mode=TwoWay}" />
                <Button x:Name="SaveButton" Content="Save" />
              </StackPanel>
              <Page.BottomAppBar>
                <CommandBar>
                  <AppBarButton x:Name="RefreshBtn" Label="Refresh" />
                </CommandBar>
              </Page.BottomAppBar>
            </Page>
        """.trimIndent()

        val session = WinRtApplicationSession(samplePackage())
        val page1 = session.navigateXaml("MainPage", xaml)

        val user = WinRtObservableObject().apply { setProperty("DisplayName", "Amina") }
        val vm = WinRtObservableObject().apply {
            setProperty("Title", "Inbox")
            setProperty("User", user)
            setProperty("DarkMode", false)
        }
        page1.dataContext = vm

        val header = page1.findName("HeaderText")!!
        val nameBox = page1.findName("NameBox")!!
        val toggle = page1.findName("ThemeToggle")!!
        val saveBtn = page1.findName("SaveButton")!!
        assertNotNull(page1.findName("RefreshBtn"))

        assertEquals("Inbox", header.getProperty("Text"))
        assertEquals("Amina", nameBox.getProperty("Text"))
        assertEquals(false, toggle.getProperty("IsOn"))

        // OneWay update from VM -> UI
        vm.setProperty("Title", "Inbox (3)")
        assertEquals("Inbox (3)", header.getProperty("Text"))

        // TwoWay update from UI -> VM
        nameBox.setText("Youssef", session.dispatcher)
        toggle.setIsOn(true, session.dispatcher)
        assertEquals("Youssef", user.getProperty("DisplayName"))
        assertEquals(true, vm.getProperty("DarkMode"))

        // Dispatcher-delivered Click event
        var clicked = false
        saveBtn.clickEvent.add(WinRtDelegate(WinRtGuid.IID_IUNKNOWN) { clicked = true })
        saveBtn.raiseClick(session.dispatcher)
        assertFalse(clicked)
        session.dispatcher.processEvents()
        assertTrue(clicked)

        // Frame navigation & back stack
        session.navigateXaml("DetailPage", "<Page><TextBlock Text=\"Details\" /></Page>")
        assertEquals("DetailPage", session.rootFrame.currentPageType)
        assertTrue(session.rootFrame.canGoBack)
        assertTrue(session.rootFrame.goBack())
        assertEquals("MainPage", session.rootFrame.currentPageType)
    }

    @Test
    fun `integrates storage networking notifications media and hardware with LumiaVirtualOs`() {
        val os = DefaultLumiaVirtualOs()
        val session = WinRtApplicationSession(
            packageInfo = samplePackage(capabilities = listOf("internetClient")),
            virtualOs = os,
        )
        assertTrue(session.canAccessNetwork())

        val reg = session.activationRegistry
        val tileMgr = reg.activateOrNull("Windows.UI.Notifications.TileUpdateManager") as WinRtProjectedObject
        assertEquals(true, tileMgr.invoke("UpdatePrimaryTile", listOf("demo-app", "LumiaX", 5)))
        assertEquals("LumiaX" to 5, os.tileState("demo-app"))

        val accel = reg.activateOrNull("Windows.Devices.Sensors.Accelerometer") as WinRtProjectedObject
        @Suppress("UNCHECKED_CAST")
        val reading = accel.invoke("GetCurrentReading") as Map<String, Double>
        assertEquals(-1.0, reading["z"]!!, 0.0001)

        val battery = reg.activateOrNull("Windows.Phone.Devices.Power.Battery") as WinRtProjectedObject
        assertEquals(85, battery.properties["RemainingChargePercent"])

        val media = reg.activateOrNull("Windows.Media.Playback.BackgroundMediaPlayer") as WinRtProjectedObject
        assertEquals(true, media.invoke("SetUriSource", listOf("ms-appx:///Assets/theme.mp3")))
        assertEquals(true, media.invoke("Play"))
        assertEquals("Playing", media.invoke("GetCurrentState"))
        assertEquals(0.5, media.invoke("SetVolume", listOf(0.5)))

        val http = reg.activateOrNull("Windows.Web.Http.HttpClient") as WinRtProjectedObject
        assertEquals(true, http.invoke("CanAccessNetwork", listOf("internetClient")))
        assertEquals(false, http.invoke("CanAccessNetwork", listOf("webcam")))
    }

    private fun samplePackage(
        applications: List<AppxApplicationDeclaration> = emptyList(),
        nativeBinaries: List<NativeBinaryInfo> = emptyList(),
        capabilities: List<String> = emptyList(),
    ): WpPackageInfo = WpPackageInfo(
        format = PackageFormat.APPX,
        fileName = "Demo.appx",
        identity = AppIdentity("demo-id", "Demo WinRT", "Contoso", "CN=Contoso", "1.0.0.0"),
        framework = FrameworkRequirement(FrameworkType.WINRT, "8.1"),
        architecture = CpuArchitecture.ARM,
        dependencies = PackageDependencies(),
        capabilities = capabilities,
        screenResolutions = emptyList(),
        entryPoint = applications.firstOrNull()?.entryPoint,
        iconPath = null,
        nativeBinaries = nativeBinaries,
        childPackages = emptyList(),
        fileCount = 1,
        problems = emptyList(),
        isWindowsPhonePackage = true,
        applications = applications,
    )

    private fun buildMinimalNativeCoreAppArmExe(imageBase: Int, returnCode: Int): ByteArray {
        val secFileOff = 0x400
        val secRva = 0x1000
        val secSize = 0x1000
        val buf = ByteBuffer.allocate(secFileOff + secSize).order(ByteOrder.LITTLE_ENDIAN)

        buf.put(0, 'M'.code.toByte())
        buf.put(1, 'Z'.code.toByte())
        buf.putInt(0x3C, 0x40)
        buf.putInt(0x40, 0x00004550)
        buf.putShort(0x44, 0x01C4.toShort()) // ARMNT
        buf.putShort(0x46, 1)
        buf.putShort(0x54, 0xE0)
        buf.putShort(0x56, 0x0102.toShort()) // EXECUTABLE_IMAGE | 32BIT

        val opt = 0x58
        buf.putShort(opt, 0x10B.toShort())
        buf.putInt(opt + 16, secRva) // EntryPoint RVA = 0x1000
        buf.putInt(opt + 28, imageBase)
        buf.putInt(opt + 32, 0x1000)
        buf.putInt(opt + 36, 0x200)
        buf.putInt(opt + 56, 0x2000)
        buf.putInt(opt + 60, secFileOff)
        buf.putInt(opt + 92, 16)

        val sec = 0x138
        ".text".toByteArray(Charsets.US_ASCII).forEachIndexed { i, b -> buf.put(sec + i, b) }
        buf.putInt(sec + 8, secSize)
        buf.putInt(sec + 12, secRva)
        buf.putInt(sec + 16, secSize)
        buf.putInt(sec + 20, secFileOff)
        buf.putInt(sec + 36, 0x60000020)

        // Entry code at RVA 0x1000: MOV r0, #returnCode ; BX lr
        buf.putInt(secFileOff + 0, 0xE3A00000.toInt() or (returnCode and 0xFF))
        buf.putInt(secFileOff + 4, 0xE12FFF1E.toInt())

        return buf.array()
    }
}
