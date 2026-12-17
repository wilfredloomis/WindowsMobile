# LumiaX

Android-only Windows Phone 8.1 application compatibility environment (XAP and APPX), built with Kotlin, Jetpack Compose, the Android NDK, and a C++ engine.

**Current source: 0.6.5-dev, Silverlight 8.1 StreamSocket + STARTTLS networking, System.Data.Linq, DataTemplate/IValueConverter bindings, and AGHost dual-manifest support.** Based on the 0.6.4-dev codebase. LumiaX imports, inspects and transactionally installs supported packages. Its experimental Silverlight host includes CIL, XAML (`DataTemplate`, `IValueConverter`, `ObservableCollection`), multi-page navigation (`RemoveBackEntry`, `NavigationMode`), isolated storage + JSON-backed `System.Data.Linq.DataContext`, WebClient/HTTP, TCP + `STARTTLS` `StreamSocket` networking, and runtime diagnostics, and has been empirically exercised against genuine third-party Windows Phone 8.0/8.1 Silverlight `.xap` packages (including full end-to-end XMPP `STARTTLS` + `SASL PLAIN` login, roster, and live chat in `JabberWP`). For current limits and verification, see [Compatibility](docs/COMPATIBILITY.md) and [Release notes](docs/RELEASE_NOTES.md). This tree also carries the failed-page state and generic method-lookup diagnostics update; see [its note](docs/RELEASE_0_6_5_DEV_PAGE_FAILURE_DIAGNOSTICS.md).

**Important scope note:** LumiaX is an experimental application compatibility environment, not yet a full Windows Phone emulator. Silverlight, WinRT 8.1 (`.appx`), and XNA 4.0 (`.xap`) runtimes now share a unified native ARMv7-A/Thumb-2/VFPv3/NEON dependency and execution infrastructure alongside the managed CIL virtual machine, though third-party native-heavy WinRT and XNA packages remain experimental and require per-package validation.

## Requirements

- Android Studio (Ladybug 2024.2 or newer recommended) with an Android SDK containing **Platform 35** and **Build-Tools 35**
- JDK 17 or JDK 21 (Kotlin targets JVM 17)
- Android NDK 27.2.12479018 (r27c) and CMake 3.22.1
- A device or emulator with Android 10 (API 29) or newer (`liblumiax_native.so` targets `arm64-v8a`, with a pure-Kotlin PE/CLI fallback on other ABIs)

## Build

```bash
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew test                          # JVM unit tests across every core, runtime, emulator, shell, and app module
./gradlew connectedDebugAndroidTest     # instrumented tests (device or emulator required)
```

Windows: use `gradlew.bat` instead of `./gradlew`.

### Native engine on the host

The C++ engine can be built and tested without Android:

```bash
cd native/cpp-engine
cmake -B build && cmake --build build && ctest --test-dir build
```

## Project layout

```
app/                       Android application: Compose UI, Silverlight XAML host screen, Android MediaPlayer backend, SAF import
core/package-manager       ZIP reading, WMAppManifest/AppxManifest/BundleManifest parsing, JVM PE/CLI fallback
core/compatibility         API compatibility database and compatibility reports
core/application-manager   Transactional package extraction (staging/commit/rollback), install/uninstall, application database
core/runtime-manager       Runtime registry and automatic structured compatibility diagnostics
core/virtual-filesystem    Path-safe virtual storage
runtimes/silverlight       ECMA-335 PE/CLI loader, .g.resources unpacker, CIL VM, modular BCL + System.Data.Linq host, XAML parser/DataTemplate engine, NetworkBridge + StreamSocket STARTTLS bridge, launchers, media
runtimes/native            Shared native PE32 loader, NativeDependencyService, NativeProcess (TEB/PEB), Win32/CRT/COM/DirectX/VC12 ABI bridges
runtimes/winrt             WinRT 8.1 WinMD metadata, ABI/HSTRING/IInspectable, CoreApplication persistent lifecycle, XAML/Frame runtime
runtimes/xna               XNA Framework 4.0 game loop, GraphicsDevice/SpriteBatch/XNB content, audio/touch, and CIL Game host bridge
emulator/cpu               ARM32 (A32), Thumb / Thumb-2 (T16/T32), VFPv3-D32, and NEON/SIMD interpreter
emulator/memory            Paged guest memory with W^X page permissions and heap allocator
emulator/graphics          Virtual display surface
emulator/hardware          Capability-gated virtual hardware bus (network, GPS, accelerometer, vibration, device profile)
shell/lumia                Windows Phone system environment (virtual registry, system settings, notifications, live tiles, app storage)
native/cpp-engine          C++ PE/COFF header scanner + CLI AssemblyRef metadata reader with host tests
native/jni                 JNI bridge (PE scan, AssemblyRef reader, W^X execution probe)
tests/fixtures             First-party C#/.NET CIL and WP 8.1 Silverlight counter test fixtures
docs/                      Architecture, authoritative compatibility status, and milestones
```

## Legal

LumiaX contains no Microsoft code, firmware, or runtime components. Windows Phone application packages remain the property of their publishers.

Documentation: [Architecture](docs/ARCHITECTURE.md), [Compatibility status](docs/COMPATIBILITY.md), [Milestones](docs/MILESTONES.md).

## Runtime trace

Run Compatibility Lab from the inspector to see the local trace under the report. It describes the probe, not a full app session. The app keeps at most 80 events for that report; the programmatic recorder defaults to 512 and supports up to 4,096. Instruction-level entries are opt-in. See [trace schema and scope](docs/RUNTIME_TRACE.md).
