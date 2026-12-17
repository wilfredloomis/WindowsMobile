# LumiaX `0.6.5-dev fix18` — Root-Cause Analysis, Fixes & Honest Limitations

## Scope Disclosure

The proprietary UC Browser `.xap` archive is **not** bundled in the LumiaX repository (see `tests/samples/real/README.md`). Accordingly, proprietary `UCMainPage.xaml` bytes and UC Browser's binary assemblies could not be directly executed or inspected in this workspace. Every root cause documented below was verified directly in the `0.6.5-dev fix17` source code and explains why browser-centric Silverlight applications (including UC Browser) start up yet display a blank or partially blank interface.

---

## 1. Root-Cause Report: Why Browser-Centric Silverlight Interfaces Render Blank

1. **`<WebBrowser Source="..."/>` misrouted to `imageSource` (`XamlParser.kt`)**
   - In `fix17`, `"Source"` in `XamlParser.kt` unconditionally assigned `node.imageSource = value` regardless of element tag.
   - `<phone:WebBrowser Source="..."/>` and `<WebView Source="..."/>` therefore left `node.navigateUri == null`, causing `SilverlightHostScreen` to render an empty `"WebBrowser ready (no URL loaded)"` placeholder box instead of loading the initial URL.

2. **Unbounded scroll root & broken `Grid` layout (`SilverlightHostScreen.kt`)**
   - The root host viewport wrapped every page in a vertically scrollable `Column`, which strips bounded height constraints (`Constraints.Infinity`) from child `Grid`s and `WebBrowser` views.
   - `RenderGrid` ignored `GridTrackLength.Star` (`Height="*"`) on `RowDefinitions`, collapsing star-sized main content rows (such as a browser viewport below an address bar) or letting them size to zero/fallback height.
   - Multiple children placed in the same `(Grid.Row, Grid.Column)` cell were stacked vertically inside a `Column` instead of layered in a `Box` sorted by `Canvas.ZIndex`, breaking toolbars, overlays, and tab bars.

3. **Non-scrolling `ScrollViewer` & missing essential controls (`SilverlightHostScreen.kt`, `XamlParser.kt`)**
   - `ScrollViewer` was grouped with `Border` and `ContentPresenter` into a plain non-scrolling `Column`.
   - Common Silverlight/WP8.1 controls (`Popup`, `Flyout`, `MenuFlyout`, `ContentDialog`, `Separator`, `DatePicker`, `TimePicker`, `RichTextBox`, `Hyperlink`, `FlipView`, `VirtualizingStackPanel`, `RelativePanel`, `ItemsPresenter`, `Frame`) were missing from `STANDARD_TAGS` or unrendered.

4. **Unexpanded `ControlTemplate`s and no-op `VisualStateManager.GoToState` (`XamlParser.kt`, `BclCompatibilityLayer.kt`)**
   - `Style` setters with `Property="Template"` were ignored, `{TemplateBinding}` was not substituted, and `VisualStateManager.VisualStateGroups` was not parsed.
   - `BclCompatibilityLayer` implemented `VisualStateManager.GoToState` as a no-op returning `1`, so apps that toggle UI panels, loading overlays, or address-bar states via visual states never updated the visual tree.

5. **Incomplete `WebBrowser` BCL contract (`SilverlightBclHost.kt`, `SilverlightHostScreen.kt`)**
   - `CanGoBack` and `CanGoForward` were hardcoded to `0`, `GoBack()`/`GoForward()` were no-ops, `InvokeScript()` returned `""`, and none of the lifecycle events (`Navigating`, `Navigated`, `LoadCompleted`, `NavigationFailed`, `ScriptNotify`) were wired back from Android `WebView` to guest CIL handlers.

