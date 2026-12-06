import java.awt.BorderLayout;
import java.awt.GridLayout;
import java.io.File;
import java.util.Locale;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;

import com.ptc.cipjava.stringseq;
import com.ptc.pfc.pfcExceptions.XToolkitAbort;
import com.ptc.pfc.pfcExceptions.XToolkitUserAbort;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;

/** Coordinates the ballooning dialog and native Creo picking on the command thread. */
public final class NexusBallooningService {
    private static final String TITLE = "Nexus Ballooning";
    private static final String PLACE_FREE = "Place Free";
    private static final String PLACE_ON_OBJECT = "Place on Object";
    private static final String VERTICAL = "Align Vertically";
    private static final String HORIZONTAL = "Align Horizontally";
    private static final String ANALYSIS = "Drawing Analysis";

    private NexusBallooningService() { }

    public static void open(Session session) throws Exception {
        Model active = session.GetCurrentModel();
        if (!(active instanceof Model2D)) {
            NexusDialogs.warning("Open a Creo drawing before starting Ballooning.", TITLE);
            return;
        }
        Model2D drawing = (Model2D) active;
        NexusDrawingCheckSettings savedSettings = NexusDrawingCheckSettings.load();
        String lastSymbol = savedSettings.value("balloon.symbolFile");
        JTextField symbol = new JTextField(lastSymbol == null ? System.getenv("NEXUS_BALLOON_SYMBOL") : lastSymbol, 28);
        String previousSymbol = symbol.getText();
        JTextField start = new JTextField("1", 5);
        JTextField step = new JTextField("1", 5);
        JTextField digits = new JTextField("1", 5);
        JComboBox<NexusBalloonEdits.Side> side = new JComboBox<NexusBalloonEdits.Side>(NexusBalloonEdits.Side.values());
        JTextField clearance = new JTextField(5);
        clearance.setToolTipText("Distance to the balloon center in the active sheet's units. Leave blank for automatic spacing.");
        JCheckBox skipUsed = new JCheckBox("Skip numbers already used in this drawing", true);
        JLabel status = new JLabel(" ");

        JPanel settings = new JPanel(new GridLayout(0, 2, 8, 6));
        settings.add(new JLabel("Symbol file"));
        settings.add(symbol);
        settings.add(new JLabel("Starting number"));
        settings.add(start);
        settings.add(new JLabel("Increment"));
        settings.add(step);
        settings.add(new JLabel("Minimum digits"));
        settings.add(digits);
        settings.add(new JLabel("Side of selected object"));
        settings.add(side);
        settings.add(new JLabel("Object clearance (sheet units, blank = auto)"));
        settings.add(clearance);
        JPanel panel = new JPanel(new BorderLayout(6, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        panel.add(new JLabel("<html>Place Free uses a drawing click. Place on Object lets you pick a drawing reference.<br>"
            + "To align, choose the balloons to move and a reference balloon from the current sheet.</html>"), BorderLayout.NORTH);
        panel.add(settings, BorderLayout.CENTER);
        JPanel footer = new JPanel(new BorderLayout(4, 4));
        footer.add(skipUsed, BorderLayout.NORTH);
        footer.add(status, BorderLayout.SOUTH);
        panel.add(footer, BorderLayout.SOUTH);

        while (true) {
            JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
                new Object[] {PLACE_FREE, PLACE_ON_OBJECT, VERTICAL, HORIZONTAL, ANALYSIS, "Close"}, PLACE_FREE);
            Object action = NexusDialogs.show(pane, TITLE);
            if (!previousSymbol.equals(symbol.getText())) {
                rememberSymbol(savedSettings, symbol.getText());
                previousSymbol = symbol.getText();
            }
            boolean place = PLACE_FREE.equals(action) || PLACE_ON_OBJECT.equals(action);
            if (!place && !VERTICAL.equals(action) && !HORIZONTAL.equals(action) && !ANALYSIS.equals(action)) return;
            if (ANALYSIS.equals(action)) {
                NexusBalloonReviewDialog.show(NexusDrawingExtractor.extract(drawing, savedSettings));
                continue;
            }
            int sheet = drawing.GetCurrentSheetNumber();
            NexusBalloonEdits edits = new NexusBalloonEdits(session, drawing, sheet);
            status.setText(" ");
            try {
                if (place) {
                    File file = symbolFile(symbol.getText());
                    Numbering numbering = new Numbering(number(start, "Starting number", 0, Integer.MAX_VALUE),
                        number(step, "Increment", 1, Integer.MAX_VALUE), number(digits, "Minimum digits", 1, 10));
                    try {
                        NexusBalloonEdits.Side placementSide = PLACE_ON_OBJECT.equals(action)
                            ? (NexusBalloonEdits.Side) side.getSelectedItem() : null;
                        Double distance = placementSide == null ? null : clearance(clearance.getText());
                        edits.place(file, numbering, skipUsed.isSelected(), placementSide, distance);
                    } finally {
                        if (numbering.placed > 0) {
                            start.setText(String.valueOf(numbering.next));
                            status.setText("Placed " + numbering.placed + " balloon(s) on sheet " + sheet + ".");
                        }
                    }
                } else {
                    int moved = edits.align(VERTICAL.equals(action));
                    if (moved > 0) status.setText("Aligned " + moved + " balloon(s) on sheet " + sheet + ".");
                }
            } catch (XToolkitAbort | XToolkitUserAbort canceled) {
                // Ending a Creo pick leaves earlier completed placements in the drawing.
            } catch (IllegalArgumentException error) {
                NexusDialogs.warning(error.getMessage(), TITLE);
            }
        }
    }

    private static void rememberSymbol(NexusDrawingCheckSettings settings, String value) throws Exception {
        String path;
        try {
            path = value.trim().isEmpty() ? "" : symbolFile(value).getPath();
        } catch (IllegalArgumentException invalid) {
            return;
        }
        if (!path.equals(settings.value("balloon.symbolFile"))) {
            settings.put("balloon.symbolFile", path);
            settings.save();
        }
    }

    static void prompt(Session session, String key, String value) throws Exception {
        stringseq arguments = null;
        if (value != null) {
            arguments = stringseq.create();
            arguments.insert(0, value);
        }
        session.UIDisplayMessage("nexus_jlink.txt", key, arguments);
    }

    private static File symbolFile(String path) {
        String entered = path.trim();
        if (entered.length() > 1 && entered.startsWith("\"") && entered.endsWith("\"")) {
            entered = entered.substring(1, entered.length() - 1);
        }
        File file = new File(entered);
        if (!file.isAbsolute() || !file.getName().matches("(?i).+\\.sym(?:\\.\\d+)?")) {
            throw new IllegalArgumentException("Enter the full path to a Creo .sym file.");
        }
        return file;
    }

    private static int number(JTextField field, String name, int min, int max) {
        try {
            int value = Integer.parseInt(field.getText().trim());
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException invalid) { }
        throw new IllegalArgumentException(name + " must be a whole number from " + min + " to " + max + ".");
    }

    private static Double clearance(String entered) {
        String value = entered.trim();
        if (value.isEmpty()) return null;
        try {
            double distance = Double.parseDouble(value.replace(',', '.'));
            if (distance >= 0 && !Double.isInfinite(distance)) return Double.valueOf(distance);
        } catch (NumberFormatException invalid) { }
        throw new IllegalArgumentException("Enter a nonnegative clearance in the active sheet's units.");
    }

    static final class Numbering {
        long next;
        int placed;
        final int step;
        private final int digits;

        Numbering(int start, int step, int digits) {
            next = start;
            this.step = step;
            this.digits = digits;
        }

        String label() { return String.format(Locale.ROOT, "%0" + digits + "d", next); }

        void recordPlacement() {
            placed++;
            next += step;
        }
    }
}
