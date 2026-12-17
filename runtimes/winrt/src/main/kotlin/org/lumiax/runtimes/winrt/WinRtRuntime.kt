package org.lumiax.runtimes.winrt

import org.lumiax.packages.FrameworkType
import org.lumiax.runtime.Runtime
import org.lumiax.runtime.RuntimeState

/**
 * Windows Runtime (Windows Phone 8.1 Store) host.
 *
 * Phases 2–3 provide the ECMA-335 `.winmd` metadata reader, COM/WinRT ABI
 * (`IUnknown`, `IInspectable`, `IActivationFactory`, `GUID`/PIID, `HSTRING`, `HRESULT`),
 * managed and native `InProcessServer` component activation, `CoreApplication`
 * multi-entry lifecycle with `SuspendingDeferral`, `CoreDispatcher`, async state
 * machines, WinRT XAML control/binding host, and `LumiaVirtualOs` service projections.
 */
object WinRtRuntime : Runtime {
    override val id = "winrt"
    override val displayName = "Windows Runtime for Windows Phone 8.1"
    override val frameworks = setOf(FrameworkType.WINRT)
    override val state = RuntimeState.EXPERIMENTAL
    override val statusMessage =
        "Experimental WinRT 8.1 runtime (Phases 2–3): WinMD metadata reader, COM/WinRT ABI, managed/native " +
            "component activation, CoreApplication lifecycle, CoreDispatcher, async operations, XAML binding, " +
            "and LumiaVirtualOs storage/network/notification/media/hardware projections."
}
