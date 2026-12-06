import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import javax.swing.BorderFactory;
import javax.swing.DefaultCellEditor;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.table.DefaultTableModel;

import com.ptc.pfc.pfcModel2D.Model2D;

/** Local settings shared by the drawing check command and its settings window. */
final class NexusDrawingCheckSettings {
    static final String REQUIRED = "Required";
    static final String FIXED = "Fixed text";
    static final String DRAWING_PARAMETER = "Drawing parameter";
    static final String MODEL_PARAMETER = "Model parameter";
    static final String NEXUS_ITEM = "Nexus Item";
    static final String[] SOURCES = {REQUIRED, FIXED, DRAWING_PARAMETER, MODEL_PARAMETER, NEXUS_ITEM};

    static final class TitleRule {
        final String field, source, value;
        final int row, column;

        TitleRule(String field, int row, int column, String source, String value) {
            this.field = field;
            this.row = row;
            this.column = column;
            this.source = source;
            this.value = value;
        }
    }

    private final Properties values = new Properties();

    static NexusDrawingCheckSettings load() throws Exception {
        NexusDrawingCheckSettings settings = new NexusDrawingCheckSettings();
        File file = settingsFile();
        if (file.isFile()) {
            try (FileInputStream input = new FileInputStream(file)) {
                settings.values.load(input);
            }
        }
        return settings;
    }

    String text(String key) { return values.getProperty(key, ""); }
    String value(String key) { return values.getProperty(key); }
    boolean enabled(String key, boolean fallback) {
        return Boolean.parseBoolean(values.getProperty(key, String.valueOf(fallback)));
    }

    List<TitleRule> titleRules() {
        List<TitleRule> result = new ArrayList<TitleRule>();
        int count = Integer.parseInt(values.getProperty("title.count", "0"));
        for (int index = 0; index < count; index++) {
            String key = "title." + index + ".";
            result.add(new TitleRule(text(key + "field"), Integer.parseInt(text(key + "row")),
                Integer.parseInt(text(key + "column")), text(key + "source"), text(key + "value")));
        }
        return result;
    }

