package org.lumiax.runtimes.native

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeApiSetResolverTest {

    @Test
    fun `normalizes Windows Phone 8_1 API-set and CRT DLLs to canonical host modules`() {
        assertEquals("kernelbase", NativeApiSetResolver.canonicalModuleName("api-ms-win-core-synch-l1-2-0.dll"))
        assertEquals("kernelbase", NativeApiSetResolver.canonicalModuleName("API-MS-WIN-CORE-HEAP-L1-2-0.DLL"))
        assertEquals("ucrtbase", NativeApiSetResolver.canonicalModuleName("api-ms-win-crt-heap-l1-1-0.dll"))
        assertEquals("ucrtbase", NativeApiSetResolver.canonicalModuleName("MSVCR110.dll"))
        assertTrue(NativeApiSetResolver.isHostProvidedModule("api-ms-win-core-processthreads-l1-1-2.dll"))
        assertFalse(NativeApiSetResolver.isHostProvidedModule("ThirdPartyCodec.dll"))
    }

    @Test
    fun `auditDependencies flags missing third-party DLLs while resolving loaded modules`() {
        val audit = NativeApiSetResolver.auditDependencies(
            importedDlls = listOf(
                "api-ms-win-core-synch-l1-2-0.dll",
                "msvcr120.dll",
                "MyCompanion.dll",
                "MissingVendor.dll",
            ),
            loadedModuleNames = setOf("MyCompanion.dll"),
        )
        assertEquals("kernelbase.dll", audit.apiSetMappings["api-ms-win-core-synch-l1-2-0.dll"])
        assertEquals("ucrtbase.dll", audit.apiSetMappings["msvcr120.dll"])
        assertEquals(setOf("MissingVendor.dll"), audit.unresolvedModules)
    }
}
