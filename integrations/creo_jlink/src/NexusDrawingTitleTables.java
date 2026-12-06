import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Window;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.swing.DefaultCellEditor;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import javax.swing.table.DefaultTableModel;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcExceptions.XToolkitAbort;
import com.ptc.pfc.pfcExceptions.XToolkitUserAbort;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;
import com.ptc.pfc.pfcTable.Table;

/** Named drawing tables and their field rules. */
final class NexusDrawingTitleTables {
    private static final String COUNT = "title.tables.count";

    private NexusDrawingTitleTables() { }

    static final class Definition {
        final String name, marker;
        final NexusDrawingTablePicker.Pick pick;
        final List<Rule> fields = new ArrayList<Rule>();

        Definition(String name, String marker, NexusDrawingTablePicker.Pick pick) {
            this.name = name;
            this.marker = marker;
            this.pick = pick;
        }
    }

    static final class Rule {
        final String field, source, value;
        final int row, column;

        Rule(String field, int row, int column, String source, String value) {
            this.field = field;
            this.row = row;
            this.column = column;
            this.source = source;
            this.value = value;
        }
    }

    static List<Definition> load(NexusDrawingCheckSettings settings) {
        List<Definition> result = new ArrayList<Definition>();
        if (settings.value(COUNT) == null) {
            int count = number(settings, "title.count");
            for (int index = 0; index < count; index++) {
                String key = "title." + index + ".";
                String marker = settings.value(key + "marker");
                if (marker == null) marker = settings.text("marker");
                NexusDrawingTablePicker.Pick pick = readPick(settings, key);
                Definition definition = null;
                for (Definition existing : result) {
                    if (pick == null ? existing.pick == null && marker.equalsIgnoreCase(existing.marker)
                            : samePick(existing.pick, pick)) {
                        definition = existing;
                        break;
                    }
                }
                if (definition == null) {
                    definition = new Definition("Table " + (result.size() + 1), marker, pick);
                    result.add(definition);
                }
                definition.fields.add(readRule(settings, key));
            }
            return result;
        }
        int tableCount = number(settings, COUNT);
        for (int index = 0; index < tableCount; index++) {
            String key = "title.tables." + index + ".";
            Definition definition = new Definition(settings.text(key + "name"), settings.text(key + "marker"),
                readPick(settings, key));
            int count = number(settings, key + "fields");
            for (int field = 0; field < count; field++) {
                definition.fields.add(readRule(settings, key + "field." + field + "."));
            }
            result.add(definition);
        }
        return result;
    }

    private static int number(NexusDrawingCheckSettings settings, String key) {
        String value = settings.text(key);
        return value.isEmpty() ? 0 : Integer.parseInt(value);
    }

    private static Rule readRule(NexusDrawingCheckSettings settings, String key) {
        return new Rule(settings.text(key + "field"), number(settings, key + "row"), number(settings, key + "column"),
            settings.text(key + "source"), settings.text(key + "value"));
    }

    private static NexusDrawingTablePicker.Pick readPick(NexusDrawingCheckSettings settings, String key) {
        return settings.text(key + "table").isEmpty() ? null : new NexusDrawingTablePicker.Pick(
            settings.text(key + "drawing"), number(settings, key + "table"), number(settings, key + "sheet"), "");
    }

    private static boolean samePick(NexusDrawingTablePicker.Pick first, NexusDrawingTablePicker.Pick second) {
        return first != null && second != null && first.id == second.id && first.sheet == second.sheet
            && first.drawing.equalsIgnoreCase(second.drawing);
    }

    static final class Editor {
        private static final String PICK_TABLE = "Pick Table";
        private static final String USE_SELECTION = "Use Creo Selection";
        private static final String ADD_FROM_LIST = "Add from Drawing List";
        private static final String PICK_CELL = "Pick Cell";
        private static final String CELL_GRID = "Cell Grid";
        private static final String USE_TEXT = "Use Table Text";
        final JPanel panel = new JPanel(new BorderLayout(6, 6));
        private final DefaultTableModel definitions = new DefaultTableModel(
            new String[] {"Table name", "Identifying text", "Picked table"}, 0) {
            private static final long serialVersionUID = 1L;
            public boolean isCellEditable(int row, int column) { return column < 2; }
        };
        private final JTable tables = new JTable(definitions);
        private final JTable fields = new JTable();
        private final List<DefaultTableModel> fieldModels = new ArrayList<DefaultTableModel>();
        private final JLabel fieldLabel = new JLabel("Fields for the selected table");
        private final JLabel feedback = new JLabel("Select a table to edit its fields. Use identifying text or a picked table.");
        private final JButton addField = new JButton("Add Field");
        private final JButton removeField = new JButton("Remove Field");
        private final JButton pickCell;
        private final Model2D drawing;
        private final Session session;
        private JOptionPane settingsPane;
        private int requestedTable, requestedField;

