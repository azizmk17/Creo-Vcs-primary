import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseEvent;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.event.TableModelEvent;
import javax.swing.event.TableModelListener;
import javax.swing.table.DefaultTableModel;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;

/** Local, drawing-version-specific inspection recorded by the reviewer. */
final class NexusDrawingValidation {
    private static final String TITLE = "Drawing Validation";
    private static final String RULES_KEY = "validation.steps";
    private static final String DRAWING_CHECK = "Check Drawing";
    private static final String BALLOON_CHECK = "Balloon Analysis";
    private static final String EDIT = "Edit Checklist";

    private static final Color READY_TEXT = new Color(21, 96, 55);
    private static final Color READY_BACKGROUND = new Color(227, 246, 234);
    private static final Color PENDING_TEXT = new Color(116, 72, 13);
    private static final Color PENDING_BACKGROUND = new Color(255, 245, 220);

    private NexusDrawingValidation() { }

    static void open(Session session, Model2D drawing, NexusApiClient api) throws Exception {
        Reviewer reviewer = reviewer(api);
        String name = drawing.GetFileName();
        String previousKey = null;
        DefaultTableModel previous = null;

        while (true) {
            NexusDrawingCheckSettings settings = NexusDrawingCheckSettings.load();
            List<Object> steps = steps(settings);
            String key = reviewKey(drawing, reviewer, steps);
            DefaultTableModel review = previous != null && sameKey(key, previousKey)
                ? previous : reviewModel(steps, reviewFile(key));
            previousKey = key;
            previous = review;

            JPanel panel = new JPanel(new BorderLayout(8, 8));
            panel.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
            JPanel header = new JPanel(new BorderLayout(4, 4));
            JLabel identity = new JLabel(name + "    |    Reviewer " + reviewer.label);
            identity.setFont(identity.getFont().deriveFont(Font.BOLD));
            header.add(identity, BorderLayout.NORTH);
            final JLabel status = new JLabel();
            status.setOpaque(true);
            status.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
            status.setFont(status.getFont().deriveFont(Font.BOLD));
            updateStatus(status, review);
            final DefaultTableModel reviewRows = review;
            TableModelListener statusListener = new TableModelListener() {
                public void tableChanged(TableModelEvent event) { updateStatus(status, reviewRows); }
            };
            review.addTableModelListener(statusListener);
            header.add(status, BorderLayout.SOUTH);
            panel.add(header, BorderLayout.NORTH);

            JTable table = table(review);
            table.getColumnModel().getColumn(0).setMaxWidth(80);
            table.getColumnModel().getColumn(1).setPreferredWidth(170);
            table.getColumnModel().getColumn(2).setPreferredWidth(235);
            table.getColumnModel().getColumn(3).setPreferredWidth(255);
            JScrollPane scroll = new JScrollPane(table);
            scroll.setPreferredSize(new Dimension(800, 305));
            panel.add(scroll, BorderLayout.CENTER);
            panel.add(new JLabel(key == null
                ? "Creo did not provide a version stamp. Progress is available while this review is open."
                : "Check off each step after reviewing it. Use Notes to record measurements or findings."),
                BorderLayout.SOUTH);

            JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
                new Object[] {DRAWING_CHECK, BALLOON_CHECK, EDIT, "Save & Close"}, "Save & Close");
            Object action = NexusDialogs.show(pane, TITLE);
            if (table.isEditing() && !table.getCellEditor().stopCellEditing()) table.getCellEditor().cancelCellEditing();
            review.removeTableModelListener(statusListener);
            table.setModel(new DefaultTableModel());
            if (!sameKey(key, reviewKey(drawing, reviewer, steps))) {
                previous = null;
                NexusDialogs.warning("The drawing changed during inspection. Review the current version before marking it ready.", TITLE);
                continue;
            }
            saveReview(reviewFile(key), review);

            if (DRAWING_CHECK.equals(action)) {
                NexusDrawingCheck.run(drawing, api);
            } else if (BALLOON_CHECK.equals(action)) {
                NexusBalloonReviewDialog.show(NexusDrawingExtractor.extract(drawing, settings));
            } else if (EDIT.equals(action)) {
                NexusDrawingCheckSettings.open(session, drawing, api, true);
                if (!MiniJson.stringify(steps).equals(MiniJson.stringify(steps(NexusDrawingCheckSettings.load())))) {
                    previous = null;
                }
            } else {
                return;
            }
        }
    }

    private static boolean sameKey(String key, String previous) {
        return key == null ? previous == null : key.equals(previous);
    }

    private static JTable table(DefaultTableModel model) {
        JTable table = new JTable(model) {
            private static final long serialVersionUID = 1L;
            public String getToolTipText(MouseEvent event) {
                int row = rowAtPoint(event.getPoint()), column = columnAtPoint(event.getPoint());
                if (row < 0 || column < 0) return null;
                Object value = getValueAt(row, column);
                return value instanceof String && !((String) value).isEmpty() ? value.toString() : null;
            }
        };
        table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        table.setFillsViewportHeight(true);
        table.setRowHeight(25);
        return table;
    }

    private static void updateStatus(JLabel label, DefaultTableModel review) {
        int count = review.getRowCount(), checked = 0;
        for (int row = 0; row < count; row++) {
            if (Boolean.TRUE.equals(review.getValueAt(row, 0))) checked++;
        }
        boolean ready = count > 0 && checked == count;
        label.setText(count == 0 ? "Define inspection steps in Edit Checklist"
            : (ready ? "\u2691 Ready for delivery" : "Inspection in progress") + "    |    " + checked + " of " + count + " complete");
        label.setForeground(ready ? READY_TEXT : PENDING_TEXT);
        label.setBackground(ready ? READY_BACKGROUND : PENDING_BACKGROUND);
    }

    private static List<Object> steps(NexusDrawingCheckSettings settings) {
        String saved = settings.text(RULES_KEY);
        return saved.isEmpty() ? new ArrayList<Object>() : MiniJson.array(MiniJson.parse(saved));
    }

    private static DefaultTableModel reviewModel(List<Object> steps, File file) throws Exception {
        Properties stored = new Properties();
        if (file != null && file.isFile()) {
            try (FileInputStream input = new FileInputStream(file)) { stored.load(input); }
        }
        DefaultTableModel model = new DefaultTableModel(
            new String[] {"Done", "Inspection step", "What to verify", "Reviewer notes"}, 0) {
            private static final long serialVersionUID = 1L;
            public Class<?> getColumnClass(int column) { return column == 0 ? Boolean.class : String.class; }
            public boolean isCellEditable(int row, int column) { return column == 0 || column == 3; }
        };
        for (int row = 0; row < steps.size(); row++) {
            Map<String, Object> step = MiniJson.object(steps.get(row));
            model.addRow(new Object[] {Boolean.valueOf(stored.getProperty("done." + row, "false")),
                MiniJson.text(step, "name"), MiniJson.text(step, "instructions"), stored.getProperty("notes." + row, "")});
        }
        return model;
    }

    private static String reviewKey(Model2D drawing, Reviewer reviewer, List<Object> steps) throws Exception {
        String stamp;
        try {
            stamp = drawing.GetVersionStamp();
        } catch (jxthrowable unavailable) {
            return null;
        }
        if (stamp == null || stamp.trim().isEmpty()) return null;
        String localDrawing = NexusDrawingMetadata.localDrawingScope(drawing);
        String identity = MiniJson.stringify(Arrays.asList(
            localDrawing.isEmpty() ? drawing.GetFileName() : localDrawing, stamp, reviewer.key, steps));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
        StringBuilder key = new StringBuilder(digest.length * 2);
        for (byte part : digest) {
            key.append(Character.forDigit((part & 0xff) >>> 4, 16));
            key.append(Character.forDigit(part & 0xf, 16));
        }
        return key.toString();
    }

    private static File reviewFile(String key) {
        return key == null ? null
            : new File(new File(NexusDrawingCheckSettings.settingsDirectory(), "drawing-validation"), key + ".properties");
    }

    private static void saveReview(File file, DefaultTableModel review) throws Exception {
        if (file == null || review.getRowCount() == 0) return;
        Properties values = new Properties();
        for (int row = 0; row < review.getRowCount(); row++) {
            values.setProperty("done." + row, String.valueOf(review.getValueAt(row, 0)));
            values.setProperty("notes." + row, cell(review, row, 3));
        }
        Files.createDirectories(file.getParentFile().toPath());
        File temporary = File.createTempFile("drawing-validation-", ".tmp", file.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                values.store(output, "Nexus Drawing Validation");
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }

    private static Reviewer reviewer(NexusApiClient api) {
        if (api != null) {
            try {
                Map<String, Object> context = api.getContext();
                if (MiniJson.bool(context, "logged_in")) {
                    Map<String, Object> user = MiniJson.object(context.get("user"));
                    String username = MiniJson.text(user, "username");
                    if (!username.isEmpty()) {
                        return new Reviewer("nexus:" + MiniJson.text(user, "id") + ":" + username, username);
                    }
                }
            } catch (Exception unavailable) {
                // Local inspection is also available without the Nexus bridge.
            }
        }
        String local = System.getProperty("user.name", "Local user");
        return new Reviewer("local:" + local.toLowerCase(Locale.ROOT), local);
    }

    private static String cell(DefaultTableModel model, int row, int column) {
        Object value = model.getValueAt(row, column);
        return value == null ? "" : value.toString().trim();
    }

    private static final class Reviewer {
        final String key, label;
        Reviewer(String key, String label) { this.key = key; this.label = label; }
    }

    static final class ChecklistEditor {
        final JPanel panel = new JPanel(new BorderLayout(6, 6));
        private final DefaultTableModel model = new DefaultTableModel(new String[] {"Inspection step", "What to verify"}, 0);
        private final JTable table = table(model);

        ChecklistEditor(NexusDrawingCheckSettings settings) {
            for (Object value : steps(settings)) {
                Map<String, Object> step = MiniJson.object(value);
                model.addRow(new Object[] {MiniJson.text(step, "name"), MiniJson.text(step, "instructions")});
            }
            table.getColumnModel().getColumn(1).setPreferredWidth(630);
            JButton add = new JButton("Add Step");
            add.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    if (!finishEditing()) return;
                    int row = model.getRowCount();
                    model.addRow(new Object[] {"", ""});
                    table.setRowSelectionInterval(row, row);
                    table.editCellAt(row, 0);
                    if (table.getEditorComponent() != null) table.getEditorComponent().requestFocusInWindow();
                }
            });
            JButton remove = new JButton("Remove Selected");
            remove.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    if (!finishEditing()) return;
                    int[] rows = table.getSelectedRows();
                    for (int index = rows.length - 1; index >= 0; index--) model.removeRow(rows[index]);
                }
            });
            JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
            actions.add(add);
            actions.add(remove);
            panel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
            panel.add(new JLabel("Define the required drawing inspection steps, such as material, thickness, color, and general notes."),
                BorderLayout.NORTH);
            panel.add(new JScrollPane(table), BorderLayout.CENTER);
            panel.add(actions, BorderLayout.SOUTH);
        }

        boolean finishEditing() { return !table.isEditing() || table.getCellEditor().stopCellEditing(); }

        void saveTo(NexusDrawingCheckSettings settings) {
            List<Object> definition = new ArrayList<Object>();
            for (int row = 0; row < model.getRowCount(); row++) {
                String name = cell(model, row, 0);
                if (name.isEmpty()) throw new IllegalArgumentException("Enter a name for every inspection step.");
                Map<String, Object> step = new LinkedHashMap<String, Object>();
                step.put("name", name);
                step.put("instructions", cell(model, row, 1));
                definition.add(step);
            }
            settings.put(RULES_KEY, MiniJson.stringify(definition));
        }
    }
}
