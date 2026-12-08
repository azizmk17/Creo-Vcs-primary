import java.awt.BorderLayout;
import java.awt.Dimension;
import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcBase.LengthUnits;
import com.ptc.pfc.pfcBase.LengthUnitType;
import com.ptc.pfc.pfcBase.Point3D;
import com.ptc.pfc.pfcBase.Transform3D;
import com.ptc.pfc.pfcBase.Vector3D;
import com.ptc.pfc.pfcDisplay.GraphicsMode;
import com.ptc.pfc.pfcBase.StdColor;
import com.ptc.pfc.pfcDetail.Attachment;
import com.ptc.pfc.pfcDetail.Attachments;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailEntityItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailLeaders;
import com.ptc.pfc.pfcDetail.DetailSymbolDefItem;
import com.ptc.pfc.pfcDetail.DetailSymbolInstInstructions;
import com.ptc.pfc.pfcDetail.DetailSymbolInstItem;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDetail.DetailVariantText;
import com.ptc.pfc.pfcDetail.DetailVariantTexts;
import com.ptc.pfc.pfcDetail.FreeAttachment;
import com.ptc.pfc.pfcDetail.OffsetAttachment;
import com.ptc.pfc.pfcDetail.SymbolDefAttachment;
import com.ptc.pfc.pfcDetail.SymbolDefAttachmentType;
import com.ptc.pfc.pfcDetail.SymbolDefAttachments;
import com.ptc.pfc.pfcDetail.pfcDetail;
import com.ptc.pfc.pfcExceptions.XToolkitAbort;
import com.ptc.pfc.pfcExceptions.XToolkitBadInputs;
import com.ptc.pfc.pfcExceptions.XToolkitGeneralError;
import com.ptc.pfc.pfcExceptions.XToolkitMsgUserQuit;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcExceptions.XToolkitUserAbort;
import com.ptc.pfc.pfcGeometry.ArcDescriptor;
import com.ptc.pfc.pfcGeometry.CircleDescriptor;
import com.ptc.pfc.pfcGeometry.CurveDescriptor;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcModelItem.ModelItem;
import com.ptc.pfc.pfcModelItem.ModelItemType;
import com.ptc.pfc.pfcSelect.Selection;
import com.ptc.pfc.pfcSelect.SelectionBuffer;
import com.ptc.pfc.pfcSelect.SelectionOptions;
import com.ptc.pfc.pfcSelect.Selections;
import com.ptc.pfc.pfcSelect.pfcSelect;
import com.ptc.pfc.pfcSession.MouseButton;
import com.ptc.pfc.pfcSession.MouseStatus;
import com.ptc.pfc.pfcSession.Session;
import com.ptc.pfc.pfcSheet.SheetInfo;
import com.ptc.pfc.pfcView2D.View2D;
import com.ptc.pfc.pfcWindow.Window;

/** Creates and moves sheet-level numbered detail symbols through the Creo drawing API. */
final class NexusBalloonEdits {
    private static final String NUMBER_PROMPT = "balloon_number";
    private static final double POSITION_TOLERANCE = 0.01;
    private final Session session;
    private final Model2D drawing;
    private int sheet;
    private boolean importedSymbol;

    NexusBalloonEdits(Session session, Model2D drawing, int sheet) {
        this.session = session;
        this.drawing = drawing;
        this.sheet = sheet;
    }