        Editor(NexusDrawingCheckSettings settings, Session session, Model2D drawing) {
            this.drawing = drawing;
            this.session = session;
            tables.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            tables.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
            fields.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
            fields.getTableHeader().setToolTipText("Rows and columns start at 1.");

            JButton addTable = new JButton("Add Table");
            addTable.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    if (finishEditing()) select(addDefinition(new Definition(nextName(), "", null)));
                }
            });
            JButton removeTable = new JButton("Remove Table");
            removeTable.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    int row = tables.getSelectedRow();
                    if (row < 0 || !finishEditing()) return;
                    fieldModels.remove(row);
                    definitions.removeRow(row);
                    if (definitions.getRowCount() > 0) select(Math.min(row, definitions.getRowCount() - 1));
                    else showFields();
                }
            });
            addField.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    DefaultTableModel model = selectedFields();
                    if (model == null || !finishEditing()) return;
                    model.addRow(new Object[] {"", 1, 1, NexusDrawingCheckSettings.REQUIRED, ""});
                    int row = model.getRowCount() - 1;
                    fields.setRowSelectionInterval(row, row);
                }
            });
            removeField.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    DefaultTableModel model = selectedFields();
                    if (model == null || !finishEditing()) return;
                    int[] selected = fields.getSelectedRows();
                    for (int index = selected.length - 1; index >= 0; index--) model.removeRow(selected[index]);
                }
            });
            pickCell = pickerButton(PICK_CELL, drawing != null);
            JPanel tableActions = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
            tableActions.add(addTable);
            tableActions.add(pickerButton(ADD_FROM_LIST, drawing != null));
            tableActions.add(pickerButton(PICK_TABLE, drawing != null));
            tableActions.add(pickerButton(USE_SELECTION, drawing != null));
            tableActions.add(pickerButton(USE_TEXT, true));
            tableActions.add(removeTable);
            JPanel top = new JPanel(new BorderLayout(4, 4));
            top.add(new JLabel("Drawing tables"), BorderLayout.NORTH);
            top.add(new JScrollPane(tables), BorderLayout.CENTER);
            top.add(tableActions, BorderLayout.SOUTH);
            top.setMinimumSize(new Dimension(0, 95));

            JPanel fieldActions = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
            fieldActions.add(addField);
            fieldActions.add(pickCell);
            fieldActions.add(pickerButton(CELL_GRID, drawing != null));
            fieldActions.add(removeField);
            JPanel bottom = new JPanel(new BorderLayout(4, 4));
            bottom.add(fieldLabel, BorderLayout.NORTH);
            bottom.add(new JScrollPane(fields), BorderLayout.CENTER);
            bottom.add(fieldActions, BorderLayout.SOUTH);
            bottom.setMinimumSize(new Dimension(0, 95));

            JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, top, bottom);
            split.setDividerLocation(155);
            split.setResizeWeight(0.42);
            panel.add(split, BorderLayout.CENTER);
            panel.add(feedback, BorderLayout.SOUTH);

            for (Definition definition : load(settings)) addDefinition(definition);
            tables.getSelectionModel().addListSelectionListener(new ListSelectionListener() {
                public void valueChanged(ListSelectionEvent event) {
                    if (!event.getValueIsAdjusting()) showFields();
                }
            });
            if (definitions.getRowCount() > 0) select(0);
            else showFields();
        }

        private JButton pickerButton(final String action, boolean enabled) {
            final JButton button = new JButton(action);
            button.setEnabled(enabled);
            button.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    if (!finishEditing()) return;
                    int tableRow = tables.getSelectedRow(), fieldRow = fields.getSelectedRow();
                    if (USE_TEXT.equals(action)) {
                        if (tableRow < 0) {
                            tableRow = addDefinition(new Definition(nextName(), "", null));
                            select(tableRow);
                        }
                        definitions.setValueAt(null, tableRow, 2);
                        feedback.setText("Enter text that uniquely identifies this table on the sheet.");
                        if (tables.editCellAt(tableRow, 1)) tables.getEditorComponent().requestFocusInWindow();
                        return;
                    }
                    requestedTable = tableRow;
                    requestedField = fieldRow;
                    Window dialog = SwingUtilities.getWindowAncestor(button);
                    settingsPane.setValue(action);
                    if (dialog != null) dialog.dispose();
                }
            });
            return button;
        }

        void setSettingsPane(JOptionPane pane) { settingsPane = pane; }

        boolean handle(Object action) {
            if (!ADD_FROM_LIST.equals(action) && !PICK_TABLE.equals(action)
                    && !USE_SELECTION.equals(action) && !PICK_CELL.equals(action) && !CELL_GRID.equals(action)) return false;
            try {
                if (ADD_FROM_LIST.equals(action)) {
                    List<NexusDrawingTablePicker.Pick> chosen = NexusDrawingTablePicker.fromList(drawing);
                    for (NexusDrawingTablePicker.Pick pick : chosen) {
                        int row = findPicked(pick);
                        if (row < 0) row = addDefinition(new Definition(nextName(), "", pick));
                        select(row);
                    }
                    if (!chosen.isEmpty()) feedback.setText("Select a table to add or edit its field checks.");
                } else {
                    boolean cell = PICK_CELL.equals(action) || CELL_GRID.equals(action);
                    NexusDrawingTablePicker.Pick preferred = requestedTable < 0 ? null : picked(requestedTable);
                    NexusDrawingTablePicker.Result result;
                    if (USE_SELECTION.equals(action)) {
                        result = NexusDrawingTablePicker.preselectedTable(session, drawing);
                        if (result == null) {
                            feedback.setText("Select one table in Creo before opening Settings, then use Use Creo Selection.");
                        }
                    } else if (CELL_GRID.equals(action)) {
                        result = NexusDrawingTablePicker.fromPreview(drawing, true, preferred);
                    } else {
                        result = NexusDrawingTablePicker.pick(session, drawing, cell, preferred);
                    }
                    if (result != null) {
                        int destination = requestedTable;
                        if (destination < 0) {
                            destination = addDefinition(new Definition(nextName(), "", result.table));
                            select(destination);
                        }
                        if (cell) setPickedCell(destination, requestedField, result);
                        else definitions.setValueAt(result.table, destination, 2);
                        feedback.setText(cell ? "Cell set for the selected field." : "Table selected.");
                    }
                }
            } catch (XToolkitAbort | XToolkitUserAbort canceled) {
                // Keep any settings edits when Creo cancels a pick.
            } catch (jxthrowable unavailable) {
                System.out.println("Nexus could not read the selected drawing table or cell: " + unavailable);
                String message = "Creo could not read this table or cell. Try another table or enter the row and column in Settings.";
                feedback.setText(message);
                feedback.setToolTipText(message);
            } catch (Exception error) {
                String message = error.getMessage();
                message = message == null || message.trim().isEmpty() ? error.toString() : message;
                feedback.setText(message);
                feedback.setToolTipText(message);
            }
            return true;
        }

        private void setPickedCell(int tableRow, int fieldRow, NexusDrawingTablePicker.Result result) throws Exception {
            NexusDrawingTablePicker.Pick configured = picked(tableRow);
            if (configured != null && !samePick(configured, result.table)
                    && !(configured.id == result.table.id && configured.sheet == result.table.sheet
                        && configured.drawing.equalsIgnoreCase(NexusJLink.logicalCreoFileName(drawing.GetFileName())))) {
                throw new IllegalArgumentException("Pick a cell in the selected table, or use Pick Table to choose another table.");
            }
            if (configured == null) {
                String marker = text(definitions, tableRow, 1);
                if (marker.isEmpty()) {
                    definitions.setValueAt(result.table, tableRow, 2);
                } else {
                    Table selected = result.item;
                    if (!NexusDrawingCheck.hasMarker(selected, NexusDrawingCheck.normalize(marker))) {
                        throw new IllegalArgumentException("The picked cell's table does not contain the identifying text for this table.");
                    }
                }
            }
            DefaultTableModel rules = fieldModels.get(tableRow);
            if (fieldRow < 0) {
                rules.addRow(new Object[] {"Cell R" + result.row + " C" + result.column, result.row, result.column,
                    NexusDrawingCheckSettings.REQUIRED, ""});
                int index = rules.getRowCount() - 1;
                fields.setRowSelectionInterval(index, index);
            } else {
                rules.setValueAt(result.row, fieldRow, 1);
                rules.setValueAt(result.column, fieldRow, 2);
            }
        }

        private int findPicked(NexusDrawingTablePicker.Pick pick) {
            for (int row = 0; row < definitions.getRowCount(); row++) {
                if (samePick(picked(row), pick)) return row;
            }
            return -1;
        }

        private NexusDrawingTablePicker.Pick picked(int row) {
            return (NexusDrawingTablePicker.Pick) definitions.getValueAt(row, 2);
        }

        private void select(int index) { tables.setRowSelectionInterval(index, index); }

        private int addDefinition(Definition definition) {
            DefaultTableModel model = emptyFields();
            for (Rule rule : definition.fields) {
                model.addRow(new Object[] {rule.field, rule.row, rule.column, rule.source, rule.value});
            }
            fieldModels.add(model);
            definitions.addRow(new Object[] {definition.name, definition.marker, definition.pick});
            return definitions.getRowCount() - 1;
        }

        private String nextName() {
            for (int number = 1; ; number++) {
                String candidate = "Table " + number;
                boolean used = false;
                for (int row = 0; row < definitions.getRowCount(); row++) {
                    if (candidate.equalsIgnoreCase(text(definitions, row, 0))) used = true;
                }
                if (!used) return candidate;
            }
        }

        private DefaultTableModel selectedFields() {
            int index = tables.getSelectedRow();
            return index < 0 || index >= fieldModels.size() ? null : fieldModels.get(index);
        }

        private void showFields() {
            if (fields.isEditing()) fields.getCellEditor().stopCellEditing();
            DefaultTableModel model = selectedFields();
            fields.setModel(model == null ? emptyFields() : model);
            fields.getColumnModel().getColumn(1).setMaxWidth(70);
            fields.getColumnModel().getColumn(2).setMaxWidth(70);
            fields.getColumnModel().getColumn(3).setCellEditor(
                new DefaultCellEditor(new JComboBox<String>(NexusDrawingCheckSettings.SOURCES)));
            addField.setEnabled(model != null);
            removeField.setEnabled(model != null);
            pickCell.setEnabled(drawing != null);
        }

        private static DefaultTableModel emptyFields() {
            return new DefaultTableModel(new String[] {"Field", "Row", "Column", "Expected source", "Value or parameter"}, 0);
        }

        boolean finishEditing() {
            return (!tables.isEditing() || tables.getCellEditor().stopCellEditing())
                && (!fields.isEditing() || fields.getCellEditor().stopCellEditing());
        }

        void saveTo(NexusDrawingCheckSettings settings) {
            settings.put(COUNT, definitions.getRowCount());
            List<String> names = new ArrayList<String>();
            for (int index = 0; index < definitions.getRowCount(); index++) {
                String key = "title.tables." + index + ".";
                String name = text(definitions, index, 0);
                if (name.isEmpty()) throw new IllegalArgumentException("Enter a name for every drawing table.");
                if (names.contains(name.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("Use a distinct name for each drawing table.");
                }
                names.add(name.toLowerCase(Locale.ROOT));
                settings.put(key + "name", name);
                settings.put(key + "marker", text(definitions, index, 1));
                NexusDrawingTablePicker.Pick pick = picked(index);
                if (pick != null) {
                    settings.put(key + "table", pick.id);
                    settings.put(key + "drawing", pick.drawing);
                    settings.put(key + "sheet", pick.sheet);
                }
                DefaultTableModel rules = fieldModels.get(index);
                settings.put(key + "fields", rules.getRowCount());
                for (int row = 0; row < rules.getRowCount(); row++) {
                    saveField(settings, key + "field." + row + ".", rules, row, name);
                }
            }
        }

        private static void saveField(NexusDrawingCheckSettings settings, String key, DefaultTableModel rules,
                int row, String table) {
            String field = text(rules, row, 0);
            String source = text(rules, row, 3);
            String value = text(rules, row, 4);
            if (field.isEmpty() || (!NexusDrawingCheckSettings.REQUIRED.equals(source) && value.isEmpty())) {
                throw new IllegalArgumentException("Each field in " + table + " needs a name and any expected value or parameter.");
            }
            if (NexusDrawingCheckSettings.NEXUS_ITEM.equals(source)) {
                value = value.toUpperCase(Locale.ROOT);
                if (!Arrays.asList(NexusDrawingMetadata.FIELDS).contains(value)) {
                    throw new IllegalArgumentException("Select a supported Nexus Item field for " + field + ".");
                }
            }
            settings.put(key + "field", field);
            settings.put(key + "row", positive(text(rules, row, 1)));
            settings.put(key + "column", positive(text(rules, row, 2)));
            settings.put(key + "source", source);
            settings.put(key + "value", value);
        }

        private static int positive(String value) {
            try {
                int number = Integer.parseInt(value);
                if (number > 0) return number;
            } catch (NumberFormatException ignored) { }
            throw new IllegalArgumentException("Table row and column numbers must be positive integers.");
        }

        private static String text(DefaultTableModel model, int row, int column) {
            Object value = model.getValueAt(row, column);
            return value == null ? "" : value.toString().trim();
        }
    }
}
