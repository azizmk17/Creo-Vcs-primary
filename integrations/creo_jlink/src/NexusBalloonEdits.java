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
import com.ptc.pfc.pfcAssembly.ComponentPath;
import com.ptc.pfc.pfcBase.Envelope2D;
import com.ptc.pfc.pfcBase.Point2D;
import com.ptc.pfc.pfcBase.Point3D;
import com.ptc.pfc.pfcBase.Transform3D;
import com.ptc.pfc.pfcDetail.Attachment;
import com.ptc.pfc.pfcDetail.Attachments;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailLeaders;
import com.ptc.pfc.pfcDetail.DetailNoteItem;
import com.ptc.pfc.pfcDetail.DetailSymbolDefItem;
import com.ptc.pfc.pfcDetail.DetailSymbolInstInstructions;
import com.ptc.pfc.pfcDetail.DetailSymbolInstItem;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDetail.DetailVariantText;
import com.ptc.pfc.pfcDetail.DetailVariantTexts;
import com.ptc.pfc.pfcDetail.FreeAttachment;
import com.ptc.pfc.pfcDetail.OffsetAttachment;
import com.ptc.pfc.pfcDetail.SymbolDefAttachmentType;
import com.ptc.pfc.pfcDetail.SymbolDefAttachments;
import com.ptc.pfc.pfcDetail.pfcDetail;
import com.ptc.pfc.pfcDimension2D.Dimension2D;
import com.ptc.pfc.pfcDimension2D.Dimension2Ds;
import com.ptc.pfc.pfcExceptions.XToolkitBadInputs;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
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
import com.ptc.pfc.pfcView2D.View2D;
import com.ptc.pfc.pfcWindow.Window;

/** Creates and moves sheet-level numbered detail symbols through the Creo drawing API. */
final class NexusBalloonEdits {
    private static final String NUMBER_PROMPT = "balloon_number";
    private static final double POSITION_TOLERANCE = 0.01;
    private final Session session;
    private final Model2D drawing;
    private final int sheet;

    NexusBalloonEdits(Session session, Model2D drawing, int sheet) {
        this.session = session;
        this.drawing = drawing;
        this.sheet = sheet;
    }

    void place(File symbolFile, NexusBallooningService.Numbering numbering, boolean skipUsed, Side side,
            Double clearance) throws Exception {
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
        boolean authorized = false;
        try {
            while (true) {
                while (numbering.next <= Integer.MAX_VALUE && used.contains(Integer.valueOf((int) numbering.next))) {
                    numbering.next += numbering.step;
                }
                if (numbering.next > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("There are no remaining numbers in this sequence.");
                }
                String number = numbering.label();
                Attachment attachment = side == null ? pickFree(number) : pickObject(number, side, clearance);
                if (attachment == null) break;
                if (!authorized) {
                    if (!NexusJLink.beginBalloonEdit(drawing)) return;
                    authorized = true;
                    definition = loadSymbol(symbolFile);
                }
                createBalloon(definition, attachment, number);
                numbering.recordPlacement();
            }
        } finally {
            if (authorized) NexusJLink.endEditCommand();
        }
    }

    private Attachment pickFree(String number) throws Exception {
        NexusBallooningService.prompt(session, "NexusBalloonPlacePrompt", number);
        MouseStatus pick = session.UIGetNextMousePick(null);
        if (pick == null || pick.GetSelectedButton() != MouseButton.MOUSE_BTN_LEFT) return null;
        requireActiveSheet();
        return pfcDetail.FreeAttachment_Create(pick.GetPosition());
    }

    private Attachment pickObject(String number, Side side, Double clearance) throws Exception {
        NexusBallooningService.prompt(session, "NexusBalloonObjectPrompt", number);
        SelectionOptions options = pfcSelect.SelectionOptions_Create("dimension,ref_dim,any_note,dtl_symbol,edge,curve,point,surface");
        options.SetMaxNumSels(Integer.valueOf(1));
        Selections selections = session.Select(options, null);
        if (selections == null || selections.getarraysize() == 0) return null;
        requireActiveSheet();
        Selection selected = selections.get(0);
        Point3D anchor = objectPoint(selected, side);
        if (anchor == null) throw new IllegalArgumentException("Creo could not locate this object on the sheet. Pick a visible dimension, note, symbol, or model edge.");
        double gap = clearance == null ? Math.max(20.0, 4.0 * drawing.GetTextHeight()) : screenClearance(side, clearance.doubleValue());
        return pfcDetail.OffsetAttachment_Create(selected,
            point(anchor.get(0) + side.x * gap, anchor.get(1) + side.y * gap, 0.0));
    }