    void place(File symbolFile, NexusBallooningService.Numbering numbering, boolean skipUsed, boolean attachToObject) throws Exception {
        Set<Integer> used = new HashSet<Integer>();
        if (skipUsed) {
            DetailItems items = listItems(DetailType.DETAIL_SYM_INSTANCE, null);
            for (int index = 0; items != null && index < items.getarraysize(); index++) {
                DetailItem item = items.get(index);
                if (item instanceof DetailSymbolInstItem) {
                    String label = balloonNumber((DetailSymbolInstItem) item);
                    if (label != null && label.matches("[0-9]{1,10}")) {
                        long value = Long.parseLong(label);
                        if (value <= Integer.MAX_VALUE) used.add(Integer.valueOf((int) value));
                    }
                }
            }
        }
        DetailSymbolDefItem definition = null;
        if (!NexusJLink.beginBalloonEdit(drawing)) return;
        int startingPlacements = numbering.placed;
        BalloonOutline outline = null;
        int outlineSheet = 0;
        try {
            definition = loadSymbol(symbolFile);
            requireFreeSymbol(definition);
            while (true) {
                while (numbering.next <= Integer.MAX_VALUE && used.contains(Integer.valueOf((int) numbering.next))) {
                    numbering.next += numbering.step;
                }
                if (numbering.next > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("There are no remaining numbers in this sequence.");
                }
                String number = numbering.label();
                if (outlineSheet != sheet) {
                    outline = measureOutline(definition, number);
                    outlineSheet = sheet;
                }
                int sheetCount = drawing.GetNumberOfSheets();
                PlacementPick pick;
                try {
                    pick = pickPlacement(number, outline, attachToObject, sheetCount > 1);
                } catch (XToolkitAbort | XToolkitMsgUserQuit | XToolkitUserAbort canceled) {
                    pick = PlacementPick.CHOOSE_SHEET;
                } catch (jxthrowable error) {
                    if (activeDrawingSheet() == sheet) throw error;
                    pick = PlacementPick.STOP;
                }
                int currentSheet = activeDrawingSheet();
                if (currentSheet <= 0) break;
                if (currentSheet != sheet) {
                    sheet = currentSheet;
                    continue;
                }
                if (pick == PlacementPick.CHOOSE_SHEET && sheetCount > 1) {
                    int nextSheet = choosePlacementSheet(sheetCount);
                    if (nextSheet == 0) break;
                    // Creo ignores sheet-tab commands while a drawing pick is in progress.
                    if (nextSheet != sheet) {
                        drawing.SetCurrentSheetNumber(nextSheet);
                        sheet = drawing.GetCurrentSheetNumber();
                    }
                    continue;
                }
                if (pick.attachment == null) break;
                createBalloon(definition, pick.attachment, number);
                numbering.recordPlacement();
            }
        } finally {
            try {
                if (importedSymbol && definition != null && numbering.placed == startingPlacements) definition.Delete();
            } finally {
                NexusJLink.endEditCommand();
            }
        }
    }

    private PlacementPick pickPlacement(String number, BalloonOutline outline, boolean attachToObject,
            boolean multipleSheets) throws Exception {
        Selection selected = null;
        String prompt = multipleSheets ? "NexusBalloonPlaceMultiSheetPrompt" : "NexusBalloonPlacePrompt";
        if (attachToObject) {
            NexusBallooningService.prompt(session, multipleSheets
                ? "NexusBalloonObjectMultiSheetPrompt" : "NexusBalloonObjectPrompt", number);
            SelectionOptions options = pfcSelect.SelectionOptions_Create("dimension,ref_dim,any_note,dtl_symbol,edge,curve,point,surface");
            options.SetMaxNumSels(Integer.valueOf(1));
            Selections selections = session.Select(options, null);
            if (activeDrawingSheet() != sheet) return PlacementPick.STOP;
            if (selections == null || selections.getarraysize() == 0) return PlacementPick.CHOOSE_SHEET;
            selected = selections.get(0);
            prompt = multipleSheets ? "NexusBalloonAttachedMultiSheetPrompt" : "NexusBalloonAttachedPlacePrompt";
        }
        MouseStatus pick = pickPosition(prompt, number, outline);
        if (pick == null || activeDrawingSheet() != sheet) return PlacementPick.STOP;
        MouseButton button = pick.GetSelectedButton();
        if (button == MouseButton.MOUSE_BTN_RIGHT) return PlacementPick.CHOOSE_SHEET;
        if (button != MouseButton.MOUSE_BTN_LEFT && button != MouseButton.MOUSE_BTN_LEFT_DOUBLECLICK) {
            return PlacementPick.STOP;
        }
        Point3D position = pick.GetPosition();
        if (position == null) return PlacementPick.STOP;
        Attachment attachment = attachToObject ? pfcDetail.OffsetAttachment_Create(selected, position)
            : pfcDetail.FreeAttachment_Create(position);
        return new PlacementPick(attachment);
    }

    private MouseStatus pickPosition(String message, String number, BalloonOutline outline) throws Exception {
        NexusBallooningService.prompt(session, message, number);
        if (outline != null) {
            try { return pickWithOutline(outline); }
            catch (XToolkitGeneralError unavailable) {
                if (activeDrawingSheet() != sheet) return null;
            }
        }
        return session.UIGetNextMousePick(null);
    }

