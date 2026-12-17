package org.lumiax.apps

import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.compat.CompatibilityLevel
import org.lumiax.packages.PackageInspector
import org.lumiax.vfs.FileVirtualFileSystem
import org.lumiax.vfs.VirtualFileSystem
import org.lumiax.vfs.VirtualFileSystemException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

class ApplicationRepositoryTest {
    private val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-apps").toFile())
    private val database = PropertiesApplicationDatabase(vfs)
    private val analyzer = CompatibilityAnalyzer()
    private val icon = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    private var now = 1_000L

    private fun repository() = ApplicationRepository(vfs, database, PackageInspector(), analyzer, clock = { now++ })

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { output ->
            for ((name, content) in files) {
                output.putNextEntry(ZipEntry(name))
                output.write(content)
                output.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun xap(vararg extra: Pair<String, ByteArray>) = zip(
        "WMAppManifest.xml" to """
            <Deployment xmlns="http://schemas.microsoft.com/windowsphone/2009/deployment" AppPlatformVersion="8.0" RuntimeType="Silverlight">
              <App xmlns="" ProductID="{11111111-2222-3333-4444-555555555555}" Title="Contoso App" Version="1.2.0.0"
                   Genre="apps.normal" Publisher="Contoso Ltd" PublisherID="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}">
                <IconPath IsRelative="true" IsResource="false">Assets/ApplicationIcon.png</IconPath>
              </App>
            </Deployment>
        """.trimIndent().toByteArray(),
        "Assets/ApplicationIcon.png" to icon,
        *extra,
    )

    private fun desktopAppx() = zip(
        "AppxManifest.xml" to """
            <Package xmlns="http://schemas.microsoft.com/appx/2010/manifest">
              <Identity Name="Contoso.Desktop" Publisher="CN=Contoso" Version="1.0.0.0" ProcessorArchitecture="x64"/>
              <Properties><DisplayName>Contoso Desktop</DisplayName><PublisherDisplayName>Contoso</PublisherDisplayName><Logo>Assets/Logo.png</Logo></Properties>
              <Applications><Application Id="App" Executable="App.exe" EntryPoint="App.App"/></Applications>
            </Package>
        """.trimIndent().toByteArray(),
    )

    @Test
    fun `install stores the package, the icon and the database record`() {
        val result = repository().install(ByteArrayInputStream(xap()), "Contoso.xap") as InstallResult.Success

        assertEquals("Contoso App", result.application.title)
        assertEquals(CompatibilityLevel.PLANNED, result.report.level)
        assertTrue(vfs.exists(result.application.packagePath))
        assertArrayEquals(icon, vfs.read(result.application.iconPath!!))
        assertEquals(listOf("Contoso App"), repository().getAll().map { it.title })
        assertTrue(vfs.list("staging").isEmpty())
    }

    @Test
    fun `installing again replaces the previous installation`() {
        val repository = repository()
        repository.install(ByteArrayInputStream(xap()), "Contoso.xap")
        now += 5

        repository.install(ByteArrayInputStream(xap()), "Contoso.xap")

        assertEquals(1, repository.getAll().size)
        assertEquals(1, vfs.list("packages").size)
        assertEquals(1, vfs.list("packages").single().let { vfs.list("packages/$it") }.count { it.endsWith(".xap") })
    }

    @Test
    fun `failed extraction preserves the previous installation and registry`() {
        val repository = repository()
        val original = xap("Assets/Data.txt" to "old".toByteArray())
        val previous = (repository.install(ByteArrayInputStream(original), "Contoso.xap") as InstallResult.Success).application
        val oldDirectory = previous.packagePath.substringBeforeLast('/')
        val replacement = xap("Assets/Data.txt" to "new".toByteArray(), "Assets/Extra.txt" to ByteArray(40))
        val fileCountLimited = ApplicationRepository(vfs, database, PackageInspector(), analyzer,
            extractor = PackageExtractor(vfs, maxFiles = 3))

        val result = fileCountLimited.install(ByteArrayInputStream(replacement), "Contoso.xap")

        assertTrue((result as InstallResult.Failure).reason.contains("could not be extracted"))
        assertEquals(listOf(previous), repository.getAll())
        assertArrayEquals(original, vfs.read(previous.packagePath))
        assertArrayEquals(icon, vfs.read(previous.iconPath!!))
        assertEquals("old", String(vfs.read("$oldDirectory/files/Assets/Data.txt")))
        assertEquals(listOf(oldDirectory.substringAfterLast('/')), vfs.list("packages"))
        assertTrue(vfs.list("staging").isEmpty())
    }

    @Test
    fun `failed registry commit preserves the previous installation`() {
        val repository = repository()
        val original = xap()
        val previous = (repository.install(ByteArrayInputStream(original), "Contoso.xap") as InstallResult.Success).application
        val failingVfs = object : VirtualFileSystem by vfs {
            override fun move(from: String, to: String) {
                if (to == "registry/applications.properties") throw VirtualFileSystemException("Injected I/O failure")
                vfs.move(from, to)
            }
        }
        val failingRepository = ApplicationRepository(failingVfs, PropertiesApplicationDatabase(failingVfs), PackageInspector(), analyzer)
        val replacement = xap("Assets/Data.txt" to "new".toByteArray())

        val result = failingRepository.install(ByteArrayInputStream(replacement), "Contoso.xap")

        assertTrue(result is InstallResult.Failure)
        assertEquals(listOf(previous), repository.getAll())
        assertArrayEquals(original, vfs.read(previous.packagePath))
        assertArrayEquals(icon, vfs.read(previous.iconPath!!))
        assertEquals(1, vfs.list("packages").size)
        assertTrue(vfs.list("staging").isEmpty())
    }

    @Test
    fun `install extracts the package contents next to the package file`() {
        val repository = repository()
        val xap = zip(
            "WMAppManifest.xml" to "<Deployment><App /></Deployment>".toByteArray(),
            "Assets/MainPage.xaml" to "<Page/>".toByteArray(),
            "App.dll" to byteArrayOf(1, 2, 3),
        )

        val application = (repository.install(ByteArrayInputStream(xap), "Contoso.xap") as InstallResult.Success).application

        val directory = application.packagePath.substringBeforeLast('/')
        assertEquals("<Page/>", String(vfs.read("$directory/files/Assets/MainPage.xaml")))
        assertArrayEquals(byteArrayOf(1, 2, 3), vfs.read("$directory/files/App.dll"))
        assertEquals(listOf("Contoso.xap", "files"), vfs.list(directory).sorted())
    }

    @Test
    fun `package with an unsafe path is not installed`() {
        val result = repository().install(ByteArrayInputStream(xap("../escape.txt" to "x".toByteArray())), "Evil.xap")

        assertTrue((result as InstallResult.Failure).reason.contains("could not be extracted"))
        assertTrue(repository().getAll().isEmpty())
        assertFalse(vfs.exists("packages"))
    }

    @Test
    fun `package that is not for Windows Phone is rejected and leaves nothing behind`() {
        val result = repository().install(ByteArrayInputStream(desktopAppx()), "Contoso.appx")

        assertTrue((result as InstallResult.Failure).reason.contains("does not target Windows Phone"))
        assertFalse(vfs.exists("packages"))
        assertTrue(repository().getAll().isEmpty())
    }

    @Test
    fun `unreadable package is rejected`() {
        val result = repository().install(ByteArrayInputStream("not a package".toByteArray()), "Broken.xap")

        assertTrue((result as InstallResult.Failure).reason.contains("not a ZIP archive"))
    }

    @Test
    fun `uninstall removes the stored files and the record`() {
        val repository = repository()
        val installed = (repository.install(ByteArrayInputStream(xap()), "Contoso.xap") as InstallResult.Success).application

        repository.uninstall(installed.productId)

        assertTrue(repository.getAll().isEmpty())
        assertFalse(vfs.exists(installed.packagePath))
        assertFalse(vfs.exists(installed.iconPath!!))
    }

    @Test
    fun `database round-trips applications with non-ASCII titles`() {
        val application = InstalledApplication(
            productId = "{id}",
            title = "Ünïcodé 应用",
            publisher = "Publisher",
            version = "1.0",
            format = "XAP",
            framework = "Silverlight",
            architecture = "Any CPU",
            installedAtEpochMillis = 42L,
            packagePath = "packages/{id}/a.xap",
            iconPath = null,
        )

        database.save(application)
        database.save(application.copy(productId = "other", title = "Other", iconPath = "packages/other/icon.png"))

        assertEquals(listOf(application, application.copy(productId = "other", title = "Other", iconPath = "packages/other/icon.png")), database.load())

        database.delete("{id}")

        assertEquals(1, database.load().size)
        assertEquals("Other", database.load().single().title)
    }
}
