import java.awt.BorderLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseEvent;
import java.io.File;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.swing.BorderFactory;
import javax.swing.DefaultCellEditor;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.table.AbstractTableModel;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.Models;
import com.ptc.pfc.pfcModel2D.Model2D;

/** Supplies the active drawing's Nexus reference and expected values for mapped parameters. */
final class NexusDrawingMetadata {
    static final String[] FIELDS = {
        "ITEM_NAME", "ITEM_NUMBER", "DRAWING_NUMBER", "AES_NUMBER", "CAD_REV", "DRW_REV",
        "ITEM_REV", "MATERIAL", "WEIGHT", "ITEM_TYPE", "ITEM_VIEW", "DEFAULT_UNIT",
        "PROCUREMENT_SOURCE", "ASSEMBLY_MODE", "CLASSIFICATION", "LIFECYCLE_STATE", "STATUS", "NOTES"
    };
    private static final String AUTO_MODEL = "Automatic";

    final Map<String, Object> values;
    final String reason;
    private final String itemName, boundModel, valueScope, drawingScope;

    private NexusDrawingMetadata(Map<String, Object> values, String reason, String itemName,
            String boundModel, String valueScope, String drawingScope) {
        this.values = values;
        this.reason = reason;
        this.itemName = itemName;
        this.boundModel = boundModel;
        this.valueScope = valueScope;
        this.drawingScope = drawingScope;
    }

    static NexusDrawingMetadata load(Model2D drawing, NexusApiClient api) {
        String local = localDrawingScope(drawing);
        Map<String, Object> empty = Collections.emptyMap();
        if (drawing == null) return new NexusDrawingMetadata(empty,
            "Activate a Creo drawing to view Nexus Item metadata and set expected values.", "", "", "", "");
        String reason = "Connect to Nexus to load the linked Item.";
        if (api != null) {
            try {
                int cadId = MiniJson.integer(NexusJLink.resolveCadForModel(drawing), "id");
                reason = "This drawing has no matching CAD Document in the active Nexus project.";
                if (cadId > 0) {
                    Map<String, Object> result = api.drawingCheckReference(cadId);
                    Map<String, Object> values = MiniJson.object(result.get("values"));
                    int itemId = MiniJson.integer(result, "item_id");
                    int projectId = MiniJson.integer(result, "project_id");
                    int userId = MiniJson.integer(result, "user_id");
                    if (itemId > 0 && projectId > 0 && userId > 0) {
                        String projectScope = "metadata.nexus." + userId + "." + projectId + ".";
                        return new NexusDrawingMetadata(values, "", MiniJson.text(result, "item_name"),
                            MiniJson.text(result, "bound_model"), projectScope + "item." + itemId + ".",
                            projectScope + "drawing." + cadId + ".");
                    }
                    reason = MiniJson.text(result, "reason");
                    if (reason.isEmpty()) reason = "Restart Nexus to enable Item metadata editing.";
                    return new NexusDrawingMetadata(values, reason, "", "", local, local);
                }
            } catch (Exception error) {
                reason = "Could not load Item metadata from Nexus.";
            }
        }
        if (local.isEmpty()) reason += " Save the drawing to store local expected values.";
        return new NexusDrawingMetadata(empty, reason, "", "", local, local);
    }

    private static String localDrawingScope(Model2D drawing) {
        if (drawing == null) return "";
        try {
            String origin = drawing.GetOrigin();
            if (origin == null || origin.isEmpty()) return "";
            File path = new File(origin);
            if (!path.isAbsolute()) return "";
            path = path.getCanonicalFile();
            File folder = path.isDirectory() ? path : path.getParentFile();
            if (folder == null) return "";
            String logical = NexusJLink.logicalCreoFileName(drawing.GetFileName());
            if (logical.isEmpty()) return "";
            return "metadata.local." + new File(folder, logical).getPath().toLowerCase(Locale.ROOT) + ".";
        } catch (Exception error) {
            return "";
        }
    }

    private String baseline(String field) {
        return values.containsKey(field) ? MiniJson.text(values, field) : null;
    }

    String expected(NexusDrawingCheckSettings settings, String field) {
        String override = valueScope.isEmpty() ? null : settings.value(valueScope + "expected." + field);
        return override == null ? baseline(field) : override;
    }

    static String parameter(NexusDrawingCheckSettings settings, String field, boolean model) {
        return settings.text(mappingKey(field, model));
    }

    private static String mappingKey(String field, boolean model) {
        return "metadata.mapping." + (model ? "model." : "drawing.") + field;
    }

