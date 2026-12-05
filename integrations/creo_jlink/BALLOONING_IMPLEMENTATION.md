# Nexus Ballooning Service: Implementation Status

## Implemented in this increment

- `NexusBalloonCharacteristic` is a Java 7-compatible normalized characteristic
  record with stable key, sheet, item and view metadata, anchor/bounds, proposed
  position, balloon number and review status.
- `NexusBalloonLayout` assigns three-digit numbers independently per sheet and
  orders within sheet by view, top-to-bottom, then left-to-right. Its six
  candidate positions are above-left, above-right, below-left, below-right,
  left and right.
- Placement uses configurable distance, collision, leader-crossing, alignment
  and sheet-boundary weights; processes larger characteristics first; checks
  fixed occupied rectangles, other balloon rectangles, dimension rectangles,
  leader intersections and sheet bounds; and performs deterministic coordinate
  descent after initial placement. Remaining checked conflicts are returned in
  `Result.conflicts` and are never reported as collision-free.
- The Java 7 build includes the new engine. A separate synthetic test entry
  point and `test_layout.bat` cover sheet numbering, ordering, clear layouts and
  unresolved crowded layouts.
- `NexusDrawingExtractor` uses the installed M020 signatures to read shown
  dimensions and reference dimensions from the active `Model2D`, associate
  each item with `View2D.GetSheetNumber()` and view name, and classify linear,
  radial, diameter and angular types. It uses owner filename, item type and
  item ID for an internal reference; displayed text is never used as identity.
- `NexusPDM.Ballooning` is registered through the existing Nexus command path.
  It opens a read-only characteristic table with raw coordinates explicitly
  marked unverified. It counts detail entities without claiming they are GD&T.
  The command does not need Nexus authentication and makes no Creo changes.

## Verification performed

- `test_layout.bat` passed: `NexusBalloonLayoutTest: all checks passed`.
- `compile.bat` passed with the installed JDK 7 and Creo 3.0 M020 `pfc.jar` and
  produced `dist/nexus-creo-jlink.jar`.
- After adding extraction and the command, `compile.bat` passed again against
  M020 `pfc.jar`; the first build had one Swing serialization warning, which
  was corrected. The final build passed without warnings.
- No Creo drawing was opened or modified during these checks.

## Not implemented yet

The dialog is an extraction list rather than the complete proposal-review UI.
Position calculation is not connected to extracted records because Creo
coordinate values and annotation bounds are not yet runtime-validated. There is
no session manifest or symbol application. Phase 0 found that the repository
does not contain the `.sym` definition, and M020 runtime evidence is still needed
to confirm coordinate conventions, GD&T classification and true associative
leader attachment. See
[`BALLOONING_API_FEASIBILITY.md`](BALLOONING_API_FEASIBILITY.md) for the API
findings and required runtime evidence.

## Build and install

1. Close Creo before replacing the integration JAR.
2. Run `integrations/creo_jlink/compile.bat`; it compiles against the configured
   Creo 3.0 M020 `pfc.jar` and writes `integrations/creo_jlink/dist/nexus-creo-jlink.jar`.
3. Start Creo through `integrations/creo_jlink/run_creo.bat` to load the source
   classes used by the existing integration.
4. To run the synthetic layout checks, run
   `integrations/creo_jlink/test_layout.bat`.

This increment exposes a read-only analysis command only. It does not apply
balloons or modify the drawing.

## Remaining work and validation plan

1. In Creo M020, test extractor completeness, dimension view/sheet identity,
   drawing coordinate units and stable item IDs on a controlled fixture.
2. Inspect the installed balloon `.sym`, its text variants and supported
   attachments; test whether a dimension selection can be used associatively.
3. Add read-only extraction, deduplication and characteristic classification
   for supported dimensions; validate GD&T before counting it.
4. Build the review dialog and manifest with drawing-iteration/hash checks.
5. Add guarded symbol creation only after the actual symbol definition and
   attachment behavior are verified.
6. Repeat the fixture and compatibility checks on M120.

The production test plan remains: linear dimensions; diameter/radius; multiple
sheets; multiple views; GD&T; crowded annotations; manual balloons; recovery of
an existing Nexus session; drawing changed since analysis; unsupported
annotations. Current tests cover only synthetic numbering and layout geometry.
