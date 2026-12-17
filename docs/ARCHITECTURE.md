# LumiaX architecture

## Principles

1. **Inspection is not execution.** A successful inspection reports facts about a package without running guest code. Only `RuntimeManager.canRun` (backed by `Runtime.canPackageRun` and `ApiCompatibilityDatabase`) can state that LumiaX can run an application.
2. **Honest compatibility layers.** Each Windows Phone API area has one entry in the API compatibility database (`docs/COMPATIBILITY.md` is the single authoritative reference). An area changes state only when code with tests backs it.
3. **Independent modules.** Core, runtime, emulator, and shell modules are plain Kotlin/JVM libraries tested without a device. Android-specific code (Compose UI, SAF, Android `MediaPlayer`, JNI) sits at the edges in `app` and `native/jni`.

## Module graph

```
app ─────────────┬─ core/package-manager ─ emulator/cpu
                 ├─ core/application-manager ─ core/virtual-filesystem
                 │                            └ core/compatibility ─ core/runtime-manager ─ runtimes/*
                 ├─ runtimes/silverlight ─────┬─ core/runtime-manager (CompatibilityDiagnostics, NativeInteropBridge)
                 │                            ├─ core/virtual-filesystem
                 │                            ├─ emulator/hardware
                 │                            └─ emulator/graphics
                 ├─ runtimes/native ──────────┬─ core/runtime-manager
                 │                            ├─ emulator/cpu (A32, Thumb/Thumb-2, VFPv3)
                 │                            └─ emulator/memory (PagedGuestMemory)
                 ├─ shell/lumia ──────────────┬─ core/virtual-filesystem
                 │                            ├─ core/runtime-manager
                 │                            └─ emulator/hardware
                 └─ native/jni ─ native/cpp-engine (CMake)
```

`core/runtime-manager` defines `Runtime`, `RuntimeManager`, `CompatibilityDiagnosticsCollector`, and `NativeInteropBridge`.

## Package inspection & transactional installation (`core/package-manager`, `core/application-manager`)

1. **`ZipArchiveReader`** streams packages once with bounded limits and truncation detection.
2. **Manifest & binary inspection**: `WMAppManifest.xml`, `AppxManifest.xml`, and `BundleManifest.xml` are parsed with XXE disabled; PE/COFF headers and ECMA-335 `AssemblyRef` rows are scanned via C++/JNI (`liblumiax_native`) on ARM64 or the pure-Kotlin `JvmPeBinaryAnalyzer` fallback.
3. **Transactional extraction (`PackageExtractor`)**:
   - Extracts every entry into an isolated sibling staging directory (`<target>.staging-<uuid>`).
   - Enforces path-traversal, drive-letter, alternate-data-stream, file-count, per-file, and remaining cumulative total-size limits during streaming.
   - Validates archive completeness (truncation check and optional package validator).
   - Atomically commits into the target path (preserving any existing installation via backup/restore) and rolls back completely on any failure.

## Silverlight runtime pipeline (`runtimes/silverlight`)

1. **ECMA-335 assembly & `.g.resources` loading (`CliAssemblyLoader`, `DotNetResourceReader`)**: Reads `#~`/`#-`, `#Strings`, `#US`, `#Blob`, `MethodSpec`, `NestedClass`, local signatures, EH clauses, and embedded `0xBEEFCACE` `.g.resources` XAML/string streams.
2. **Sandboxed CIL VM (`CilVirtualMachine`)**: Pure-Kotlin ECMA-335 interpreter with deterministic instruction and call-depth budgets, `ByRef` managed slots, struct ops (`ldobj`/`stobj`/`cpobj`), compiler prefixes (`volatile.`, `readonly.`, `tail.`, `unaligned.`, `sizeof`), typed `catch` + `finally` unwinding, and automatic `CompatibilityDiagnosticsCollector` reporting.
3. **Modular BCL & WP host (`SilverlightBclHost`, `BclCompatibilityLayer`)**: Organizes framework compatibility by subsystem — Reflection, LINQ (`Enumerable`), Threading/Async (`Task`, `TaskAwaiter`, `ThreadPool`, `Monitor`, `Interlocked`, `CancellationToken`), Streams/Encoding/JSON (`MemoryStream`, `StreamReader`/`Writer`, `DataContractJsonSerializer`), Core Types (`DateTime`, `TimeSpan`, `Guid`, `Regex`, `Array`, `HashSet`, `Queue`, `Stack`), and Windows Phone services (`DeviceStatus`, `NetworkInterface`, `VibrateController`).
4. **3-layer networking (`NetworkBridge`)**:
   - **Layer 1**: Selected WebClient event APIs with package capability and virtual OS permission checks. HttpClient Task/await is not supported.
   - **Layer 2**: Bounded background worker pool running HTTP(S) I/O off the UI/dispatcher thread, with cancellation of the actual transport call.
   - **Layer 3**: The owner dispatcher delivers one cancellation event for an explicitly cancelled WebClient request. Closing a session suppresses later callbacks.
5. **XAML & Compose rendering (`XamlParser`, `BindingEngine`, `SilverlightHostScreen`)**: Parses Metro theme resources, `{Binding}` / `DataTemplate` expansions, emits `UNSUPPORTED_XAML_ELEMENT` diagnostics for unrecognized controls, and surfaces categorized diagnostics in the host drawer.

## Native ARM & System Environment (`emulator/cpu`, `runtimes/native`, `shell/lumia`)

- **`emulator/cpu`**: Implements ARM32 (A32), 16-bit Thumb and 32-bit Thumb-2 (`ArmThumbDecoder` with `IT` blocks and T-bit interworking), and VFPv3 scalar floating-point (`ArmVfpUnit`: `S0`–`S31`/`D0`–`D15`, `FPSCR`).
- **`runtimes/native`**: Maps ARM PE32 images into `PagedGuestMemory` with W^X permissions, base relocations, IAT `SVC` thunks, and Win32/CRT stubs (`NativeProcess`). Full native application launching remains unimplemented (Phase 9).
- **`shell/lumia`**: Provides `WindowsPhoneSystemEnvironment` (virtual registry, system settings, toast/tile notifications, device profile, and sandboxed application storage roots).

## Storage layout (`core/virtual-filesystem`)

```
packages/<install id>/<file name>              unmodified package archive
packages/<install id>/files/                   transactionally extracted package contents
packages/<install id>/icon.<ext>               extracted icon
userdata/<product id>/isolated-storage/        per-app IsolatedStorageSettings & isolated files
appdata/<product id>/{Local,Roaming,Temp}State Windows Phone system environment app storage roots
registry/applications.properties               application database (UTF-8 properties, atomic rewrite)
staging/                                       packages being imported/installed
```