    static boolean hasMappings(NexusDrawingCheckSettings settings) {
        for (String field : FIELDS) {
            if (!parameter(settings, field, false).isEmpty() || !parameter(settings, field, true).isEmpty()) return true;
        }
        return false;
    }

    private String modelChoice(NexusDrawingCheckSettings settings) {
        return drawingScope.isEmpty() ? "" : settings.text(drawingScope + "model");
    }

    Model referenceModel(Model2D drawing, NexusDrawingCheckSettings settings) throws Exception {
        Map<String, Model> models = drawingModels(drawing);
        String selected = modelChoice(settings);
        if (!selected.isEmpty()) return models.get(selected);
        if (!boundModel.isEmpty()) {
            String name = NexusJLink.logicalCreoFileName(boundModel).toLowerCase(Locale.ROOT);
            Model exact = models.get(name);
            if (exact != null) return exact;
            Model match = null;
            for (Model model : models.values()) {
                if (NexusJLink.delegatedModelFileName(model).equalsIgnoreCase(name)) {
                    if (match != null) return null;
                    match = model;
                }
            }
            return match;
        }
        return models.size() == 1 ? models.values().iterator().next() : null;
    }

    private static Map<String, Model> drawingModels(Model2D drawing) throws jxthrowable {
        Map<String, Model> result = new LinkedHashMap<String, Model>();
        Models models = drawing == null ? null : drawing.ListModels();
        for (int index = 0; models != null && index < models.getarraysize(); index++) {
            Model model = models.get(index);
            if (model != null) {
                String name = NexusJLink.logicalCreoFileName(model.GetFileName()).toLowerCase(Locale.ROOT);
                if (!name.isEmpty()) result.put(name, model);
            }
        }
        return result;
    }

    final class Editor {
        final JPanel panel = new JPanel(new BorderLayout(6, 6));
        private final MetadataTable data;
        private final JTable table;
        private final JComboBox<String> modelChoice = new JComboBox<String>();

        Editor(Model2D drawing, NexusDrawingCheckSettings settings) {
            data = new MetadataTable(settings);
            table = new JTable(data) {
                private static final long serialVersionUID = 1L;
                public String getToolTipText(MouseEvent event) {
                    int row = rowAtPoint(event.getPoint());
                    int column = columnAtPoint(event.getPoint());
                    Object value = row < 0 || column < 0 ? null : getValueAt(row, column);
                    return value == null ? null : value.toString();
                }
            };
            table.putClientProperty("terminateEditOnFocusLost", Boolean.TRUE);
            table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            table.setRowHeight(23);
            table.getColumnModel().getColumn(0).setPreferredWidth(155);
            table.getColumnModel().getColumn(2).setCellEditor(expectedEditor());
            panel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
            panel.add(new JLabel(itemName.isEmpty() ? reason : "Nexus Item  " + itemName), BorderLayout.NORTH);
            panel.add(new JScrollPane(table), BorderLayout.CENTER);

            modelChoice.addItem(AUTO_MODEL);
            String selected = NexusDrawingMetadata.this.modelChoice(settings);
            try {
                for (String name : drawingModels(drawing).keySet()) modelChoice.addItem(name);
            } catch (jxthrowable error) {
                modelChoice.setToolTipText("Creo could not list the models referenced by this drawing.");
            }
            if (!selected.isEmpty()) {
                modelChoice.setSelectedItem(selected);
                if (!selected.equals(modelChoice.getSelectedItem())) {
                    modelChoice.addItem(selected);
                    modelChoice.setSelectedItem(selected);
                }
            }
            modelChoice.setEnabled(!drawingScope.isEmpty() && modelChoice.getItemCount() > 1);
            if (modelChoice.getToolTipText() == null) {
                modelChoice.setToolTipText("Automatic uses the Nexus-bound model or the drawing's sole reference model.");
            }
            JPanel footer = new JPanel(new BorderLayout(8, 4));
            JPanel modelPanel = new JPanel(new BorderLayout(4, 0));
            modelPanel.add(new JLabel("Model to check"), BorderLayout.WEST);
            modelPanel.add(modelChoice, BorderLayout.CENTER);
            footer.add(modelPanel, BorderLayout.WEST);
            JButton reset = new JButton("Reset Expected Value");
            reset.setEnabled(!valueScope.isEmpty());
            reset.addActionListener(new ActionListener() {
                public void actionPerformed(ActionEvent event) {
                    if (!finishEditing()) return;
                    int row = table.getSelectedRow();
                    if (row >= 0) data.reset(table.convertRowIndexToModel(row));
                }
            });
            footer.add(reset, BorderLayout.EAST);
            panel.add(footer, BorderLayout.SOUTH);
        }

