# Creo Balloon Renumber

This standalone J-Link app edits existing balloon symbols in the active Creo drawing. It uses Creo Parametric 3.0 and Java 7 and runs independently of Nexus.

1. Set the Creo, JDK and JRE paths in `machine-paths.conf`.
2. Run `build_and_run.bat`. To build and launch separately, use `compile.bat` and `run_creo.bat`. The launcher generates `creotk.dat` from `protk.dat.in`.
3. Open a drawing. Choose **Applications > Balloon Renumber > Renumber Balloons**. The command is also available under **Toolkit Commands** in Creo's **Customize Ribbon** options.
4. Enter the existing symbol's filename, such as `ballon_free.sym.1`, the **Text variable name**, and the page number for the first sheet. A symbol name or a full path also works. Click **Renumber**, review the drawing, and save it in Creo.

The app matches the definition already embedded in the drawing. **Text variable name** defaults to `number` and matches the symbol's variable text without regard to capitalization. The dialog remembers the last name entered for the current Creo session.

After a successful renumbering, the app regenerates all drawing sheets and returns to the original sheet. If Creo fails to regenerate any sheet, the completion dialog lists it and the renumbered values remain available for review.

- `N001` becomes `0001` and `N002` becomes `0002`. These balloons do not advance the ordinary sequence.
- Ordinary one- to three-digit labels are processed in ascending numeric order on each sheet. The sequence starts at `01` for each sheet, so the first ordinary balloon on page 2 becomes `0201`. If the first page is set to `5`, the first ordinary balloons on the first two sheets become `0501` and `0601`.
- Existing four-digit labels keep their values. When an existing label or an `N` conversion already uses a number on the sheet, the next ordinary balloon takes the next available number. This also makes rerunning the command safe for previously converted labels.
- Pages and ordinary balloon sequences use two digits. The app checks that all requested numbers fit before editing. The completion message counts matching balloons with missing or unsupported text for the chosen variable.