    private int choosePlacementSheet(int sheetCount) {
        JComboBox<String> sheets = new JComboBox<String>();
        for (int number = 1; number <= sheetCount; number++) sheets.addItem("Sheet " + number);
        sheets.setSelectedIndex(sheet - 1);
        String resume = "Resume Placement";
        JOptionPane pane = new JOptionPane(new Object[] {"Choose a drawing sheet", sheets},
            JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION, null,
            new Object[] {resume, "Finish"}, resume);
        return resume.equals(NexusDialogs.show(pane, "Balloon Placement")) ? sheets.getSelectedIndex() + 1 : 0;
    }

    private static final class PlacementPick {
        static final PlacementPick STOP = new PlacementPick(null);
        static final PlacementPick CHOOSE_SHEET = new PlacementPick(null);
        final Attachment attachment;

        PlacementPick(Attachment attachment) { this.attachment = attachment; }
    }

    private BalloonOutline measureOutline(DetailSymbolDefItem definition, String number) throws Exception {
        BalloonOutline fallback = outlineFromDefinition(definition);
        Point3D anchor = point(500, 500, 0);
        DetailSymbolInstInstructions instructions = balloonInstructions(
            definition, pfcDetail.FreeAttachment_Create(anchor), number
        );
        DetailSymbolInstItem sample;
        try {
            sample = (DetailSymbolInstItem) drawing.CreateDetailItem(instructions);
        } catch (XToolkitGeneralError | XToolkitBadInputs unavailable) {
            return fallback;
        }
        if (sample == null) return fallback;
        try {
            DetailSymbolInstInstructions placed = sample.GetInstructions(true);
            try {
                DetailItems entities = definition.ListDetailItems(DetailType.DETAIL_ENTITY);
                Point3D center = null;
                double radius = 0;
                for (int index = 0; entities != null && index < entities.getarraysize(); index++) {
                    DetailItem item = entities.get(index);
                    if (!(item instanceof DetailEntityItem)) continue;
                    CurveDescriptor geometry = ((DetailEntityItem) item).GetInstructions().GetGeometry();
                    if (geometry instanceof CircleDescriptor) {
                        CircleDescriptor circle = (CircleDescriptor) geometry;
                        if (circle.GetRadius() <= radius) continue;
                        radius = circle.GetRadius();
                        center = circle.GetCenter();
                    } else if (geometry instanceof ArcDescriptor) {
                        ArcDescriptor arc = (ArcDescriptor) geometry;
                        if (arc.GetRadius() <= radius) continue;
                        radius = arc.GetRadius();
                        center = arc.GetCenter();
                    }
                }
                Transform3D transform = center == null ? null : placed.GetCurrentTransform();
                if (transform != null) {
                    Point3D screenCenter = transform.TransformPoint(center);
                    Point3D screenEdge = transform.TransformPoint(point(center.get(0) + radius, center.get(1), center.get(2)));
                    double screenRadius = distance(screenCenter, screenEdge);
                    if (usableScreenRadius(screenRadius)) {
                        Point3D symbolAnchor = freeAnchor(definition);
                        if (symbolAnchor == null) return new BalloonOutline(0, 0, screenRadius);
                        Point3D screenAnchor = transform.TransformPoint(symbolAnchor);
                        double offsetX = screenCenter.get(0) - screenAnchor.get(0);
                        double offsetY = screenCenter.get(1) - screenAnchor.get(1);
                        if (Math.hypot(offsetX, offsetY) < 500) {
                            return new BalloonOutline(offsetX, offsetY, screenRadius);
                        }
                    }
                }
            } catch (jxthrowable unavailable) {
                // Some symbols expose only the scaled instance height.
            }
            Double height = placed.GetScaledHeight();
            double radius = height == null ? 0 : screenRadiusFromHeight(height.doubleValue());
            return usableScreenRadius(radius) ? new BalloonOutline(0, 0, radius) : fallback;
        } catch (jxthrowable unavailable) {
            return fallback;
        } finally {
            sample.Delete();
        }
    }