    private double screenClearance(Side side, double distance) throws jxthrowable {
        Transform3D toSheet = drawing.GetSheetTransform(sheet);
        Point3D origin = toSheet.TransformPoint(point(0, 0, 0));
        Point3D unit = toSheet.TransformPoint(point(side.x, side.y, 0));
        double scale = Math.hypot(unit.get(0) - origin.get(0), unit.get(1) - origin.get(1));
        if (!(scale > 0) || Double.isInfinite(distance / scale)) {
            throw new IllegalArgumentException("Creo could not convert the clearance from the active sheet's units.");
        }
        return distance / scale;
    }

    private Point3D objectPoint(Selection selected, Side side) throws jxthrowable {
        ModelItem item = selected.GetSelItem();
        View2D view;
        try {
            view = selected.GetSelView2D();
        } catch (XToolkitNotFound noView) {
            view = null;
        }
        if (view != null && view.GetSheetNumber() != sheet) return null;
        if (item instanceof Dimension2D) return ((Dimension2D) item).GetLocation();
        if (item instanceof DetailSymbolInstItem) {
            return attachmentPoint(itemAttachment(((DetailSymbolInstItem) item).GetInstructions(true)));
        }
        if (item instanceof DetailNoteItem) return notePoint((DetailNoteItem) item, side);
        if (item == null) return null;
        ModelItemType type = item.GetType();
        if (type == ModelItemType.ITEM_DIMENSION || type == ModelItemType.ITEM_REF_DIMENSION) {
            if (!(item.GetDBParent() instanceof Model)) return null;
            Dimension2Ds shown = drawing.ListShownDimensions((Model) item.GetDBParent(), type);
            for (int index = 0; shown != null && index < shown.getarraysize(); index++) {
                Dimension2D dimension = shown.get(index);
                if (dimension.GetId() == item.GetId()) {
                    View2D ownerView = dimension.GetView();
                    if (ownerView != null && ownerView.GetSheetNumber() == sheet) return dimension.GetLocation();
                }
            }
            return null;
        }
        Point3D point = selected.GetPoint();
        if (point == null || view == null) return null;
        ComponentPath path;
        try {
            path = selected.GetPath();
        } catch (XToolkitNotFound rootModel) {
            path = null;
        }
        if (path != null) point = path.GetTransform(true).TransformPoint(point);
        return view.GetTransform().TransformPoint(point);
    }

    private static Point3D notePoint(DetailNoteItem note, Side side) throws jxthrowable {
        Envelope2D outline = note.GetLineEnvelope(0);
        if (outline == null) return null;
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 4; corner++) {
            Point2D coordinate = outline.get(corner / 2).get(corner % 2);
            double x = coordinate.get(0);
            double y = coordinate.get(1);
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
        }
        double x = side.x < 0 ? minX : side.x > 0 ? maxX : (minX + maxX) / 2;
        double y = side.y < 0 ? minY : side.y > 0 ? maxY : (minY + maxY) / 2;
        return point(x, y, 0.0);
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
            if (name.equalsIgnoreCase(definition.GetInstructions().GetName())) return requireFreeSymbol(definition);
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
        return requireFreeSymbol(definition);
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

    private void createBalloon(DetailSymbolDefItem definition, Attachment attachment, String number) throws Exception {
        DetailSymbolInstInstructions instructions = pfcDetail.DetailSymbolInstInstructions_Create(definition);
        instructions.SetAttachOnDefType(SymbolDefAttachmentType.SYMDEFATTACH_FREE);
        replaceItemAttachment(instructions, attachment);
        DetailVariantTexts values = DetailVariantTexts.create();
        values.insert(0, pfcDetail.DetailVariantText_Create(NUMBER_PROMPT, number));
        instructions.SetTextValues(values);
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
        Model active = session.GetCurrentModel();
        if (!(active instanceof Model2D) || !drawing.GetFileName().equalsIgnoreCase(active.GetFileName())
                || drawing.GetCurrentSheetNumber() != sheet) {
            throw new IllegalArgumentException("Return to the original drawing sheet and try again.");
        }
    }

    enum Side {
        LEFT("Left", -1, 0), RIGHT("Right", 1, 0), ABOVE("Above", 0, 1), BELOW("Below", 0, -1);

        final String label;
        final int x, y;

        Side(String label, int x, int y) {
            this.label = label;
            this.x = x;
            this.y = y;
        }

        public String toString() { return label; }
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
