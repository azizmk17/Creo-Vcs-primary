# Nexus PDM for Creo 3.0

This synchronous J-Link application connects Creo Parametric 3.0 M020 to the
currently running Nexus desktop application. The Java code never opens the
Nexus database. It uses an authenticated localhost API, so the existing Nexus
permission, lifecycle, checkout, Item, CAD Document, and audit rules remain the
authority.

Check-in relationship capture uses the active, synchronous J-Link session. The
separate **Validate CAD Structure** command still uses the on-demand worker
described in [async/README.md](async/README.md).

## Current commands

The commands are designated for Creo's Ribbon customization and use individual Nexus
icons. The integration does not use a dropdown as its primary UI: the target is a
dedicated **Nexus** ribbon tab with command groups, like the built-in Tools tab.
Creo 3 generates the tab layout file itself, so it must be saved once from Creo after
the commands are registered. In **File > Options > Customize Ribbon**, choose
**Toolkit Commands**, create a tab named **Nexus**, and create these groups:

- **Workspace**: Connect to Active Project, Select CAD Workspace, Retrieve
- **Document**: Status, Workspace Status, CAD History
- **Checkout**: Check Out, Check In, Undo Check Out
- **Lifecycle**: Create CAD Revision, Release CAD Document
- **Deliverables**: Export Deliverables

Save through **Import/Export > Save Auxiliary Application User Interface**. Creo
creates `toolkitribbonui.rbn`; place it in
`integrations/creo_jlink/text/ribbon/toolkitribbonui.rbn`. The configured
`tk_enable_ribbon_custom_save yes` option enables this save command. Creo stores
separate layouts per mode, so repeat the tab setup and save in Part, Assembly, and
Drawing modes if Nexus should be visible in all three. The legacy Nexus PDM menu
remains available as a fallback during setup.

- **Connect to Active Project** shows the Nexus user and selected product version.
- **Toggle Master Mode** (Nexus PDM menu) explicitly enables or disables local
  editing and Save for managed CAD opened outside Nexus workspaces. Only a
  Master/Admin in the active project can enable it. It starts OFF, resets when
  reconnecting or restarting J-Link, and turns OFF if the login, project, permission,
  or bridge connection changes. CAD Status shows the mode and local editability.
  Master Mode does not bypass protection of files inside a Nexus workspace or grant
  server checkouts; submission still verifies CAD/Item ownership. Turning it OFF
  restores external-copy protection immediately. Unmanaged local Creo work follows
  its ordinary behavior.
- **Select CAD Workspace** selects or creates a machine-local managed workspace.
- **Retrieve** lists CAD Documents from the active Nexus product version, then copies
  the selected controlled CAD file, related drawings, and recursive managed assembly
  dependencies into the selected local CAD workspace. Dependencies remain read-only
  unless they have their own checkout in the same user, workspace, and machine context.
- **Status** shows revision, iteration, lifecycle, checkout owner, and editability.
- **Workspace Status** shows every Creo model file in the selected workspace,
  including unmapped local files, plus active Nexus checkouts.
- **CAD History** shows the append-only checkout, check-in, and undo history for
  the current CAD Document.
- **Check Out** obtains the Nexus CAD lock plus an explicit checkout for every
  associated Item, then opens the editable workspace copy. The Item checkout is
  visible and independently owned by the current user rather than being a hidden
  CAD-only reservation.