    static void open(Model2D drawing, NexusApiClient api) throws Exception {
        NexusDrawingCheckSettings current = load();
        JTabbedPane tabs = new JTabbedPane();
        final JTextArea notes = new JTextArea(current.text("notes"), 10, 55);
        JCheckBox unresolved = new JCheckBox("Flag unresolved parameters in visible notes and mapped title block cells",
            current.enabled("unresolved", true));
        JPanel notePanel = new JPanel(new BorderLayout(6, 6));
        notePanel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        notePanel.add(new JLabel("One required phrase per line. Each phrase must appear in a visible note on any sheet."),
            BorderLayout.NORTH);
        notePanel.add(new JScrollPane(notes), BorderLayout.CENTER);
        notePanel.add(unresolved, BorderLayout.SOUTH);
        tabs.addTab("Notes", notePanel);

        JTextField format = new JTextField(current.text("format"));
        JTextField marker = new JTextField(current.text("marker"));
        JCheckBox everySheet = new JCheckBox("Check each matching sheet", current.enabled("everySheet", false));
        JPanel titleOptions = new JPanel(new GridLayout(0, 2, 6, 5));
        titleOptions.add(new JLabel("Format filename, optional (e.g. a3.frm)"));
        titleOptions.add(format);
        titleOptions.add(new JLabel("Text that identifies the title block table"));
        titleOptions.add(marker);
        titleOptions.add(new JLabel("Sheet scope (default is sheet 1)"));
        titleOptions.add(everySheet);
        final DefaultTableModel rules = new DefaultTableModel(
            new String[] {"Field", "Row", "Column", "Expected source", "Value or parameter"}, 0);
        for (TitleRule rule : current.titleRules()) {
            rules.addRow(new Object[] {rule.field, rule.row, rule.column, rule.source, rule.value});
        }
        final JTable table = new JTable(rules);
        table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
        table.getTableHeader().setToolTipText("Rows and columns start at 1, including the title block labels.");
        marker.setToolTipText("Optional when there is only one table on the sheet. Otherwise use text unique to your title block.");
        table.getColumnModel().getColumn(1).setMaxWidth(70);
        table.getColumnModel().getColumn(2).setMaxWidth(70);
        table.getColumnModel().getColumn(3).setCellEditor(new DefaultCellEditor(new JComboBox<String>(SOURCES)));
        JButton add = new JButton("Add Field");
        add.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent event) {
                rules.addRow(new Object[] {"", "1", "1", REQUIRED, ""});
            }
        });
        JButton remove = new JButton("Remove Selected");
        remove.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent event) {
                if (table.isEditing()) table.getCellEditor().cancelCellEditing();
                int[] selected = table.getSelectedRows();
                for (int index = selected.length - 1; index >= 0; index--) rules.removeRow(selected[index]);
            }
        });
        JPanel titleFooter = new JPanel(new BorderLayout(5, 5));
        JPanel actions = new JPanel();
        actions.add(add);
        actions.add(remove);
        titleFooter.add(actions, BorderLayout.WEST);
        titleFooter.add(new JLabel("For Nexus Item rules, use a field name from the Nexus Metadata tab."),
            BorderLayout.SOUTH);
        JPanel titlePanel = new JPanel(new BorderLayout(6, 6));
        titlePanel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        titlePanel.add(titleOptions, BorderLayout.NORTH);
        titlePanel.add(new JScrollPane(table), BorderLayout.CENTER);
        titlePanel.add(titleFooter, BorderLayout.SOUTH);
        tabs.addTab("Title Block", titlePanel);

        JCheckBox override = new JCheckBox("Flag dimension text with the Creo @O override marker", current.enabled("override", true));
        JCheckBox tolerance = new JCheckBox("Require a visible tolerance on each checked dimension", current.enabled("tolerance", false));
        JCheckBox references = new JCheckBox("Include reference dimensions", current.enabled("references", false));
        JCheckBox gtol = new JCheckBox("Remind the reviewer to inspect GTOLs manually", current.enabled("gtol", true));
        JPanel dimensions = new JPanel(new GridLayout(0, 1, 5, 5));
        dimensions.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        dimensions.add(override);
        dimensions.add(tolerance);
        dimensions.add(references);
        dimensions.add(gtol);
        JPanel dimensionTab = new JPanel(new BorderLayout());
        dimensionTab.add(dimensions, BorderLayout.NORTH);
        tabs.addTab("Dimensions & GTOLs", dimensionTab);
        NexusDrawingMetadata metadata = NexusDrawingMetadata.load(drawing, api);
        NexusDrawingMetadata.Editor metadataEditor = metadata.new Editor(drawing, current);
        tabs.addTab("Nexus Metadata", metadataEditor.panel);
        tabs.setPreferredSize(new Dimension(950, 450));

        while (true) {
            String save = "Save Settings";
            JOptionPane pane = new JOptionPane(tabs, JOptionPane.PLAIN_MESSAGE, 0, null,
                new Object[] {save, "Cancel"}, save);
            if (!save.equals(NexusDialogs.show(pane, "Nexus Drawing Check Settings"))) return;
            if (table.isEditing() && !table.getCellEditor().stopCellEditing()) continue;
            if (!metadataEditor.finishEditing()) continue;
            NexusDrawingCheckSettings updated = new NexusDrawingCheckSettings();
            updated.values.putAll(current.values);
            for (String key : current.values.stringPropertyNames()) {
                if (key.startsWith("title.")) updated.values.remove(key);
            }
            try {
                for (int index = 0; index < rules.getRowCount(); index++) {
                    String key = "title." + index + ".";
                    String field = cell(rules, index, 0);
                    int row = positiveIndex(cell(rules, index, 1));
                    int column = positiveIndex(cell(rules, index, 2));
                    String source = cell(rules, index, 3);
                    String value = cell(rules, index, 4);
                    if (field.isEmpty() || (!REQUIRED.equals(source) && value.isEmpty())) {
                        throw new IllegalArgumentException("Each title block field needs a name and any expected value or parameter.");
                    }
                    if (NEXUS_ITEM.equals(source)) {
                        value = value.toUpperCase(java.util.Locale.ROOT);
                        if (!java.util.Arrays.asList(NexusDrawingMetadata.FIELDS).contains(value)) {
                            throw new IllegalArgumentException("Select a supported Nexus Item field for " + field + ".");
                        }
                    }
                    updated.put(key + "field", field);
                    updated.put(key + "row", row);
                    updated.put(key + "column", column);
                    updated.put(key + "source", source);
                    updated.put(key + "value", value);
                }
                metadataEditor.saveTo(updated);
            } catch (IllegalArgumentException error) {
                NexusDialogs.warning(error.getMessage(), "Drawing Check Settings");
                continue;
            }
            updated.put("title.count", rules.getRowCount());
            updated.put("notes", notes.getText());
            updated.put("unresolved", unresolved.isSelected());
            updated.put("format", format.getText().trim());
            updated.put("marker", marker.getText().trim());
            updated.put("everySheet", everySheet.isSelected());
            updated.put("override", override.isSelected());
            updated.put("tolerance", tolerance.isSelected());
            updated.put("references", references.isSelected());
            updated.put("gtol", gtol.isSelected());
            updated.save();
            return;
        }
    }

    private static String cell(DefaultTableModel model, int row, int column) {
        Object value = model.getValueAt(row, column);
        return value == null ? "" : value.toString().trim();
    }

    private static int positiveIndex(String value) {
        try {
            int number = Integer.parseInt(value);
            if (number > 0) return number;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Title block row and column numbers must be positive integers.");
    }

    void put(String key, Object value) {
        if (value == null) values.remove(key);
        else values.setProperty(key, String.valueOf(value));
    }

    private static File settingsFile() {
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.trim().isEmpty()) {
            local = new File(System.getProperty("user.home"), "AppData" + File.separator + "Local").getPath();
        }
        return new File(local, "CreoVCS" + File.separator + "jlink" + File.separator + "drawing-check.properties");
    }

    private void save() throws Exception {
        File file = settingsFile();
        Files.createDirectories(file.getParentFile().toPath());
        File temporary = File.createTempFile("drawing-check-", ".tmp", file.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                values.store(output, "Nexus Drawing Check Settings");
            }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary.toPath());
        }
    }
}