6. **A32 NEON silent failure & stale `ArmInstructionScanner` (`ArmCpu.kt`, `ArmVfpUnit.kt`, `ArmInstructionScanner.kt`)**
   - In A32 mode, `ArmCpu.kt` ignored a `false` return from `vfp.tryExecuteNeon` / `tryExecuteNeonLoadStore` instead of raising `ArmEmulationException`, silently skipping unimplemented NEON instructions.
   - `ArmInstructionScanner.kt` blindly flagged all Thumb-2 `0xEFxx`/`0xFFxx` and `0xF900` instructions as unsupported even when implemented in `ArmVfpUnit.kt`, while `ArmVfpUnit.kt` itself lacked common NEON instructions (`VDUP`, immediate shifts, `VEXT`, `VREV`, `VZIP`/`VUZP`/`VTRN`, `VCVT`, single-lane/interleaved `VLD1`/`VST1`/`VLD2`/`VST2`/`VLD4`/`VST4`).

7. **Overly optimistic Compatibility Lab grading (`CompatibilityLab.kt`, `DeepCompatibilityLab.kt`)**
   - `CompatibilityLab` only reported 7 coarse checks, conflated XAML parsing (`rootNode != null`) with XAML rendering, and omitted control functionality and workflow verification.
   - `DeepCompatibilityLab` upgraded `nativeDependencies` to `PASS` and `overall` to `PASSED_PROBE` whenever `activationFailures.isEmpty()`, even when `activatedNativeClasses` was empty (zero native code executed) and `armInstructionScans` flagged unsupported ARM instructions.

---

## 2. Summary of Code Fixes (`fix18`)

- **Phase 2 (XAML Parsing, Layout, Templates & Diagnostics)**:
  - `XamlModels.kt`, `XamlParser.kt`, `BclCompatibilityLayer.kt`, `SilverlightAppSession.kt`, `SilverlightHostScreen.kt`.
  - Fixed `WebBrowser`/`WebView` `Source` parsing; implemented `Grid` star rows + Z-ordered `Box` cell overlays + bounded root viewport; made `ScrollViewer` scroll; added `Canvas.ZIndex`, `RenderTransform`/`TranslateTransform`, `MinWidth`/`MinHeight`/`MaxWidth`/`MaxHeight`; expanded `STANDARD_TAGS` and Compose renderers; implemented `Style` `ControlTemplate` + `{TemplateBinding}` + `<ContentPresenter/>`; wired `VisualStateManager.VisualStateGroups` and `GoToState`; added unsupported-property diagnostics.
- **Phase 3 (Browser Engine & Android `WebView` Backend)**:
  - New `WebBrowserBridge.kt`; updated `SilverlightBclHost.kt`, `SilverlightAppSession.kt`, `LumiaXViewModel.kt`, `LumiaXApp.kt`, `SilverlightHostScreen.kt`.
  - Full Silverlight `WebBrowser` contract (`Navigate`, `NavigateToString`, `SaveToString`, `CanGoBack`/`CanGoForward`, `GoBack`/`GoForward`, `IsScriptEnabled`, `InvokeScript`, cancellable `Navigating`, `Navigated`, `LoadCompleted`, `NavigationFailed`, `ScriptNotify`) bridged to Android `WebView` (`WebViewClient` + `window.external.notify` JS interface).
- **Phase 4 (ARM NEON & Scanner Sync)**:
  - `ArmCpu.kt`, `ArmVfpUnit.kt`, `ArmInstructionScanner.kt`.
  - Fixed A32 NEON unhandled-opcode exception; implemented broad ARM NEON data-processing and load/store instructions; exported exact `isNeonSupported`/`isNeonLoadStoreSupported` predicates consumed by `ArmInstructionScanner`.
- **Phase 5 (Honest 12-Stage Compatibility Reporting)**:
  - `CompatibilityLab.kt`, `DeepCompatibilityLab.kt`, `SilverlightCompatibilityProbe.kt`.
  - Separated all 12 stages in text and JSON output; startup probes never claim `Complete Application Workflow: PASS`; native dependency resolution is strictly separated from native module loading and native instruction execution.