- **Check In** shows a workspace checklist that starts with every Creo file found in
  the selected local CAD workspace, then marks checked-out CAD Documents and managed
  models currently loaded in Creo, including loaded children/dependencies. The user
  selects which eligible CAD Documents to stage and one shared comment is applied.
  Ctrl/Shift selection and Ctrl+A are supported; **Set Selected** applies Check in or
  Skip to the highlighted rows, while **Set All** applies the action to every eligible row.
  Before staging starts, a server-side preflight checks ownership, workspace identity,
  revision/iteration baseline, required dependencies, modified dependencies omitted
  from the selection, and duplicate Pending files. All findings are resolved together
  in the multi-object **Conflicts** window.
  Valid unregistered native `.prt`, `.asm`, and `.drw` files appear as **New CAD
  Document** candidates. Selecting them asks Nexus to create the CAD identities and
  acquire normal workspace checkouts. Synchronous J-Link reads loaded assembly
  component occurrences and drawing model references for both existing and new CAD
  selections. Selected new files must be open from this Nexus workspace; a new drawing
  must reference exactly one PRT or ASM. Selected, loaded assembly workspace copies
  are marked as complete snapshots and shown to the user for confirmation. Those
  snapshots can add, update, or remove CAD occurrence links, but only after approval
  and merge. Unloaded assemblies and partial dependency observations never imply
  removals. Before staging, a Nexus-backed review shows the relationship diff and pins
  each unchanged dependency to its approved revision, iteration, and available SHA-256.
  A dependency change between review and staging or before approval blocks the submission.
  New assembly children must already be managed or selected for registration,
  and a changed parent ASM must be checked out and included in the same Pending commit.
  If no loaded ASM contains a new part, Creo asks before Nexus registers it as a
  top-level document. Duplicate identities, ambiguous
  drawing owners, unresolved models, and non-Creo file headers are rejected; new
  documents are never silently placed at the project root.
  If the user already owns a Pending commit, Creo asks whether to add the files to
  that group or create a new one. If a model is already pending, its conflict row
  offers Replace Pending Copy or Skip Object. The selected files then appear in the
  Commit page's Pending section. CAD and associated Item checkouts remain active
  until the Pending commit is approved and merged; merge creates the managed CAD
  iteration and closes the coordinated checkouts.
  Both ordinary and Master/Admin check-in automatically generate PDF/STEP outputs
  for the selected native CAD before staging. They reuse Export Deliverables naming
  preferences, parameter substitution, all-sheet PDF settings, and the STEP engine.
  Drawings export PDFs and their selected 3D references; family-table reference STEP
  geometry comes from the actual instance. Selected models without a selected
  drawing export STEP directly. Repeated referenced models export once. Generated
  files use isolated temporary folders and never overwrite user exports.
  The bridge maps outputs to the same affected Items as the Commit page's
  **Associate Outputs**, preserving drawing-specific Item associations. Native CAD
  without Item associations can still be checked in; Creo explains that associating
  an Item is required to attach its outputs. Export failure stops submission before
  native staging. Generated outputs are copied into the normal engineering attachment
  manifest and follow existing review/approval/vault behavior. Appending CAD files
  to a Pending group retains its earlier PDF/STEP attachments.
