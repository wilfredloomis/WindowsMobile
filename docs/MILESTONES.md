# Milestones

Each milestone lists what was delivered, how it is verified, and what remains outside its scope. For the current single authoritative compatibility matrix, see [docs/COMPATIBILITY.md](COMPATIBILITY.md).

## v0.1 — Package inspector

- Android Studio project (Gradle 8.11.1, AGP 8.9.2, Kotlin 2.1.20, Compose BOM 2025.03.01, CMake 3.22.1, NDK).
- SAF package import, bounded ZIP reading, `WMAppManifest.xml`/`AppxManifest.xml`/`BundleManifest.xml` parsing, C++/JNI PE/COFF architecture detection, icon extraction, virtual filesystem install/uninstall, and Compose inspector UI.

## v0.2 — Package extraction & Experimental Silverlight MVP (Phases 5–6)

- Safe package extraction (`PackageExtractor`), ECMA-335 `AssemblyRef` inspection (C++ + Kotlin fallback), Silverlight hosting contracts (`Lifecycle`, `Dispatcher`, `NavigationService`, `VfsIsolatedStorage`), ECMA-335 `CliAssemblyLoader`, sandboxed `CilVirtualMachine`, `XamlParser`, and Jetpack Compose `SilverlightHostScreen`.

## v0.3 — Phase 7 Windows Phone .NET APIs

- `BindingEngine` (`{Binding}` & `DataTemplate` expansion), `NetworkBridge` (`WebClient`/`HttpClient`), `LauncherBridge` (`Microsoft.Phone.Tasks`), and `MediaPlayerBridge` wired to `AndroidGuestMediaBackend` (`android.media.MediaPlayer`) in the Android app layer.

## v0.4 — Runtime Hardening, Diagnostics, Thumb-2/VFP & System Environment

Delivered:

- **3-layer off-thread networking & real cancellation (`NetworkBridge`)**: Separated guest API interception, background worker-pool HTTP execution (`ExecutorService`), and dispatcher-based callback delivery so network I/O never blocks the Android UI thread; `cancelAsync()` and `cancelAll()` now abort in-flight `HttpURLConnection` requests and suppress callback delivery.
- **Transactional package extraction (`PackageExtractor`)**: Extracts into an isolated staging directory, validates every entry (path traversal, file count, per-file and cumulative total size limits) and the complete archive, atomically commits to the target directory, and rolls back completely on any failure (preserving any prior installation).
- **CIL VM correctness & systematic BCL compatibility layer (`CilVirtualMachine`, `BclCompatibilityLayer`, `SilverlightBclHost`)**: Added missing struct/prefix/overflow opcodes (`ldobj`, `stobj`, `cpobj`, `volatile.`, `readonly.`, `tail.`, `unaligned.`, `sizeof`, `conv.ovf.*`, unsigned `*.ovf.un`), typed `catch` clause matching, and a modular BCL layer covering Reflection, LINQ (`Enumerable`), Threading/Async (`Task`, `TaskAwaiter`, `ThreadPool`, `Monitor`, `Interlocked`, `CancellationToken`), Streams/Encoding/JSON (`MemoryStream`, `StreamReader`/`Writer`, `DataContractJsonSerializer`), `DateTime`/`TimeSpan`/`Guid`/`Regex`/`Array`/`HashSet`/`Queue`/`Stack`, and Windows Phone `DeviceStatus`/`NetworkInterface`/`VibrateController`.
- **Automatic structured compatibility diagnostics (`CompatibilityDiagnosticsCollector`)**: Automatically classifies missing assemblies, types, methods, unsupported IL instructions, unsupported XAML elements, missing native dependencies, and unsupported OS services across Silverlight, native, and WinRT layers.
- **Thumb / Thumb-2 & VFPv3 CPU emulation (`ArmCpu`, `ArmThumbDecoder`, `ArmVfpUnit`) + expanded Win32/CRT stubs (`NativeProcess`)**: Added 16-bit Thumb, 32-bit Thumb-2 (including `IT` blocks and T-bit interworking), VFPv3 scalar single/double floating-point (`S0`–`S31`/`D0`–`D15`, `FPSCR`, `VLDR`/`VSTR`/`VMOV`/`VADD`/`VSUB`/`VMUL`/`VDIV`/`VCMP`/`VMRS`/`VCVT`), and additional Win32/CRT stubs (`Tls*`, `CreateEvent`/`SetEvent`/`WaitForSingleObject`, `malloc`/`free`, `wcslen`). **Native application launching remains unimplemented.**
- **Windows Phone system environment (`:shell:lumia`) & WinRT 8.1 foundation (`:runtimes:winrt`)**: Created the `:shell:lumia` module (`VirtualRegistry`, `SystemSettings`, notifications, live tiles, device info, app storage roots) and `WinRtActivationRegistry` for Phase 8 diagnostics.
- **Build hygiene**: Restored executable permissions on `gradlew` and unified all documentation under a single authoritative compatibility status.

## Remaining Roadmap (Phases 8–14)

- **Phase 8**: Complete WinRT 8.1 runtime (`AppxManifest` entry points, `.winmd` projection, WinRT XAML, async projection).
- **Phase 9**: Complete native ARM execution (full CP15/system instructions, threading/synchronization, native application lifecycle & launcher).
- **Phase 10**: Windows Phone API compatibility expansion.
- **Phase 11**: Virtual hardware and device services expansion (sensors, camera, GPS, audio).
- **Phase 12**: Windows Phone shell and system services integration.
- **Phase 13**: Application lifecycle and multitasking (tombstoning, fast app resume, background agents).
- **Phase 14**: Broad real-world Windows Phone application compatibility testing.

## v0.5 — Correctness, Synchronization, Guest Heap & Compatibility Lab
- Fixed all CIL `conv.ovf.*` / `conv.ovf.*.un` and checked overflow arithmetic opcodes to raise `System.OverflowException`.
- Added fixture coverage for selected CIL filters, nested `finally` chains, and throws inside `finally`; full exception conformance remains open.
- Replaced simulated Win32 wait/heap stubs with real `Win32Event`, `Win32CriticalSection`, and coalescing `GuestHeapAllocator` + `VirtualFree` page unmapping.
- Added unified `LumiaVirtualOs` service contract, `CompatibilityLab` automated harness with version diffing, and `ArmConformanceSuiteTest`.

## 0.6-dev: Runtime Integrity & Unified Guest OS

- Split Compatibility Lab's observed probe result from static eligibility. Untested networking is skipped; a crash reports failure.
- Added the bounded local runtime trace and playback of captured records. This is not guest replay.
- Coordinated event and thread-handle waits; hardened heap ownership, allocation arithmetic and zero-initialization. Added a bounded, non-executable guest virtual-memory arena.
- Connected the native interpreter's diagnostics to `LumiaVirtualOs`. Native storage, network and hardware API routing and native package launching are not implemented.
- Restored per-WebClient cancellation and owner-thread delivery, fixed compilation, and built the Android debug APK. See [release notes](RELEASE_NOTES.md) for checks and limits.
