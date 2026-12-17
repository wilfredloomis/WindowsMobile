package org.lumiax.packages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class PackageInspectorTest {
    private val wpNamespace = "http://schemas.microsoft.com/windowsphone/2009/deployment"

    private fun xapManifest(platform: String = "8.0", runtime: String = "Silverlight") = """
        <Deployment xmlns="$wpNamespace" AppPlatformVersion="$platform" RuntimeType="$runtime">
          <DefaultLanguage xmlns="" code="en-US"/>
          <App xmlns="" ProductID="{11111111-2222-3333-4444-555555555555}" Title="Contoso App"
               RuntimeType="$runtime" Version="1.2.0.0" Genre="apps.normal" Author="Contoso"
               Description="Sample" Publisher="Contoso Ltd" PublisherID="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}">
            <IconPath IsRelative="true" IsResource="false">Assets/ApplicationIcon.png</IconPath>
            <Capabilities>
              <Capability Name="ID_CAP_NETWORKING"/>
              <Capability Name="ID_CAP_LOCATION"/>
            </Capabilities>
            <Tasks>
              <DefaultTask Name="_default" NavigationPage="MainPage.xaml"/>
            </Tasks>
            <ScreenResolutions>
              <ScreenResolution Name="ID_RESOLUTION_WVGA"/>
              <ScreenResolution Name="ID_RESOLUTION_HD720P"/>
            </ScreenResolutions>
          </App>
        </Deployment>
    """.trimIndent()

    private fun slAppxManifest() = """
        <?xml version="1.0" encoding="utf-8"?>
        <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest"
                 xmlns:m3="http://schemas.microsoft.com/appx/2014/manifest"
                 xmlns:mp="http://schemas.microsoft.com/phone/2014/05/appmanifest"
                 IgnorableNamespaces="m3 mp">
          <Identity Name="Contoso.App" Publisher="CN=Contoso" Version="1.3.0.0" ProcessorArchitecture="arm"/>
          <Properties>
            <DisplayName>Contoso App</DisplayName>
            <PublisherDisplayName>Contoso Ltd</PublisherDisplayName>
            <Logo>Assets/StoreLogo.png</Logo>
          </Properties>
          <Prerequisites>
            <OSMinVersion>6.3.0</OSMinVersion>
            <OSMaxVersionTested>6.3.0</OSMaxVersionTested>
          </Prerequisites>
          <Resources><Resource Language="EN-US"/></Resources>
          <Applications>
            <Application Id="App" Executable="AGHost.exe" EntryPoint="MainPage.xaml" RuntimeType="Silverlight" StartPage="MainPage.xaml">
              <m3:VisualElements DisplayName="Contoso App" Square150x150Logo="Assets/Square150x150Logo.png"
                                 Square30x30Logo="Assets/Square30x30Logo.png" ForegroundText="light" BackgroundColor="transparent"/>
            </Application>
          </Applications>
          <mp:PhoneIdentity PhoneProductId="{11111111-2222-3333-4444-555555555555}" PhonePublisherId="00000000-0000-0000-0000-000000000000"/>
        </Package>
    """.trimIndent()

    private fun winRtAppxManifest(phoneIdentity: Boolean = true) = """
        <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest" xmlns:mp="http://schemas.microsoft.com/phone/2014/05/appmanifest">
          <Identity Name="Contoso.Game" Publisher="CN=Contoso" Version="2.0.0.0" ProcessorArchitecture="arm"/>
          <Properties>
            <DisplayName>Contoso Game</DisplayName>
            <PublisherDisplayName>Contoso Ltd</PublisherDisplayName>
            <Logo>Assets/StoreLogo.png</Logo>
          </Properties>
          <Prerequisites>
            <OSMinVersion>6.3.0</OSMinVersion>
            <OSMaxVersionTested>6.3.0</OSMaxVersionTested>
          </Prerequisites>
          <Dependencies>
            <PackageDependency Name="Microsoft.VCLibs.120.00" Publisher="CN=Microsoft Corporation, O=Microsoft Corporation, L=Redmond, S=Washington" MinVersion="12.0.21005.1"/>
          </Dependencies>
          <Applications>
            <Application Id="App" Executable="Contoso.exe" EntryPoint="Contoso.Game.App">
              <m3:VisualElements xmlns:m3="http://schemas.microsoft.com/appx/2014/manifest" DisplayName="Contoso Game"
                                 Square150x150Logo="Assets/Square150x150Logo.png" Description="A game"/>
            </Application>
          </Applications>
          <Capabilities>
            <Capability Name="internetClient"/>
            <DeviceCapability Name="webcam"/>
          </Capabilities>
          ${if (phoneIdentity) """<mp:PhoneIdentity PhoneProductId="{99999999-8888-7777-6666-555555555555}" PhonePublisherId="00000000-0000-0000-0000-000000000000"/>""" else ""}
        </Package>
    """.trimIndent()

    private fun icon() = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3)

    private fun success(bytes: ByteArray, name: String, analyzer: org.lumiax.packages.binary.NativeBinaryAnalyzer = org.lumiax.packages.binary.NativeBinaryAnalyzer.Unavailable) =
        PackageInspector(analyzer).inspect(ByteArrayInputStream(bytes), name) as InspectionResult.Success

    @Test
    fun `xap with managed assemblies is Any CPU Silverlight`() {
        val bytes = SamplePackageBuilder()
            .file("[Content_Types].xml", "<Types/>")
            .file("Contoso.dll", MinimalPe.image(0x014c, clrFlags = 1))
            .file("Assets/ApplicationIcon.png", icon())
            .file("WMAppManifest.xml", xapManifest())
            .build()

        val info = success(bytes, "Contoso.xap", FakeBinaryAnalyzer.managed("Contoso.dll")).inspected.info

        assertEquals(PackageFormat.XAP, info.format)
        assertEquals("Contoso App", info.identity.title)
        assertEquals("{11111111-2222-3333-4444-555555555555}", info.identity.productId)
        assertEquals("1.2.0.0", info.identity.version)
        assertEquals(FrameworkType.SILVERLIGHT, info.framework.type)
        assertEquals("8.0", info.framework.platformVersion)
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ANY_CPU, info.architecture)
        assertEquals(listOf("Contoso.dll"), info.dependencies.assemblies)
        assertEquals(listOf("ID_CAP_NETWORKING", "ID_CAP_LOCATION"), info.capabilities)
        assertEquals(listOf(ScreenResolution.WVGA, ScreenResolution.HD720P), info.screenResolutions)
        assertEquals("MainPage.xaml", info.entryPoint)
        assertEquals(4, info.fileCount)
        assertTrue(info.isWindowsPhonePackage)
    }

    @Test
    fun `xap with an ARM library is an ARM package`() {
        val bytes = SamplePackageBuilder()
            .file("Contoso.dll", MinimalPe.image(0x014c, clrFlags = 1))
            .file("Native/Contoso.Native.dll", MinimalPe.image(0x01c0))
            .file("WMAppManifest.xml", xapManifest())
            .build()
        val analyzer = FakeBinaryAnalyzer(
            mapOf(
                "Contoso.dll" to org.lumiax.packages.binary.NativeBinaryInfo(
                    "Contoso.dll", org.lumiax.packages.binary.PeMachine.X86, true, true, false, true,
                ),
                "Native/Contoso.Native.dll" to org.lumiax.packages.binary.NativeBinaryInfo(
                    "Native/Contoso.Native.dll", org.lumiax.packages.binary.PeMachine.ARM, false, false, false, true,
                ),
            ),
        )

        val info = success(bytes, "Contoso.xap", analyzer).inspected.info

        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ARM, info.architecture)
        assertEquals(2, info.nativeBinaries.size)
    }

    @Test
    fun `xap icon bytes are returned`() {
        val bytes = SamplePackageBuilder()
            .file("assets/applicationicon.png", icon())
            .file("WMAppManifest.xml", xapManifest())
            .build()

        val result = success(bytes, "Contoso.xap")

        assertTrue(result.inspected.icon!!.contentEquals(icon()))
    }

    @Test
    fun `silverlight appx is Windows Phone Silverlight 8_1`() {
        val bytes = SamplePackageBuilder()
            .file("AppxManifest.xml", slAppxManifest())
            .file("Contoso.dll", MinimalPe.image(0x014c, clrFlags = 1))
            .file("Assets/Square150x150Logo.png", icon())
            .build()

        val info = success(bytes, "Contoso_Appx.arm.appx", FakeBinaryAnalyzer.managed("Contoso.dll")).inspected.info

        assertEquals(PackageFormat.APPX, info.format)
        assertEquals(FrameworkType.SILVERLIGHT, info.framework.type)
        assertEquals("Windows Phone 8.1", info.framework.platformVersion)
        assertEquals("{11111111-2222-3333-4444-555555555555}", info.identity.productId)
        assertEquals("Contoso Ltd", info.identity.publisher)
        assertEquals("Assets/Square150x150Logo.png", info.iconPath)
        assertTrue(info.isWindowsPhonePackage)
    }

    @Test
    fun `winrt appx reports framework dependencies and capabilities`() {
        val bytes = SamplePackageBuilder()
            .file("AppxManifest.xml", winRtAppxManifest())
            .file("Contoso.exe", MinimalPe.image(0x01c0, isDll = false))
            .build()

        val info = success(bytes, "Contoso.appx", FakeBinaryAnalyzer.nativeArm("Contoso.exe")).inspected.info

        assertEquals(FrameworkType.NATIVE, info.framework.type)
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ARM, info.architecture)
        assertEquals(listOf("Microsoft.VCLibs.120.00"), info.dependencies.frameworkPackages)
        assertEquals(listOf("internetClient", "webcam"), info.capabilities)
        assertTrue(info.isWindowsPhonePackage)
    }

    @Test
    fun `winrt appx without managed binaries scanned falls back to manifest architecture`() {
        val bytes = SamplePackageBuilder().file("AppxManifest.xml", winRtAppxManifest()).build()

        val info = success(bytes, "Contoso.appx").inspected.info

        assertEquals(FrameworkType.WINRT, info.framework.type)
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ARM, info.architecture)
    }

    @Test
    fun `desktop appx without phone identity is not a Windows Phone package`() {
        val bytes = SamplePackageBuilder().file("AppxManifest.xml", winRtAppxManifest(phoneIdentity = false)).build()

        val info = success(bytes, "Desktop.appx").inspected.info

        assertEquals(false, info.isWindowsPhonePackage)
    }

    @Test
    fun `appxbundle inspects the child application packages`() {
        val childArm = SamplePackageBuilder()
            .file("AppxManifest.xml", winRtAppxManifest())
            .file("Contoso.exe", MinimalPe.image(0x01c0, isDll = false))
            .build()
        val bundle = SamplePackageBuilder()
            .file("AppxMetadata/BundleManifest.xml", """
                <Bundle xmlns="http://schemas.microsoft.com/appx/2013/bundle" SchemaVersion="1.0">
                  <Identity Name="Contoso.Game" Publisher="CN=Contoso" Version="2.0.0.0"/>
                  <Packages>
                    <Package Type="application" Version="2.0.0.0" Architecture="arm" FileName="Contoso.Game_2.0.0.0_arm.appx"/>
                    <Package Type="resource" Version="2.0.0.0" Architecture="neutral" FileName="Contoso.Game_2.0.0.0_scale-180.appx"/>
                  </Packages>
                </Bundle>
            """.trimIndent())
            .file("Contoso.Game_2.0.0.0_arm.appx", childArm)
            .file("Contoso.Game_2.0.0.0_scale-180.appx", byteArrayOf(1))
            .build()
        val analyzer = FakeBinaryAnalyzer(
            mapOf(
                "Contoso.exe" to org.lumiax.packages.binary.NativeBinaryInfo(
                    "Contoso.exe", org.lumiax.packages.binary.PeMachine.ARM, false, false, false, false,
                ),
            ),
        )

        val info = success(bundle, "Contoso.Game.appxbundle", analyzer).inspected.info

        assertEquals(PackageFormat.APPXBUNDLE, info.format)
        assertEquals("{99999999-8888-7777-6666-555555555555}", info.identity.productId)
        assertEquals(FrameworkType.NATIVE, info.framework.type)
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ARM, info.architecture)
        assertEquals(2, info.childPackages.size)
        assertEquals("resource", info.childPackages[1].type)
        assertEquals(listOf("Microsoft.VCLibs.120.00"), info.dependencies.frameworkPackages)
    }

    @Test
    fun `unknown extension is detected from the archive contents`() {
        val bytes = SamplePackageBuilder()
            .file("WMAppManifest.xml", xapManifest(platform = "8.1"))
            .build()

        val info = success(bytes, "download.bin").inspected.info

        assertEquals(PackageFormat.XAP, info.format)
        assertEquals("8.1", info.framework.platformVersion)
    }

    @Test
    fun `xna runtime type is reported`() {
        val bytes = SamplePackageBuilder().file("WMAppManifest.xml", xapManifest(runtime = "XNA")).build()

        val info = success(bytes, "Game.xap").inspected.info

        assertEquals(FrameworkType.XNA, info.framework.type)
    }

    @Test
    fun `zip without a Windows Phone manifest fails`() {
        val bytes = SamplePackageBuilder().file("readme.txt", "not a package").build()

        val result = PackageInspector().inspect(ByteArrayInputStream(bytes), "readme.zip")

        assertTrue(result is InspectionResult.Failure)
        assertTrue((result as InspectionResult.Failure).reason.contains("Not a recognized Windows Phone package"))
    }

    @Test
    fun `non zip file fails`() {
        val result = PackageInspector().inspect(ByteArrayInputStream("plain text".toByteArray()), "plain.xap")

        assertTrue((result as InspectionResult.Failure).reason.contains("not a ZIP archive"))
    }

    @Test
    fun `malformed manifest fails with a reason`() {
        val bytes = SamplePackageBuilder().file("WMAppManifest.xml", "<Deployment><App>").build()

        val result = PackageInspector().inspect(ByteArrayInputStream(bytes), "Broken.xap")

        assertNotNull((result as InspectionResult.Failure).reason)
        assertTrue(result.reason.contains("well-formed"))
    }

    @Test
    fun `managed assembly references are collected across xap and appx`() {
        val peWithRefs = MinimalPe.image(
            machine = 0x014c,
            clrFlags = 1,
            references = listOf("System.Windows", "mscorlib", "Microsoft.Phone"),
        )
        val xapBytes = SamplePackageBuilder()
            .file("WMAppManifest.xml", xapManifest())
            .file("Contoso.dll", peWithRefs)
            .build()

        val xapInfo = success(xapBytes, "Contoso.xap", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(
            listOf("Microsoft.Phone", "System.Windows", "mscorlib"),
            xapInfo.dependencies.referencedAssemblies,
        )
        assertTrue(xapInfo.problems.isEmpty())

        val appxBytes = SamplePackageBuilder()
            .file("AppxManifest.xml", slAppxManifest())
            .file("Contoso.dll", peWithRefs)
            .build()
        val appxInfo = success(appxBytes, "Contoso.appx", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(
            listOf("Microsoft.Phone", "System.Windows", "mscorlib"),
            appxInfo.dependencies.referencedAssemblies,
        )
    }

    @Test
    fun `clipped managed metadata records an inspection problem instead of crashing`() {
        val clippedManaged = MinimalPe.image(machine = 0x014c, clrFlags = 1)
        val xapBytes = SamplePackageBuilder()
            .file("WMAppManifest.xml", xapManifest())
            .file("BrokenMeta.dll", clippedManaged)
            .build()

        val info = success(xapBytes, "Contoso.xap", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertTrue(info.problems.any { it.contains("BrokenMeta.dll:") })
    }

    @Test
    fun `resource-only x86 AppResLib dll does not turn managed or ARM XAP into x86 or mixed`() {
        val managedDll = MinimalPe.image(machine = 0x014c, clrFlags = 1, references = listOf("mscorlib"))
        val appResLib = MinimalPe.image(machine = 0x014c, isDll = true, clrFlags = null, sectionName = ".rsrc", sectionCharacteristics = 0x40000040)
        val armHelper = MinimalPe.image(machine = 0x01c4, isDll = true, clrFlags = null)

        val pureManagedXap = SamplePackageBuilder()
            .file("WMAppManifest.xml", xapManifest(platform = "8.1"))
            .file("Contoso.dll", managedDll)
            .file("AppResLib.dll", appResLib)
            .build()
        val pureInfo = success(pureManagedXap, "Pure.xap", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ANY_CPU, pureInfo.architecture)
        assertTrue(pureInfo.nativeBinaries.single { it.path == "AppResLib.dll" }.isResourceOnly)

        val armCompanionXap = SamplePackageBuilder()
            .file("WMAppManifest.xml", xapManifest(platform = "8.1"))
            .file("Contoso.dll", managedDll)
            .file("AppResLib.dll", appResLib)
            .file("CodecArmNt.dll", armHelper)
            .build()
        val armInfo = success(armCompanionXap, "Hybrid.xap", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(org.lumiax.emulator.cpu.CpuArchitecture.ARM, armInfo.architecture)
    }

    @Test
    fun `dual-manifest Silverlight 8_1 XAP sniffed without extension prefers WMAppManifest over AppxManifest`() {
        val agHostStubAppx = """
            <?xml version="1.0" encoding="utf-8"?>
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest"
                     xmlns:m3="http://schemas.microsoft.com/appx/2014/manifest"
                     xmlns:mp="http://schemas.microsoft.com/appx/2014/phone/manifest">
              <Identity Name="JabberWP" Publisher="CN=user" Version="1.0.0.0" ProcessorArchitecture="arm"/>
              <mp:PhoneIdentity PhoneProductId="{11111111-2222-3333-4444-555555555555}" PhonePublisherId="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}"/>
              <Properties><DisplayName>JabberWP</DisplayName><PublisherDisplayName>user</PublisherDisplayName></Properties>
              <Prerequisites><OSMinVersion>6.3.1</OSMinVersion><OSMaxVersionTested>6.3.1</OSMaxVersionTested></Prerequisites>
              <Applications>
                <Application Id="App" Executable="AGHost.exe" EntryPoint="MainPage.xaml">
                  <m3:VisualElements DisplayName="JabberWP" Square150x150Logo="Assets/Square150x150Logo.png" Square44x44Logo="Assets/Logo.png" Description="JabberWP" ForegroundText="light" BackgroundColor="#464646"/>
                </Application>
              </Applications>
              <Capabilities/>
            </Package>
        """.trimIndent()
        val wmManifest = xapManifest(platform = "8.1").replace("MainPage.xaml", "Pages/LoginPage.xaml")
        val dualXap = SamplePackageBuilder()
            .file("AppxManifest.xml", agHostStubAppx)
            .file("WMAppManifest.xml", wmManifest)
            .file("Contoso.dll", MinimalPe.image(0x014c, clrFlags = 1))
            .build()

        // SAF providers sometimes supply an extensionless document identifier.
        val info = success(dualXap, "document_1042", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(PackageFormat.XAP, info.format)
        assertEquals(FrameworkType.SILVERLIGHT, info.framework.type)
        assertEquals("Pages/LoginPage.xaml", info.entryPoint)
        assertEquals(listOf("ID_CAP_NETWORKING", "ID_CAP_LOCATION"), info.capabilities)

        // Standalone AGHost.exe .appx without RuntimeType attribute also classifies as Silverlight 8.1.
        val standaloneAgHostAppx = SamplePackageBuilder()
            .file("AppxManifest.xml", agHostStubAppx)
            .file("Contoso.dll", MinimalPe.image(0x014c, clrFlags = 1))
            .build()
        val appxInfo = success(standaloneAgHostAppx, "JabberWP.appx", org.lumiax.packages.binary.JvmPeBinaryAnalyzer).inspected.info
        assertEquals(PackageFormat.APPX, appxInfo.format)
        assertEquals(FrameworkType.SILVERLIGHT, appxInfo.framework.type)
    }
}