- **Undo Check Out** releases the coordinated checkout and keeps local files read-only.
- **Master/Admin submission from Creo**: Check In offers **Submit session files as a
  designer (Master/Admin)** to users with the active project's Master/Admin (`merge`)
  permission. Select a designer assigned to the active project with commit permission, then use the normal
  check-in checklist to select models and drawings from the entire Creo session.
  Session models may originate outside the selected workspace. Rows show revision,
  modification state, source path, and blocking ownership/lifecycle conditions.
  Selecting a drawing automatically includes its bound PRT/ASM; assemblies include
  recursive managed and live session dependencies. Family-table instances resolve
  to their actual generic parent model, including nested families, before checklist
  identity, source selection, dependency detection, saving, and submission. For
  example, a drawing referencing `new_asm_10a<new_asm>.asm` submits `new_asm.asm`
  once, rather than looking for a separate instance file. Dependency sources come from
  loaded session origins, with saved sibling files used when a required model is
  not loaded. Required files are shown in a review before acquiring any checkout.
  Missing or blocked required files stop the submission. Nexus matches each logical filename to an existing
  CAD Document in the active project, acquires missing CAD and coordinated Item
  checkouts under the selected designer, and stages one Pending commit using the
  desktop commit service. The authenticated Master/Admin remains the audit actor;
  the Nexus login is never changed. Existing checkouts must already belong to the
  selected designer; this operation never transfers another designer's locks.
  Released/obsolete documents, unknown identities, duplicate copies, and invalid Creo
  headers are rejected. Models must already have a saved versioned source such as
  `part.prt.3`. After checkouts succeed, modified session models are saved to their
  source directory before staging; numeric Creo suffixes are refreshed. The prior
  working directory is restored. Save authorization is scoped to the particular
  model being submitted, and the dependency set is checked again against the review.
  If checkout or staging fails, successful checkouts remain available for correction
  and retry. Approval and merge are still required. The ordinary workspace check-in
  workflow retains its workspace, ownership, and baseline checks.
  **Skip always wins over dependency inclusion.** Unselected session rows are
  explicitly excluded from staging by this submission, even
  when referenced by an assembly. A drawing whose bound model is skipped is blocked;
  select that model explicitly or skip the drawing too. Ordinary workspace check-in
  also refuses to re-add skipped CAD through dependency conflict resolutions.
  Before submission, Nexus verifies the selected designer owns every associated
  Item checkout, including Item reservations recorded against an existing CAD
  checkout. An Item owned by another designer blocks submission. Missing Item
  checkouts are listed in **Check Out Items Now**; declining cancels the operation.
  The prompt shows Item names and their CAD filenames instead of database numbers.
  Accepting obtains explicit Item checkouts under the selected designer and verifies
  ownership again before staging. Missing Item checkouts also block ordinary
  workspace check-in with an instruction to check out the related Items first.
  Approval checks in the affected Items and frees their locks in the same transaction
  as CAD publication, including explicit Item checkouts recorded when CAD was reserved.
  Session check-in reserves only selected drawings. Publication releases leftover
  unsubmitted drawing reservations associated with a model in that publication,
  provided the same designer owns them. These releases create no drawing iteration
  and retain all local bytes. A drawing with its own Pending/Validated submission,
  a different owner's checkout, or other outstanding CAD work remains protected;
  approval stops and identifies it. Skipped CAD is never committed to release an
  Item. Project assignment is checked
  again on planning, checkout, and submission, so an unassigned user cannot be
  supplied directly through the bridge API.
  **Push to Master** also closes committed CAD and Item checkouts. Pending pushes
  remain **Integrated / Under development**; they do not acquire validation or
  replace validated PDF/STEP deliverables. Validated pushes publish their frozen
  native files before completing CAD/Item approval check-ins. Publication callbacks
  finalize submission status and checkouts together; a failed check-in restores
  the Master publication and leaves the submission available for retry. Workspace
  file cleanup uses the durable release queue. The review dialog remains open
  during the push and closes after success, with Reject disabled during processing.
- **Create CAD Revision** creates the next CAD revision after the working copy is
  checked in or undone.
- **Release CAD Document** promotes a checked-in CAD Document through the Nexus
  lifecycle. Released data must be revised before it can be edited again.