    private BalloonOutline outlineFromDefinition(DetailSymbolDefItem definition) {
        try {
            SheetInfo info = drawing.GetSheetInfo(sheet);
            LengthUnits units = info == null ? null : info.GetUnits();
            double height = definition.GetInstructions().GetScaledHeight() * sheetUnitsPerInch(units);
            double radius = screenRadiusFromHeight(height);
            if (usableScreenRadius(radius)) return new BalloonOutline(0, 0, radius);
        } catch (jxthrowable unavailable) {
            // Keep the placement marker visible even if Creo withholds the nominal size.
        }
        return new BalloonOutline(0, 0, 14);
    }

    private double screenRadiusFromHeight(double height) throws jxthrowable {
        Transform3D transform = drawing.GetSheetTransform(sheet);
        if (transform == null) return 0;
        double unitsPerScreenPoint = distance(transform.TransformPoint(point(0, 0, 0)),
            transform.TransformPoint(point(1, 0, 0)));
        return height / unitsPerScreenPoint / 2.0;
    }

    private static double sheetUnitsPerInch(LengthUnits units) throws jxthrowable {
        LengthUnitType type = units == null ? null : units.GetType();
        if (type == LengthUnitType.LENGTHUNIT_INCH) return 1.0;
        if (type == LengthUnitType.LENGTHUNIT_FOOT) return 1.0 / 12.0;
        if (type == LengthUnitType.LENGTHUNIT_MILE) return 1.0 / 63360.0;
        if (type == LengthUnitType.LENGTHUNIT_MM) return 25.4;
        if (type == LengthUnitType.LENGTHUNIT_CM) return 2.54;
        if (type == LengthUnitType.LENGTHUNIT_M) return 0.0254;
        if (type == LengthUnitType.LENGTHUNIT_MCM) return 25400.0;
        if (type == LengthUnitType.LENGTHUNIT_NM) return 25400000.0;
        if (type == LengthUnitType.LENGTHUNIT_KM) return 0.0000254;
        return Double.NaN;
    }

    private static Point3D freeAnchor(DetailSymbolDefItem definition) throws jxthrowable {
        SymbolDefAttachments attachments = definition.GetInstructions().GetAttachments();
        for (int index = 0; attachments != null && index < attachments.getarraysize(); index++) {
            SymbolDefAttachment attachment = attachments.get(index);
            if (attachment.GetType() == SymbolDefAttachmentType.SYMDEFATTACH_FREE) return attachment.GetAttachmentPoint();
        }
        return null;
    }

    private static boolean usableScreenRadius(double value) {
        return value >= 1 && value < 500;
    }

    private static double distance(Point3D first, Point3D second) throws jxthrowable {
        return Math.hypot(first.get(0) - second.get(0), first.get(1) - second.get(1));
    }

    private MouseStatus pickWithOutline(BalloonOutline outline) throws jxthrowable {
        GraphicsMode priorMode = session.GetCurrentGraphicsMode();
        StdColor priorColor = session.GetCurrentGraphicsColor();
        Window window = session.GetCurrentWindow();
        Vector3D[] arcDirections = new Vector3D[] {
            direction(1, 0), direction(0, 1), direction(-1, 0), direction(0, -1)
        };
        Point3D preview = null;
        try {
            session.SetCurrentGraphicsMode(GraphicsMode.DRAW_GRAPHICS_NORMAL);
            session.SetCurrentGraphicsColor(StdColor.COLOR_HIGHLIGHT);
            while (activeDrawingSheet() == sheet) {
                MouseStatus pick = session.UIGetCurrentMouseStatus(false);
                if (pick == null || activeDrawingSheet() != sheet) return null;
                MouseButton button = pick.GetSelectedButton();
                if (button == MouseButton.MOUSE_BTN_LEFT || button == MouseButton.MOUSE_BTN_LEFT_DOUBLECLICK
                        || button == MouseButton.MOUSE_BTN_MIDDLE || button == MouseButton.MOUSE_BTN_RIGHT) {
                    return pick;
                }
                Point3D mouse = pick.GetPosition();
                if (mouse == null) continue;
                if (preview != null && window != null) window.Repaint();
                preview = point(mouse.get(0) + outline.offsetX, mouse.get(1) + outline.offsetY, mouse.get(2));
                for (int index = 0; index < arcDirections.length; index++) {
                    session.DrawArc2D(preview, outline.radius, arcDirections[index],
                        arcDirections[(index + 1) % arcDirections.length]);
                }
                session.FlushCurrentWindow();
            }
            return null;
        } finally {
            try {
                if (preview != null && window != null && activeDrawingSheet() == sheet) {
                    window.Repaint();
                    session.FlushCurrentWindow();
                }
            } catch (jxthrowable ignored) {
                // A redraw may invalidate the temporary graphics during a sheet switch.
            } finally {
                try { session.SetCurrentGraphicsMode(priorMode); }
                finally { session.SetCurrentGraphicsColor(priorColor); }
            }
        }
    }

