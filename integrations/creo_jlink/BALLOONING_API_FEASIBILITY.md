# Nexus Ballooning Service: Phase 0 API Feasibility

Inspected the complete `src/NexusJLink.java` (3,052 lines), the J-Link source and
resource layout, `compile.bat`, `run_creo.bat`, and the installed Creo 3.0 M020
`pfc.jar`. The working tree already had unrelated user edits in `NexusJLink.java`,
`text/usascii/nexus_jlink.txt`, and other files; those edits were preserved.

## Build and integration

- The current build uses JDK 7 (`C:\Program Files\Java\jdk1.7.0_80`) and
  `javac -source 1.7 -target 1.7`.
- Creo 3.0 M020 `pfc.jar` exists at the path in `compile.bat`. M120 is not
  installed in this environment, so M120 compatibility cannot be checked here.
- Commands are registered by `NexusJLink.installMenu()` through
  `session.UICreateCommand`, `UICommand.Designate`, and `session.UIAddButton`;
  the resource text is `text/usascii/nexus_jlink.txt` and icons are under
  `text/usascii/resource`.
- The active session is acquired with `pfcGlobal.GetProESession()` in
  `NexusJLink.start()`. The active model is available via
  `Session.GetCurrentModel()`; drawing models are `Model2D`/`Drawing`.
- No `.sym` file or balloon symbol definition is checked into this integration.

## Verified M020 API surface

These signatures were inspected from the installed M020 `pfc.jar` using `javap`:

- `SheetOwner.GetNumberOfSheets`, `GetSheetInfo`, `GetSheetTransform`,
  `GetSheetUnits`, and `GetSheetScale` exist.
- `Model2D.List2DViews`, `ListModels`, and `ListShownDimensions(Model,
  ModelItemType)` exist.
- `Dimension2D.GetLocation`, `GetIsDisplayed`, `GetIsReference`, `GetView`,
  and inherited `BaseDimension.GetId`, `GetDimType`, `GetDimValue`, `GetTexts`
  exist. Locations are `Point3D` values; their exact coordinate frame and
  displayed text formatting must be confirmed against Creo behavior before
  being used as sheet coordinates or as a stable identifier.
- `View2D.GetSheetNumber` and `GetName` exist, so listed dimensions can be
  associated with their owning view and sheet without changing the active sheet.
- `DetailItemOwner.ListDetailItems(DetailType, Integer)` and
  `DetailItems.getarraysize()` exist. The integration counts detail entities
  for visibility but does not claim those entities are GD&T frames.
- `DetailItemOwner.ListDetailItems`, `RetrieveSymbolDefinition`, and
  `CreateDetailItem` exist. `DetailSymbolInstItem.Modify` and `Remove` exist.
  `DetailSymbolInstInstructions` exposes symbol definition, text values,
  instance attachments, and transform-related operations.
- `DetailLeaders` supports attachments, while `ParametricAttachment` attaches
  a `Selection` to geometry. This does not by itself establish that a drawing
  dimension is accepted as that geometry or that the installed balloon symbol
  has compatible attachment points.

## Not verified / limitations

- No GD&T type, item enumeration, or coordinate API has yet been confirmed for
  the target characteristic set. M020 contains detail entities, but treating
  those as GD&T without identifying their concrete types would be unsafe.
- The symbol library path, actual balloon symbol, variant text names, and text
  configuration are drawing/environment-specific and absent from the repo.
  Therefore the number variable cannot be safely guessed and Phase 5 symbol
  creation must wait for an actual definition to inspect.
- Associative attachment to a `Dimension2D` is not established by the API
  signatures alone. A Creo-side proof with the target symbol and dimension is
  needed. Until then, a free leader could be offered only with clear disclosure
  and must not be represented as associative.
- Sheet units and sheet coordinate conventions need an M020 runtime fixture.
  `Point3D`/sheet transforms are available, but coordinate conversion has not
  been validated against a real drawing.
- `ListShownDimensions(Model, ModelItemType)` and `GetView().GetSheetNumber()`
  compile and are used for the read-only extraction prototype. The completeness
  of this enumeration for every drawing annotation style still needs fixture
  testing in Creo.
- M120 compatibility and actual M020 drawing behavior require Creo runtime
  tests unavailable to this repository-only build.

## Safe implementation boundary

Proceed with API-independent numbering/layout and synthetic tests first. Keep
extraction read-only until sheet association, coordinate frame, and GD&T item
types are validated in Creo. Keep symbol application disabled until the real
`.sym` definition, variant text and leader attachment behavior are available.