- **Export Deliverables** creates PDFs from selected loaded drawings and STEP files
  from the unique PRT/ASM models those drawings reference. It previews filenames
  generated from drawing and model parameters, missing parameters, duplicate names, and existing
  files before exporting. Existing local files are never overwritten. PDFs include
  all sheets, use monochrome color, and stroke all fonts. A PDF window is opened only when needed and closed after that export;
  already-open model windows are kept open.

  **Export Settings** in the Nexus PDM menu (also inside Export Deliverables)
  controls filenames and the revision parameter. **Keep original CAD filenames**
  is enabled by default: `drawing.drw.3` exports as `drawing.pdf` and `part.prt.7`
  as `part.step`, with case preserved. Disable that option to use custom naming
  rules. The initial custom patterns are `{NUMERO_ARTICLE}-{INDEX_AES}-{NOM}` for PDFs and
  `{NUMERO_ARTICLE}-{INDEX_AES}` for STEP files; the matching extension is added
  automatically. Use `{MODEL.PARAMETER_NAME}` for a model parameter or
  `{DRAWING.PARAMETER_NAME}` for a drawing parameter. `{PARAMETER_NAME}` uses the
  model value first and falls back to the drawing. **Available parameters** lists
  values and template names for the selected drawings and their models. Place the
  cursor in the PDF or STEP naming field, open the list, and double-click a parameter
  to insert it at the cursor. Enable **Uppercase filenames** to export the entire
  filename, including its extension, in uppercase; this choice is saved with the
  other settings. The preview groups each drawing with its PDF and referenced STEP
  files, marking skipped files in red and warnings in orange. When a
  parameter is missing or empty, it and its following separator are omitted; if
  it is last, the preceding separator is removed. The preview identifies omitted
  values. When no parameter in the rule has a value, the referenced part or assembly
  filename is used. If the drawing has no referenced model, its filename is used.
  Choose the model for PDF naming in the drawing list when a drawing references more
  than one model. For STEP files referenced by multiple selected drawings, drawing
  parameters come from the first selected drawing in the list; the preview shows it.
  Click **Save naming rules** to keep the settings without exporting. Settings are
  also saved when an export starts. The last folder, patterns, and export choices
  are saved per Windows user under
  `%LOCALAPPDATA%\CreoVCS\jlink\deliverables.properties`.
  The revision parameter is selected from loaded Creo parameters or entered by
  name. PDF revision comes from the drawing; STEP revision comes from the exported
  model. A blank or missing parameter leaves the file revision blank. Revision is
  attached as metadata, not appended to the filename. Creo-generated outputs retain
  their exported names through staging and approval instead of legacy Item naming.

  Export Deliverables writes only to the selected folder and works before connecting
  to Nexus. It does not add exports to Nexus managed files or contact the Nexus bridge.
  Its window opens before listing the drawings in the Creo session. All drawings
  start unchecked; their referenced models and parameters are read only after the
  user selects them. The preview checks existing files in the background.

Nexus commands and checkout/edit checks become active after **Connect to Active
Project** succeeds. Before connecting, Creo operations are not checked against Nexus.

Before a managed read-only model is changed, the J-Link guard runs at the Creo
command boundary. It covers feature edit/redefine/delete/suppress/resume and
dimension-edit commands. The Windchill-style **Conflicts** window has Object,
Description, Action, and Name columns, status icons, a full-description pane,
per-row actions, multi-selection, Set Selected, and Set All. Depending on server
state, it offers:

- **Check Out Now**: obtains the Nexus lock before the Creo command continues.
- **Continue Locally**: records local edit intent, makes only the workspace copy
  writable, and allows local Save while keeping Nexus check-in blocked. This remains
  available when another user owns the checkout; it never transfers or bypasses that lock.
  Creo classifies the model as a local draft for the rest of the workspace session, so
  later edits and local Saves do not repeat the conflict or database status check.
- **Revise and Check Out Now**: creates the next revision for released CAD and obtains
  the coordinated CAD and Item checkout.
- **Make Read-only**: cancels the attempted managed modification.
- **Cancel**: cancels the Creo edit command.

Creo maintenance releases can mark a model modified while it is being retrieved,
displayed, or automatically regenerated. That flag alone never opens Conflict
Management. Save uses the same Conflict Management window; Continue Locally permits
Save but never Rename.

Edit protection uses three coordinated layers:

- Creo command brackets stop known part, assembly, sketch, annotation, dimension,
  note, symbol, view, parameter, relation, suppress, delete, and redefine commands.
- Session-wide model, feature, and solid listeners stop feature creation/redefinition,
  component-constraint changes, model or feature parameter changes, deletion,
  suppression, and unit conversion.
- Post-command and post-event callbacks only refresh mode-specific command guards.
  They never infer a user edit from Creo's generic modified flag.

Mode-specific Creo commands are rebound after model display and window changes, so
drawing and assembly commands that do not exist during J-Link startup are protected
when those modes become active.

Conflict Management never erases, retrieves, displays, closes, activates, or switches
a Creo model. **Check Out Now** updates the Nexus checkout while retaining the exact
model and window. **Cancel** and **Make Read-only** cancel only the attempted command.
Display and window lifecycle callbacks rebind command guards but never open conflicts.