- **Phase 6 (Automated Tests)**:
  - `ArmNeonInstructionTest.kt` (5 tests)
  - `HonestCompatibilityAndScannerTest.kt` (4 tests)
  - `SilverlightBrowserAndXamlFix18Test.kt` (4 tests, including a complete multi-page Silverlight browser test app)

---

## 3. Honest List of Remaining Limitations

1. **UC Browser proprietary `.xap` not executed here**: Without the proprietary UC Browser `.xap` binary, its exact `UCMainPage.xaml` custom controls and any proprietary native ARM browser engine DLLs (e.g., U3/Blink/WebKit cores) have **not** been empirically verified end to end. If UC Browser renders pages through a proprietary native C++ rendering engine rather than `Microsoft.Phone.Controls.WebBrowser`, Android `WebView` will not substitute for that native engine.
2. **Android `:app` & `:native:jni` modules were not compiled in this VM**: The sandbox VM has no Android SDK/NDK installed, so all pure-JVM modules (`:emulator:*`, `:core:*`, `:runtimes:*`, `:shell:lumia`) were compiled and tested on JVM, while `:app` (`SilverlightHostScreen.kt`, `LumiaXViewModel.kt`, `LumiaXApp.kt`) must be verified in Android Studio / Cloud Build Engine.
3. **Async JavaScript return values**: Android `WebView.evaluateJavascript` is asynchronous, whereas Silverlight's `WebBrowser.InvokeScript` is synchronous; host script execution is queued to Android `WebView` while guest synchronous return values remain limited unless supplied by a synchronous evaluator hook.
4. **Remaining ARM NEON & Win32/Direct3D gaps**: Niche NEON instructions (`VTBL`/`VTBX`, polynomial/saturating multiply-accumulate, `VLD3`/`VST3`), full Win32 UI/Direct3D 11 native rendering, and native app launch remain unimplemented.
5. **Pre-existing baseline test failures in untouched modules**: Pre-existing test failures in `:core:package-manager` (2), `:runtimes:native` (2), `:runtimes:silverlight` (3), `:runtimes:winrt` (2), and `:runtimes:xna:compileTestKotlin` exist in the `fix17` baseline and were not fabricated or hidden.

---

## Addendum (fix19 candidate): Metro Tube+ "Page failed to load"

- `DataLinqCompatibility.kt`: `LambdaExpression.get_Body` (plus `get_Parameters`, `get_Left/Right/Operand/Expression/Object/Arguments/Value/Member/Method/NodeType/Name`, `ToString`) now implemented, and `Func<..>.Invoke` on the object returned by `Compile()` evaluates the lambda instead of falling through to the "Unimplemented API stubbed" path. `Multiply`/`Divide` now evaluate.
- `XamlParser.kt` / `XamlModels.kt` / `SilverlightAppSession.kt`: `PhoneApplicationPage BackKeyPress="Handler"` is parsed and invoked from `pressBack()`; ad-SDK elements (`GoogleAds:AdView`, AdDuplex, InMobi, MobFox) and their `Format`/`AdUnitID` properties are accepted as inert placeholders rather than reported as unsupported.
- Not addressed: missing WinRT classes `StorageDeleteOption`, `DefaultOverloadAttribute`, `DatagramSocket` (only used by Google.Apis / GoogleAds / MyToolkit; not on the startup path observed in the trace).
- Not compiled here (no Kotlin/Gradle toolchain in this environment): build with `./gradlew :runtimes:silverlight:test`.

### fix19 follow-up (Metro Tube+ now reaches MainPage)
- Implemented `Buffer.BlockCopy`, `Enum.TryParse<T>` (generic arguments of a MethodSpec are now decoded and passed to host calls via `GenericCallContext`), `ProgressIndicator` get/set + `SystemTray.Get/SetProgressIndicator`, `TextReader`/`StringReader` (`ReadToEnd`/`Read`/`Peek`), `XamlReader.Load`, and `x:ClassModifier`/`FieldModifier`.
- Guest structs stored into a `List<T>` are now copied (value semantics); previously Json.NET's `_currentPosition` aliased entries of its position stack.