    private static Vector3D direction(double x, double y) throws jxthrowable {
        Vector3D vector = Vector3D.create();
        vector.set(0, x);
        vector.set(1, y);
        vector.set(2, 0.0);
        return vector;
    }

    private static final class BalloonOutline {
        final double offsetX;
        final double offsetY;
        final double radius;

        BalloonOutline(double offsetX, double offsetY, double radius) {
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            this.radius = radius;
        }
    }

    int align(boolean vertically) throws Exception {
        List<BalloonChoice> balloons = sheetBalloons();
        if (balloons.size() < 2) {
            throw new IllegalArgumentException("Place at least two numbered balloons on the active sheet to align them.");
        }
        BalloonChoice[] choices = balloons.toArray(new BalloonChoice[balloons.size()]);
        JList<BalloonChoice> targets = new JList<BalloonChoice>(choices);
        Set<Integer> selected = selectedSymbolIds();
        for (int index = 0; index < choices.length; index++) {
            if (selected.contains(Integer.valueOf(choices[index].id))) targets.addSelectionInterval(index, index);
        }
        JComboBox<BalloonChoice> referenceField = new JComboBox<BalloonChoice>(choices);
        referenceField.setSelectedIndex(-1);
        JPanel referencePanel = new JPanel(new BorderLayout(6, 0));
        referencePanel.add(new JLabel("Reference balloon"), BorderLayout.WEST);
        referencePanel.add(referenceField, BorderLayout.CENTER);
        JScrollPane scroll = new JScrollPane(targets);
        scroll.setPreferredSize(new Dimension(390, 200));
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.add(new JLabel("Select balloons to move. Use Ctrl or Shift to select several."), BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(referencePanel, BorderLayout.SOUTH);
        String action = vertically ? "Align Vertically" : "Align Horizontally";
        BalloonChoice reference;
        List<BalloonChoice> toMove;
        while (true) {
            JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
                new Object[] {action, "Cancel"}, action);
            if (!action.equals(NexusDialogs.show(pane, action))) return 0;
            reference = (BalloonChoice) referenceField.getSelectedItem();
            toMove = targets.getSelectedValuesList();
            if (reference != null && toMove.size() > (toMove.contains(reference) ? 1 : 0)) break;
            NexusDialogs.warning("Choose a reference and at least one other balloon to move.", action);
        }
        requireActiveSheet();
        Point3D anchor = requirePosition(refreshedInstructions(reference));
        int axis = vertically ? 0 : 1;
        List<BalloonMove> moves = new ArrayList<BalloonMove>();
        for (BalloonChoice choice : toMove) {
            if (choice == reference) continue;
            DetailSymbolInstInstructions original = refreshedInstructions(choice);
            Point3D before = requirePosition(original);
            if (Math.abs(before.get(axis) - anchor.get(axis)) < POSITION_TOLERANCE) continue;
            Point3D after = point(vertically ? anchor.get(0) : before.get(0),
                vertically ? before.get(1) : anchor.get(1), before.get(2));
            moves.add(new BalloonMove(choice, original, after));
        }
        if (moves.isEmpty()) {
            NexusDialogs.info("The selected balloons are already aligned with the reference.", action);
            return 0;
        }
        if (!NexusJLink.beginBalloonEdit(drawing)) return 0;
        int attempted = 0;
        try {
            for (BalloonMove move : moves) {
                DetailSymbolInstInstructions updated = refreshedInstructions(move.balloon);
                replaceItemAttachment(updated, attachmentAt(itemAttachment(updated), move.after));
                attempted++;
                move.balloon.item.Modify(updated);
                move.balloon.item.Show();
            }
            refreshSheet();
            for (BalloonMove move : moves) {
                DetailSymbolInstInstructions current = refreshedInstructions(move.balloon);
                Point3D actual = requirePosition(current);
                if (Math.abs(actual.get(0) - move.after.get(0)) > POSITION_TOLERANCE
                        || Math.abs(actual.get(1) - move.after.get(1)) > POSITION_TOLERANCE) {
                    throw new IllegalArgumentException("Creo could not move " + move.balloon + " to the requested position.");
                }
                if (!retainsReference(itemAttachment(move.original), itemAttachment(current))) {
                    throw new IllegalArgumentException("Creo could not keep the object reference for " + move.balloon + ".");
                }
            }
        } catch (Exception error) {
            for (int index = attempted - 1; index >= 0; index--) {
                BalloonMove move = moves.get(index);
                try {
                    move.balloon.item.Modify(move.original);
                    move.balloon.item.Show();
                } catch (jxthrowable restoreError) {
                    error.addSuppressed(restoreError);
                }
            }
            try {
                refreshSheet();
            } catch (jxthrowable refreshError) {
                error.addSuppressed(refreshError);
            }
            throw error;
        } finally {
            NexusJLink.endEditCommand();
        }
        return moves.size();
    }