CAD status reads use a local bridge cache keyed by user, project, workspace, and file.
The cache is invalidated immediately by bridge mutations and whenever the shared database,
workspace registry, or selected workspace manifest signature changes. A periodic refresh
is retained as a fallback for network filesystems that delay metadata notifications.

When local edit intent is later checked out, Nexus preserves the local bytes and
uses the controlled server file as the comparison baseline, preventing silent
overwrites of local work.

Managed files that are not checked out by the current Nexus user in the assigned
workspace are read-only. Command guards also block Save and Rename when checkout
ownership cannot be verified. Backup/Save As remains available because it creates a
separate copy without modifying the controlled source model. Unmanaged Creo work
outside a Nexus workspace is not blocked.

The integration follows a Windchill-style rule: the Nexus server owns identity,
revision, lifecycle, permissions, checkout locks, Item coordination, and audit
history; Creo owns the active model session and the local workspace copy. A local
file is never accepted for check-in only because its name looks correct: it must be
inside the selected machine-local workspace and match the active Nexus project and
CAD Document identity.

The unified edit, dependency, checkout, and check-in conflict rules are in
[CONFLICTS.md](CONFLICTS.md).

## Machine paths

Edit [machine-paths.conf](machine-paths.conf) when installing on another machine.
Use full Windows paths without quotes or spaces around the equals sign.

- `NEXUS_JAVA_HOME` is the Java 7 JDK used for compilation.
- `NEXUS_JAVA_RUNTIME_HOME` is the Java installation used to launch J-Link.
  Leave it blank to use the JDK's Java executable.
- `NEXUS_CREO_ROOT` is the Creo datecode directory containing `Common Files`
  and `Parametric`. The scripts derive the J-Link library and launcher paths from it.
- `NEXUS_BALLOON_SYMBOL` is the initial symbol path in the Ballooning window,
  which then remembers the path entered by the user.

The asynchronous scanner reads the same settings. Set the Windows environment
variable `NEXUS_JLINK_CONFIG` to a full config file path to share one file between a
packaged Nexus installation and a separate J-Link checkout.

No Creo Object TOOLKIT Java installation or license is used.

## Build and run

1. Close every existing Creo session.
2. Start Nexus normally.
3. Sign in and select the required product and version in Nexus.
4. Run `compile.bat` once, or whenever Java source changes.
5. Run `run_creo.bat`.
6. In Creo, use the **Nexus** ribbon tab, or the fallback **Applications > Nexus PDM** menu.
7. Select a CAD workspace before Retrieve or Check Out.

`build_and_run.bat` combines steps 4 and 5.

The Nexus bridge descriptor is generated for the signed-in Windows account at:

```text
%LOCALAPPDATA%\CreoVCS\bridge.json
```

It contains a random per-process token and a `127.0.0.1` API address. The file is
removed when Nexus exits normally. The token is never stored in `protk.dat` or
the Java build.

## Moving this directory

`run_creo.bat` generates `creotk.dat` from `protk.dat.in` with absolute paths
for the current checkout. It also sets Creo's Java executable for that launch.
Moving the checkout requires no path edits when Creo, Java, and the balloon
symbol are still in their configured locations.

## Troubleshooting

- **Application is not registered:** start Creo with `run_creo.bat`; do not attach
  to an already running Creo process.
- **Startup failed:** run `compile.bat`, verify `machine-paths.conf`, and inspect
  `std.out` plus the newest `trail.txt.*` in this directory.
- **Nexus bridge is not running:** keep Nexus open, sign in, and wait until its main
  product window is visible.
- **Wrong project or unmanaged file:** select the product version in Nexus that owns
  the CAD Document, then use Status again.
- **Retrieve list is empty:** select the product version in Nexus that owns the CAD
  Documents, then use Retrieve again.
- **File remains read-only:** check it out into the same CAD workspace from which it
  is opened. Files checked out by another user intentionally remain blocked.
- **An edit command is not intercepted:** Creo identifies commands by internal
  command IDs. Enable `auxapp_popup_menu_info yes`, reproduce the edit once, and
  inspect the newest trail file if a custom Creo command must be added to the
  guard list in `NexusJLink.java`.
