package org.lumiax.app.importer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.lumiax.apps.ApplicationRepository
import org.lumiax.apps.PropertiesApplicationDatabase
import org.lumiax.compat.CompatibilityAnalyzer
import org.lumiax.packages.PackageInspector
import org.lumiax.vfs.FileVirtualFileSystem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory

@OptIn(ExperimentalCoroutinesApi::class)
class LumiaXViewModelTest {
    private val vfs = FileVirtualFileSystem(createTempDirectory("lumiax-vm").toFile())
    private val repository = ApplicationRepository(vfs, PropertiesApplicationDatabase(vfs), PackageInspector(), CompatibilityAnalyzer())
    private val imports = HashMap<String, ByteArray>()

    private fun viewModel() = LumiaXViewModel(
        applications = repository,
        inspector = PackageInspector(),
        compatibility = CompatibilityAnalyzer(),
        openStream = { handle ->
            imports[handle]?.let { ByteArrayInputStream(it) as InputStream }
        },
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun awaitIdle(viewModel: LumiaXViewModel) = runBlocking {
        while (viewModel.uiState.value.busy) delay(10)
    }

    private fun xap(withRunnablePage: Boolean = false): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("WMAppManifest.xml"))
            val tasksBlock = if (withRunnablePage) {
                "<Tasks><DefaultTask Name=\"_default\" NavigationPage=\"MainPage.xaml\"/></Tasks>"
            } else {
                ""
            }
            zip.write(
                """
                <Deployment xmlns="http://schemas.microsoft.com/windowsphone/2009/deployment" AppPlatformVersion="8.1" RuntimeType="Silverlight">
                  <App xmlns="" ProductID="{11111111-2222-3333-4444-555555555555}" Title="Contoso App" Version="1.2.0.0"
                       Genre="apps.normal" Publisher="Contoso Ltd" PublisherID="{aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee}">
                    $tasksBlock
                  </App>
                </Deployment>
                """.trimIndent().toByteArray(),
            )
            zip.closeEntry()
            if (withRunnablePage) {
                zip.putNextEntry(ZipEntry("MainPage.xaml"))
                zip.write(
                    """
                    <phone:PhoneApplicationPage xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                                                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                                                xmlns:phone="clr-namespace:Microsoft.Phone.Controls;assembly=Microsoft.Phone">
                      <StackPanel>
                        <TextBlock x:Name="WelcomeText" Text="Hello Windows Phone 8.1" />
                      </StackPanel>
                    </phone:PhoneApplicationPage>
                    """.trimIndent().toByteArray(),
                )
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun `importing a package opens the inspector without installing it`() {
        imports["doc:1"] = xap()
        val viewModel = viewModel()

        viewModel.import("doc:1", "Contoso.xap")
        awaitIdle(viewModel)

        val state = viewModel.uiState.value
        assertEquals("Contoso App", state.inspection?.info?.identity?.title)
        assertEquals(false, state.inspection?.installed)
        assertTrue(state.applications.isEmpty())
        assertNull(state.message)
    }

    @Test
    fun `unreadable document reports a message`() {
        val viewModel = viewModel()

        viewModel.import("doc:missing", "Contoso.xap")
        awaitIdle(viewModel)

        assertTrue(viewModel.uiState.value.message!!.contains("could not be opened"))
        assertNull(viewModel.uiState.value.inspection)
    }

    @Test
    fun `installing an imported package adds it to the installed list`() {
        imports["doc:1"] = xap()
        val viewModel = viewModel()
        viewModel.import("doc:1", "Contoso.xap")
        awaitIdle(viewModel)

        viewModel.installPending()
        awaitIdle(viewModel)

        val state = viewModel.uiState.value
        assertEquals(listOf("Contoso App"), state.applications.map { it.title })
        assertEquals(true, state.inspection?.installed)
        assertNotNull(state.message)
    }

    @Test
    fun `closing the inspector discards the staged import`() {
        imports["doc:1"] = xap()
        val viewModel = viewModel()
        viewModel.import("doc:1", "Contoso.xap")
        awaitIdle(viewModel)

        viewModel.closeInspector()
        viewModel.installPending()
        awaitIdle(viewModel)

        assertNull(viewModel.uiState.value.inspection)
        assertTrue(viewModel.uiState.value.applications.isEmpty())
    }

    @Test
    fun `installed silverlight package can be launched and closed from view model`() {
        imports["doc:runnable"] = xap(withRunnablePage = true)
        val viewModel = viewModel()
        viewModel.import("doc:runnable", "Contoso.xap")
        awaitIdle(viewModel)
        assertEquals(true, viewModel.uiState.value.inspection?.canRun)

        viewModel.installPending()
        awaitIdle(viewModel)

        viewModel.launchCurrent()
        awaitIdle(viewModel)

        val running = viewModel.uiState.value.runningSession
        assertNotNull(running)
        assertEquals("Contoso App", running?.appTitle)
        assertEquals("Hello Windows Phone 8.1", running?.rootNode?.children?.firstOrNull()?.children?.firstOrNull()?.text)

        viewModel.onGuestBack()
        assertNull(viewModel.uiState.value.runningSession)
    }
}
