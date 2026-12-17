package org.lumiax.runtimes.silverlight.xaml

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLifetimeHandlersTest {
    @Test
    fun readsLifetimeHandlerNamesFromApplicationLifetimeObjects() {
        val xaml = """
            <Application x:Class="Sample.App"
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"
                xmlns:shell="clr-namespace:Microsoft.Phone.Shell;assembly=Microsoft.Phone">
                <Application.ApplicationLifetimeObjects>
                    <shell:PhoneApplicationService
                        Launching="Application_Launching" Closing="Application_Closing"
                        Activated="Application_Activated" Deactivated="Application_Deactivated"/>
                </Application.ApplicationLifetimeObjects>
            </Application>
        """.trimIndent()

        assertEquals(
            mapOf(
                "Launching" to "Application_Launching",
                "Closing" to "Application_Closing",
                "Activated" to "Application_Activated",
                "Deactivated" to "Application_Deactivated",
            ),
            XamlParser.parseLifetimeHandlers(xaml),
        )
    }

    @Test
    fun applicationWithoutLifetimeObjectsDeclaresNoHandlers() {
        val xaml = """
            <Application x:Class="Sample.App"
                xmlns="http://schemas.microsoft.com/winfx/2006/xaml/presentation"
                xmlns:x="http://schemas.microsoft.com/winfx/2006/xaml"/>
        """.trimIndent()

        assertEquals(emptyMap<String, String>(), XamlParser.parseLifetimeHandlers(xaml))
    }
}