        private DefaultCellEditor expectedEditor() {
            final JTextField field = new JTextField();
            field.getDocument().putProperty("filterNewlines", Boolean.FALSE);
            field.getDocument().addDocumentListener(new DocumentListener() {
                public void insertUpdate(DocumentEvent event) { preview(); }
                public void removeUpdate(DocumentEvent event) { preview(); }
                public void changedUpdate(DocumentEvent event) { preview(); }
                private void preview() {
                    if (table.isEditing() && table.convertColumnIndexToModel(table.getEditingColumn()) == 2) {
                        data.preview(table.convertRowIndexToModel(table.getEditingRow()), field.getText());
                    }
                }
            });
            return new DefaultCellEditor(field) {
                private static final long serialVersionUID = 1L;
                public void cancelCellEditing() {
                    super.cancelCellEditing();
                    data.clearPreview();
                }
            };
        }

        boolean finishEditing() { return !table.isEditing() || table.getCellEditor().stopCellEditing(); }

        void saveTo(NexusDrawingCheckSettings settings) {
            data.validateMappings();
            for (int row = 0; row < FIELDS.length; row++) {
                String field = FIELDS[row];
                settings.put(mappingKey(field, false), data.drawingParams[row]);
                settings.put(mappingKey(field, true), data.modelParams[row]);
                if (!valueScope.isEmpty()) {
                    String expected = data.expected[row];
                    settings.put(valueScope + "expected." + field,
                        expected != null && !expected.equals(baseline(field)) ? expected : null);
                }
            }
            if (!drawingScope.isEmpty()) {
                settings.put(drawingScope + "model", modelChoice.getSelectedIndex() > 0 ? modelChoice.getSelectedItem() : null);
            }
        }
    }

    private final class MetadataTable extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final String[] columns = {"Nexus field", "Nexus value", "Expected value", "Status", "Drawing parameter", "Model parameter"};
        private final String[] expected = new String[FIELDS.length];
        private final String[] drawingParams = new String[FIELDS.length];
        private final String[] modelParams = new String[FIELDS.length];
        private int previewRow = -1;
        private String previewValue;

        MetadataTable(NexusDrawingCheckSettings settings) {
            for (int row = 0; row < FIELDS.length; row++) {
                String field = FIELDS[row];
                expected[row] = NexusDrawingMetadata.this.expected(settings, field);
                drawingParams[row] = parameter(settings, field, false);
                modelParams[row] = parameter(settings, field, true);
            }
        }

        public int getRowCount() { return FIELDS.length; }
        public int getColumnCount() { return columns.length; }
        public String getColumnName(int column) { return columns[column]; }
        public boolean isCellEditable(int row, int column) {
            return (column == 2 && !valueScope.isEmpty()) || column > 3;
        }

        public Object getValueAt(int row, int column) {
            String field = FIELDS[row];
            String baseline = baseline(field);
            switch (column) {
                case 0: return field;
                case 1: return baseline;
                case 2: return expected[row];
                case 3: return baseline != null && baseline.equals(row == previewRow ? previewValue : expected[row])
                    ? "Match with Nexus" : "";
                case 4: return drawingParams[row];
                default: return modelParams[row];
            }
        }

        public void setValueAt(Object raw, int row, int column) {
            String value = raw == null ? "" : raw.toString();
            if (column == 2) {
                if (expected[row] != null || !value.isEmpty() || previewRow == row) expected[row] = value;
                previewRow = -1;
            } else {
                String name = value.trim().toUpperCase(Locale.ROOT);
                if (column == 4) drawingParams[row] = name;
                if (column == 5) modelParams[row] = name;
            }
            fireTableRowsUpdated(row, row);
        }

        void preview(int row, String value) {
            previewRow = row;
            previewValue = value;
            fireTableCellUpdated(row, 3);
        }

        void clearPreview() {
            int row = previewRow;
            previewRow = -1;
            if (row >= 0) fireTableCellUpdated(row, 3);
        }

        void reset(int row) {
            expected[row] = baseline(FIELDS[row]);
            fireTableRowsUpdated(row, row);
        }

        void validateMappings() {
            validateUnique(drawingParams, "drawing");
            validateUnique(modelParams, "model");
        }

        private void validateUnique(String[] params, String scope) {
            Set<String> seen = new HashSet<String>();
            for (String param : params) {
                if (!param.isEmpty() && !seen.add(param)) {
                    throw new IllegalArgumentException("Map the " + scope + " parameter " + param + " to one Nexus field.");
                }
            }
        }
    }
}