    private void refreshSheet() throws jxthrowable {
        drawing.RegenerateSheet(sheet);
        Window window = session.GetCurrentWindow();
        if (window != null) window.Repaint();
    }

    private Set<Integer> selectedSymbolIds() throws jxthrowable {
        Set<Integer> ids = new HashSet<Integer>();
        try {
            SelectionBuffer buffer = session.GetCurrentSelectionBuffer();
            Selections selections = buffer == null ? null : buffer.GetContents();
            for (int index = 0; selections != null && index < selections.getarraysize(); index++) {
                ModelItem item = selections.get(index).GetSelItem();
                if (item != null && item.GetType() == ModelItemType.ITEM_DTL_SYM_INSTANCE) ids.add(Integer.valueOf(item.GetId()));
            }
        } catch (XToolkitNotFound empty) {
            // Creo can omit the selection buffer when there is no preselection.
        }
        return ids;
    }

    private List<BalloonChoice> sheetBalloons() throws jxthrowable {
        List<BalloonChoice> result = new ArrayList<BalloonChoice>();
        DetailItems items = listItems(DetailType.DETAIL_SYM_INSTANCE, Integer.valueOf(sheet));
        for (int index = 0; items != null && index < items.getarraysize(); index++) {
            DetailItem item = items.get(index);
            if (item instanceof DetailSymbolInstItem) {
                DetailSymbolInstItem symbol = (DetailSymbolInstItem) item;
                String label = balloonNumber(symbol);
                if (label != null && attachmentPoint(itemAttachment(symbol.GetInstructions(true))) != null) {
                    result.add(new BalloonChoice(symbol, item.GetId(), label));
                }
            }
        }
        return result;
    }

    private DetailItems listItems(DetailType type, Integer sheetNumber) throws jxthrowable {
        try {
            return drawing.ListDetailItems(type, sheetNumber);
        } catch (XToolkitNotFound none) {
            return null;
        }
    }

    private DetailSymbolDefItem loadSymbol(File file) throws Exception {
        String filename = file.getName();
        int extension = filename.toLowerCase(Locale.ROOT).lastIndexOf(".sym");
        String name = filename.substring(0, extension);
        String suffix = filename.substring(extension + 4);
        Integer version = suffix.isEmpty() ? null : Integer.valueOf(suffix.substring(1));
        DetailItems definitions = listItems(DetailType.DETAIL_SYM_DEFINITION, null);
        for (int index = 0; definitions != null && index < definitions.getarraysize(); index++) {
            DetailSymbolDefItem definition = (DetailSymbolDefItem) definitions.get(index);
            if (name.equalsIgnoreCase(definition.GetInstructions().GetName())) return definition;
        }
        if (!file.isFile() && (version != null || !hasVersionedSymbol(file))) {
            throw new IllegalArgumentException("Cannot find the balloon symbol at " + file.getPath() + ".");
        }
        String directory = file.getParentFile().getAbsolutePath();
        DetailSymbolDefItem definition;
        try {
            definition = drawing.RetrieveSymbolDefinition(name, directory + File.separator, version, Boolean.FALSE);
        } catch (XToolkitNotFound | XToolkitBadInputs absolutePathUnsupported) {
            // The API also supports paths relative to the configured symbol directory.
            String original;
            try {
                original = session.GetConfigOption("pro_symbol_dir");
            } catch (XToolkitNotFound unset) {
                original = null;
            }
            if (original == null || original.isEmpty()) original = session.GetCurrentDirectory();
            session.SetConfigOption("pro_symbol_dir", directory);
            try {
                definition = drawing.RetrieveSymbolDefinition(name, "./", version, Boolean.FALSE);
            } finally {
                session.SetConfigOption("pro_symbol_dir", original);
            }
        }
        importedSymbol = true;
        return definition;
    }

