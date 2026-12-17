# LumiaX `0.6.5-dev fix20` — Tube HD (Telerik + Blend shapes)

Triggered by a Compatibility Lab report and screenshot for *Tube HD – Best Client for Youtube* (`YouTubeWP.dll`, Telerik, GoogleAds,
AdDuplex): the app reaches `/MainPage.xaml` but reports `Unsupported XAML element: 4` and an `Application_Launching` note.

## Changes
- **Blend shapes** — `BlockArrow` and `RegularPolygon` (Microsoft.Expression.Shapes) are now recognised and drawn.
  `XamlNode.shapeProps` keeps `Orientation`, `ArrowheadAngle`, `PointCount`/`Sides`, `InnerRadius`, `StartAngle`, `EndAngle`,
  `ArcThickness`; geometry lives in `xaml/ShapeGeometry.kt` (JVM-testable) and `SilverlightHostScreen` draws it with a Compose `Canvas`.
  As in Silverlight, a shape with no `Fill`/`Stroke` draws nothing.
- **Telerik overlays** — `RadModalWindow`, `RadBusyIndicator`, `BusyIndicatorAnimation`, … in a `Telerik` namespace are no longer
  reported as unsupported; they stay hidden until `IsOpen`/`IsRunning`/`IsBusy`. They are intentionally *not* added to
  `STANDARD_TAGS`, so a guest `UserControl` with the same name is still expanded, and unrelated unknown elements are still reported.
  Their real visual tree (`Themes/Generic.xaml`) is still not instantiated.
- **Null-field faults** — static fields of guest struct type are now zero-initialised structs with their own fields
  (`CilVirtualMachine.defaultStaticValue`); `IsolatedStorageSettings.TryGetValue<T>` on a missing key now yields `default(T)`
  (zeroed struct / `0`) instead of `null` for value types; `ldfld`/`stfld` null faults now append
  `[recent host calls: …]` so the next report shows what the guest did just before.
- **Store licensing** — `Windows.ApplicationModel.Store.LicenseInformation` / `ProductLicense` (active, not trial) in the BCL host and the
  WinRT activation registry; `Windows.Foundation.Metadata.*Attribute` types are no longer listed as missing runtime classes.

## Not confirmed / not done
- **`PreviousRunDate` NullReferenceException (Telerik `ApplicationUsageHelper::UpdateDataOnInit` IL_72)**: the Tube HD `.xap` is not in the
  repository, so the exact null receiver was not reproduced. The two defects above are plausible causes; if the note persists, its text now
  includes the recent host calls. The error is non-fatal (the launching handler fails, the page still loads).
- `Windows.Security.Authentication.OnlineId.*` (only referenced by `Microsoft.Advertising.Mobile.dll`) are still reported missing.
- The white grid lines in the screenshot were not attributed to a specific element without the XAML.
- `:app` (`SilverlightHostScreen.kt`) was not compiled here (no Android SDK).

## Verification
Gradle could not resolve plugins offline, so the JVM modules and the Silverlight tests were compiled with the Kotlin 2.0.21 compiler
bundled in Gradle (okhttp replaced by a stub) and run with JUnit: 91 tests, 7 new (`TubeHdFix20Test`, all pass). The same 5 tests fail
before and after (2 `SilverlightCompatibilityLabIntegrationTest`, 2 `Silverlight065FeaturesTest`, and `Phase7BridgesTest` HTTP stall, which
needs real okhttp). Run `./gradlew :runtimes:silverlight:test` to confirm with the real toolchain.

## fix20 follow-up (second device report)
- Tube HD now reports XAML Parsing/Rendering `PASS`. Its `PreviousRunDate` fault carried the host-call trail
  `FileExists > Activator::CreateInstance > … > MemberwiseClone`: `Activator.CreateInstance<T>()` ignored `T` and returned a plain
  `System.Object`, so a following `as ApplicationUsageData` (`isinst`) produced null. It now instantiates the generic argument.
- `ScrollBar` and Telerik `RadModalWindow` `IsClosedOnBackButton`/`IsClosedOnOutsideTap` (and similar) are accepted.
- `Guest exception thrown:` now includes the exception type (Metro Tube+ showed only `Type`, which is the `ArgumentOutOfRangeException`
  parameter name raised by `Newtonsoft.Json.JsonPosition.CalculateLength` — a JSON error whose path could not be built; the underlying
  JSON/HTTP failure is not yet identified; the legacy YouTube GData endpoints these apps use may also simply be gone).
