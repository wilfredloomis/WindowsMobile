# 0.6.5-dev fix12: Opera Mini follow-up (unverified, no build available when written)

- **Silverlight/XAML**: `extractGenericTemplateXaml` parsed `TargetType="{x:Type local:Name}"` to an empty string and
  only searched `Themes/Generic.xaml`. It now accepts `local:Name`, `{x:Type local:Name}`, `{local:Name}` and `Name`,
  and falls back to other XAML resources that mention the control (merged dictionaries). Targets the 4 unsupported
  elements: AppBarTabsButton, DataSavingControl, ExpandedAppBarButton, ExpandedAppBarDownloadsButton.
- **NativeProcess**: guest fault messages now add `pcAt=Module+0xRVA`, `lrAt=...` and the halfwords at pc-8..pc+4, so the
  `SpeedDialD3DInterop` null-page fault (0x1c, after `memset`) can be matched to a disassembly of OperaMiniRuntime.dll.

Still open: managed calls into `WrtOperaMiniRuntime` / `WrtSettings` are stubbed in `SilverlightBclHost` (step 13) rather than
dispatched to the native ARM component; `SpeedDialD3DInterop` activation still fails.

## Update: SpeedDialD3DInterop root cause (from fix12 fault data)
Fault code at OperaMiniRuntime+0x3ca10: `movw/movt r6,#0x1017xxxx; ldr r3,[r6]; ldr r5,[r3,#0x1c]` -> a module global
(singleton) is still null. Likely a C++ static initializer / DllMain step that never completed:
- `_initterm` ran each initializer with a 50,000-instruction cap, and `run()` stops silently when the cap is hit;
  exceptions were swallowed by `runCatching`. Cap raised to 5,000,000; exhaustion and failures now go to diagnostics
  (`guest-budget@...`, `static-initializer@...`, `DllMain:<module>`).
- DllMain budget raised from 200,000 to 5,000,000.

## fix14
- Lab report header now reads `0.6.5-dev fix14` so a report identifies the build that produced it.
- Lab report gains a `Diagnostic details:` section (XAML element lookup reasons, `static-initializer@`, `guest-budget@`,
  `DllMain:` and `guest-exception@` entries) because the bare names do not say why an element or initializer failed.
- Hypothesis: the null global read by SpeedDialD3DInterop is set by `WrtOperaMiniRuntime::InitAsync`, which the Silverlight
  host stubs (step 13 in SilverlightBclHost). If so, no native-side fix helps; managed->native dispatch of the `Wrt*` calls is needed.

## fix15
fix14 report showed the 4 elements are `UserControl`s (XAML in `src/appbar/*.xaml`, types found), not Generic.xaml templates.
- **XamlParser**: custom UserControl expansion was capped at nesting depth 8, which real Opera Mini pages exceed, so the
  controls fell back to empty structural nodes. Cap raised to 64 and cycles are now cut by an expansion stack.
- Unsupported-element diagnostic now also prints `UserControl XAML resolvable=true/false` to separate a depth/cycle
  rejection from a failed lookup.

## fix16
fix15 report: XAML Rendering PASS, 4 unsupported elements gone (depth cap confirmed as the cause). Page still blank.
- **Host screen**: the diagnostics drawer listed only the first 8 of 22 notes, hiding any startup exception. It now lists up
  to 80 in a scrollable area (max 280dp).
- Remaining: `Wrt*` calls stubbed; `SpeedDialD3DInterop` null global (likely set by InitAsync). The page also appears to
  depend on native D3D swap-chain rendering (SpeedDialD3DInterop), which LumiaX does not provide.

## fix17
fix16 drawer showed the startup errors: `MainPage_Loaded` NRE reading field `FindInPageButton`, and
`MainPageTabContent_Loaded` / `WholeBar_Loaded` / `UserControl_Loaded` "not found" on `MainPage`.
- **XamlParser**: when a custom control is expanded, the page's `x:Name` was dropped if the control's root already had a
  name (e.g. LayoutRoot). A named wrapper node now keeps it reachable. Nodes from an expansion record their owning control
  (`ownerRoot/ownerNs/ownerTag`).
- **SilverlightAppSession**: Loaded/Click/etc. handlers declared in a control's XAML are invoked on a guest instance of
  that control (bound to the rendered subtree), falling back to the page when the control lacks the method. Named
  expansion roots bind page fields to that instance instead of a generic wrapper.