    private static boolean hasVersionedSymbol(File file) {
        String prefix = file.getName().toLowerCase(Locale.ROOT) + ".";
        String[] names = file.getParentFile().list();
        if (names != null) {
            for (String name : names) {
                if (name.toLowerCase(Locale.ROOT).startsWith(prefix) && name.substring(prefix.length()).matches("\\d+")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static DetailSymbolDefItem requireFreeSymbol(DetailSymbolDefItem definition) throws jxthrowable {
        SymbolDefAttachments attachments = definition.GetInstructions().GetAttachments();
        for (int index = 0; attachments != null && index < attachments.getarraysize(); index++) {
            if (attachments.get(index).GetType() == SymbolDefAttachmentType.SYMDEFATTACH_FREE) return definition;
        }
        throw new IllegalArgumentException("This symbol must support free placement on a drawing sheet.");
    }

    private DetailSymbolInstInstructions balloonInstructions(DetailSymbolDefItem definition, Attachment attachment, String number)
            throws jxthrowable {
        DetailSymbolInstInstructions instructions = pfcDetail.DetailSymbolInstInstructions_Create(definition);
        instructions.SetAttachOnDefType(SymbolDefAttachmentType.SYMDEFATTACH_FREE);
        replaceItemAttachment(instructions, attachment);
        DetailVariantTexts values = DetailVariantTexts.create();
        values.insert(0, pfcDetail.DetailVariantText_Create(NUMBER_PROMPT, number));
        instructions.SetTextValues(values);
        return instructions;
    }

    private void createBalloon(DetailSymbolDefItem definition, Attachment attachment, String number) throws Exception {
        DetailSymbolInstInstructions instructions = balloonInstructions(definition, attachment, number);
        DetailSymbolInstItem balloon;
        try {
            balloon = (DetailSymbolInstItem) drawing.CreateDetailItem(instructions);
        } catch (jxthrowable error) {
            if (attachment instanceof OffsetAttachment) {
                throw new IllegalArgumentException("Creo could not attach the balloon to this object. Pick another drawing reference. "
                    + error.toString(), error);
            }
            throw error;
        }
        try {
            balloon.Show();
            if (!number.equals(balloonNumber(balloon))) {
                throw new IllegalArgumentException("The symbol must expose variable text named " + NUMBER_PROMPT + ".");
            }
            if (!retainsReference(attachment, itemAttachment(balloon.GetInstructions(true)))) {
                throw new IllegalArgumentException("Creo did not retain the object attachment. Pick another drawing reference.");
            }
        } catch (Exception error) {
            try {
                balloon.Delete();
            } catch (jxthrowable cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    static String balloonNumber(DetailSymbolInstItem balloon) throws jxthrowable {
        DetailVariantTexts values = balloon.GetInstructions(false).GetTextValues();
        for (int index = 0; values != null && index < values.getarraysize(); index++) {
            DetailVariantText value = values.get(index);
            if (NUMBER_PROMPT.equalsIgnoreCase(value.GetPrompt())) {
                String label = value.GetValue();
                return label == null ? "" : label.trim();
            }
        }
        return null;
    }

    static Selection balloonReference(DetailSymbolInstItem balloon) throws jxthrowable {
        Attachment attached = itemAttachment(balloon.GetInstructions(true));
        return attached instanceof OffsetAttachment ? ((OffsetAttachment) attached).GetAttachedGeometry() : null;
    }

    private DetailSymbolInstInstructions refreshedInstructions(BalloonChoice balloon) throws jxthrowable {
        DetailSymbolInstItem current = (DetailSymbolInstItem) drawing.GetDetailItem(DetailType.DETAIL_SYM_INSTANCE, balloon.id);
        if (current == null) throw new IllegalArgumentException(balloon + " is no longer on the drawing.");
        return current.GetInstructions(true);
    }

    private static Attachment itemAttachment(DetailSymbolInstInstructions instructions) throws jxthrowable {
        DetailLeaders placement = instructions.GetInstAttachment();
        return placement == null ? null : placement.GetItemAttachment();
    }

    private static Point3D attachmentPoint(Attachment attachment) throws jxthrowable {
        if (attachment instanceof FreeAttachment) return ((FreeAttachment) attachment).GetAttachmentPoint();
        if (attachment instanceof OffsetAttachment) return ((OffsetAttachment) attachment).GetAttachmentPoint();
        return null;
    }

    private static boolean retainsReference(Attachment expected, Attachment actual) throws jxthrowable {
        if (!(expected instanceof OffsetAttachment)) return true;
        if (!(actual instanceof OffsetAttachment)) return false;
        Selection expectedSelection = ((OffsetAttachment) expected).GetAttachedGeometry();
        Selection actualSelection = ((OffsetAttachment) actual).GetAttachedGeometry();
        if (expectedSelection == null || actualSelection == null) return false;
        ModelItem source = expectedSelection.GetSelItem();
        ModelItem stored = actualSelection.GetSelItem();
        return source != null && stored != null && source.GetType() == stored.GetType() && source.GetId() == stored.GetId();
    }

    private static Point3D requirePosition(DetailSymbolInstInstructions instructions) throws jxthrowable {
        Point3D position = attachmentPoint(itemAttachment(instructions));
        if (position != null) return position;
        throw new IllegalArgumentException("Creo did not return a movable position for the balloon.");
    }

    private static Attachment attachmentAt(Attachment original, Point3D point) throws jxthrowable {
        if (original instanceof OffsetAttachment) {
            return pfcDetail.OffsetAttachment_Create(((OffsetAttachment) original).GetAttachedGeometry(), point);
        }
        FreeAttachment moved = pfcDetail.FreeAttachment_Create(point);
        View2D view = ((FreeAttachment) original).GetView();
        if (view != null) moved.SetView(view);
        return moved;
    }

    private static void replaceItemAttachment(DetailSymbolInstInstructions instructions, Attachment attachment)
            throws jxthrowable {
        DetailLeaders previous = instructions.GetInstAttachment();
        DetailLeaders placement = pfcDetail.DetailLeaders_Create();
        if (previous != null) {
            Attachments leaders = previous.GetLeaders();
            Double elbow = previous.GetElbowLength();
            if (leaders != null) placement.SetLeaders(leaders);
            if (elbow != null) placement.SetElbowLength(elbow);
        }
        placement.SetItemAttachment(attachment);
        instructions.SetInstAttachment(placement);
    }

    private static Point3D point(double x, double y, double z) throws jxthrowable {
        Point3D point = Point3D.create();
        point.set(0, x);
        point.set(1, y);
        point.set(2, z);
        return point;
    }

    private void requireActiveSheet() throws jxthrowable {
        if (activeDrawingSheet() != sheet) {
            throw new IllegalArgumentException("Return to the original drawing sheet and try again.");
        }
    }

    private int activeDrawingSheet() throws jxthrowable {
        Model active = session.GetCurrentModel();
        if (active == null) active = session.GetActiveModel();
        return active instanceof Model2D && drawing.GetFileName().equalsIgnoreCase(active.GetFileName())
            ? drawing.GetCurrentSheetNumber() : 0;
    }

    private static final class BalloonChoice {
        final DetailSymbolInstItem item;
        final int id;
        final String label;

        BalloonChoice(DetailSymbolInstItem item, int id, String label) {
            this.item = item;
            this.id = id;
            this.label = label;
        }

        public String toString() { return "Balloon " + label + " (symbol " + id + ")"; }
    }

    private static final class BalloonMove {
        final BalloonChoice balloon;
        final DetailSymbolInstInstructions original;
        final Point3D after;

        BalloonMove(BalloonChoice balloon, DetailSymbolInstInstructions original, Point3D after) {
            this.balloon = balloon;
            this.original = original;
            this.after = after;
        }
    }
}
