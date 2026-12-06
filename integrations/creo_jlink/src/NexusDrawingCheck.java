import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import javax.swing.event.ListSelectionEvent;
import javax.swing.event.ListSelectionListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;

import com.ptc.cipjava.jxthrowable;
import com.ptc.cipjava.stringseq;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailNoteInstructions;
import com.ptc.pfc.pfcDetail.DetailNoteItem;
import com.ptc.pfc.pfcDetail.DetailTextLines;
import com.ptc.pfc.pfcDetail.DetailTexts;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDimension2D.Dimension2D;
import com.ptc.pfc.pfcDimension2D.Dimension2Ds;
import com.ptc.pfc.pfcExceptions.XToolkitGeneralError;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.ModelDescriptor;
import com.ptc.pfc.pfcModel.Models;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcModelItem.ModelItem;
import com.ptc.pfc.pfcModelItem.ModelItems;
import com.ptc.pfc.pfcModelItem.ModelItemType;
import com.ptc.pfc.pfcModelItem.ParamValue;
import com.ptc.pfc.pfcModelItem.ParamValueType;
import com.ptc.pfc.pfcModelItem.Parameter;
import com.ptc.pfc.pfcTable.ParamMode;
import com.ptc.pfc.pfcTable.Table;
import com.ptc.pfc.pfcTable.TableCell;
import com.ptc.pfc.pfcTable.pfcTable;
import com.ptc.pfc.pfcView2D.View2D;

/** Read-only drawing checks available through the installed Creo 3 J-Link API. */
final class NexusDrawingCheck {
    private static final Pattern PARAMETER = Pattern.compile("(?<![\\w&])&[A-Za-z_][A-Za-z0-9_]*(?::[A-Za-z0-9_]+)?");
    private static final Pattern OVERRIDE = Pattern.compile("@O\\s*[^@\\s]", Pattern.CASE_INSENSITIVE);
    private final Model2D drawing;
    private final NexusDrawingCheckSettings settings;
    private final List<Finding> findings = new ArrayList<Finding>();
    private final List<String> visibleNotes = new ArrayList<String>();
    private final Set<String> checkedDimensions = new HashSet<String>();
    private NexusDrawingMetadata metadata;
    private boolean allNotesRead = true;

    private NexusDrawingCheck(Model2D drawing, NexusDrawingCheckSettings settings) {
        this.drawing = drawing;
        this.settings = settings;
    }

    static void run(Model2D drawing, NexusApiClient api) throws Exception {
        NexusDrawingCheck check = new NexusDrawingCheck(drawing, NexusDrawingCheckSettings.load());
        check.scan(api);
        check.showReport();
    }

    private void scan(NexusApiClient api) throws Exception {
        final int startingSheet = drawing.GetCurrentSheetNumber();
        final int sheetCount = drawing.GetNumberOfSheets();
        List<NexusDrawingTitleTables.Definition> titleTables = new ArrayList<NexusDrawingTitleTables.Definition>();
        String drawingKey = NexusDrawingTablePicker.drawingKey(drawing);
        String drawingName = NexusJLink.logicalCreoFileName(drawing.GetFileName());
        for (NexusDrawingTitleTables.Definition table : NexusDrawingTitleTables.load(settings)) {
            if (table.pick == null || table.pick.drawing.equalsIgnoreCase(drawingKey)
                    || table.pick.drawing.equalsIgnoreCase(drawingName)) {
                if (table.pick != null && table.pick.sheet > sheetCount) {
                    manual(Topic.TITLE_BLOCK, 0, table.name, "The picked table's sheet is missing. Pick the table again in Settings.");
                } else {
                    titleTables.add(table);
                }
            }
        }
        boolean checkMetadata = NexusDrawingMetadata.hasMappings(settings);
        boolean titleNeedsNexus = false;
        for (NexusDrawingTitleTables.Definition table : titleTables) {
            for (NexusDrawingTitleTables.Rule rule : table.fields) {
                if (NexusDrawingCheckSettings.NEXUS_ITEM.equals(rule.source)) titleNeedsNexus = true;
            }
        }
        if (checkMetadata || titleNeedsNexus) metadata = NexusDrawingMetadata.load(drawing, api);
        boolean matchedFormat = false;
        if (sheetCount == 0) manual(Topic.DRAWING, 0, "Drawing", "Creo reported no drawing sheets.");
        try {
            for (int sheet = 1; sheet <= sheetCount; sheet++) {
                try {
                    drawing.SetCurrentSheetNumber(sheet);
                } catch (jxthrowable error) {
                    allNotesRead = false;
                    manual(Topic.DRAWING, sheet, "Sheet", "Creo could not activate this sheet: " + error.toString());
                    continue;
                }
                scanNotes(sheet);
                if (!titleTables.isEmpty()) {
                    try {
                        List<NexusDrawingTitleTables.Definition> sheetTables = new ArrayList<NexusDrawingTitleTables.Definition>();
                        for (NexusDrawingTitleTables.Definition table : titleTables) {
                            if (table.pick == null ? sheet == 1 || settings.enabled("everySheet", false)
                                    : table.pick.sheet == sheet) sheetTables.add(table);
                        }
                        if (!sheetTables.isEmpty() && matchesConfiguredFormat(sheet)) {
                            matchedFormat = true;
                            scanTitleBlock(sheet, sheetTables);
                        }
                    } catch (jxthrowable error) {
                        manual(Topic.TITLE_BLOCK, sheet, "Title block", "Creo could not read the title block: " + error.toString());
                    }
                }
                if (settings.enabled("override", true) || settings.enabled("tolerance", false)) scanDimensions(sheet);
            }
        } finally {
            if (startingSheet > 0) drawing.SetCurrentSheetNumber(startingSheet);
        }
        checkRequiredNotes();
        if (checkMetadata) checkMappedParameters();
        if (!titleTables.isEmpty() && !matchedFormat && !settings.text("format").isEmpty()) {
            manual(Topic.TITLE_BLOCK, 0, "Title block",
                "No checked sheet uses the configured format " + settings.text("format") + ".");
        }
        if (settings.enabled("gtol", true)) {
            manual(Topic.GTOLS, 0, "GTOLs", "Review geometric tolerance frames, datum references, and attachments in Creo.");
        }
    }

    private void scanNotes(int sheet) {
        if (settings.text("notes").trim().isEmpty() && !settings.enabled("unresolved", true)) return;
        try {
            DetailItems notes = drawing.ListDetailItems(DetailType.DETAIL_NOTE, Integer.valueOf(sheet));
            for (int index = 0; notes != null && index < notes.getarraysize(); index++) {
                DetailItem item = notes.get(index);
                if (!(item instanceof DetailNoteItem)) continue;
                try {
                    DetailNoteItem note = (DetailNoteItem) item;
                    DetailNoteInstructions rendered = note.GetInstructions(false);
                    if (rendered == null) {
                        allNotesRead = false;
                        manual(Topic.NOTES, sheet, "Notes", "Creo did not return the note text.");
                        continue;
                    }
                    if (Boolean.FALSE.equals(rendered.GetIsDisplayed())) continue;
                    String shown = noteText(rendered);
                    visibleNotes.add(normalize(shown));
                    if (settings.enabled("unresolved", true) && PARAMETER.matcher(shown).find()) {
                        String symbolic = noteText(note.GetInstructions(true));
                        flagUnresolved(Topic.NOTES, sheet, "Note " + item.GetId(), shown, symbolic);
                    }
                } catch (jxthrowable error) {
                    allNotesRead = false;
                    manual(Topic.NOTES, sheet, "Notes", "Creo could not read a note: " + error.toString());
                }
            }
        } catch (XToolkitNotFound none) {
            // A sheet can legitimately have no detail notes.
        } catch (jxthrowable error) {
            allNotesRead = false;
            manual(Topic.NOTES, sheet, "Notes", "Creo could not list notes: " + error.toString());
        }
    }

    private void checkRequiredNotes() {
        for (String phrase : settings.text("notes").split("\\r?\\n")) {
            String normalized = normalize(phrase);
            if (normalized.isEmpty()) continue;
            boolean found = false;
            for (String text : visibleNotes) {
                if (text.contains(normalized)) {
                    found = true;
                    break;
                }
            }
            if (!found) add(Topic.NOTES, allNotesRead ? Severity.WARNING : Severity.MANUAL, 0, "Required note",
                allNotesRead ? "Not found in visible notes" : "Some notes could not be read", phrase.trim());
        }
    }

    private static String noteText(DetailNoteInstructions note) throws jxthrowable {
        if (note == null) return "";
        DetailTextLines lines = note.GetTextLines();
        StringBuilder result = new StringBuilder();
        for (int row = 0; lines != null && row < lines.getarraysize(); row++) {
            if (row > 0) result.append('\n');
            DetailTexts texts = lines.get(row).GetTexts();
            for (int column = 0; texts != null && column < texts.getarraysize(); column++) {
                result.append(texts.get(column).GetText());
            }
        }
        return result.toString();
    }

    private boolean matchesConfiguredFormat(int sheet) throws jxthrowable {
        String target = settings.text("format");
        if (target.isEmpty()) return true;
        try {
            ModelDescriptor format = drawing.GetSheetFormatDescr(sheet);
            String filename = format == null ? null : format.GetFileName();
            return filename != null && target.equalsIgnoreCase(filename.replaceFirst("\\.\\d+$", ""));
        } catch (XToolkitNotFound absent) {
            return false;
        }
    }

    private void scanTitleBlock(int sheet, List<NexusDrawingTitleTables.Definition> definitions) throws jxthrowable {
        List<Table> onSheet = new ArrayList<Table>();
        for (Table table : NexusDrawingTablePicker.tables(drawing)) {
            if (NexusDrawingTablePicker.onSheet(table, sheet)) onSheet.add(table);
        }
        Map<String, List<Table>> byMarker = new HashMap<String, List<Table>>();
        for (NexusDrawingTitleTables.Definition definition : definitions) {
            try {
                Table table = null;
                if (definition.pick != null) {
                    for (Table candidate : onSheet) {
                        if (candidate.GetId() == definition.pick.id) {
                            table = candidate;
                            break;
                        }
                    }
                    if (table == null) {
                        manual(Topic.TITLE_BLOCK, sheet, definition.name, "The picked table could not be found. Pick it again in Settings.");
                        continue;
                    }
                } else {
                    String marker = normalize(definition.marker);
                    List<Table> candidates = byMarker.get(marker);
                    if (candidates == null) {
                        candidates = new ArrayList<Table>();
                        for (Table candidate : onSheet) {
                            if (marker.isEmpty() || hasMarker(candidate, marker)) candidates.add(candidate);
                        }
                        byMarker.put(marker, candidates);
                    }
                    if (candidates.size() != 1) {
                        manual(Topic.TITLE_BLOCK, sheet, definition.name, candidates.isEmpty() ? "No matching table."
                            : "Several tables match. Use unique table text or pick the table in Settings.");
                        continue;
                    }
                    table = candidates.get(0);
                }
                add(Topic.TITLE_BLOCK, Severity.MATCH, sheet, definition.name, "Found table " + table.GetId(), "");
                for (NexusDrawingTitleTables.Rule rule : definition.fields) {
                    scanTitleField(sheet, definition.name, table, rule);
                }
            } catch (jxthrowable error) {
                manual(Topic.TITLE_BLOCK, sheet, definition.name, "Creo could not identify the table: " + error.toString());
            }
        }
    }

    private void scanTitleField(int sheet, String tableName, Table table, NexusDrawingTitleTables.Rule rule) {
        String label = tableName + " / " + rule.field + " (R" + rule.row + " C" + rule.column + ")";
        try {
            if (rule.row > table.GetRowCount() || rule.column > table.GetColumnCount()) {
                manual(Topic.TITLE_BLOCK, sheet, label, "The configured cell is outside this table.");
                return;
            }
            TableCell cell = pfcTable.TableCell_Create(rule.row, rule.column);
            String actual = cellText(table, cell, ParamMode.DWGTABLE_NORMAL);
            Matcher unresolved = PARAMETER.matcher(actual);
            boolean unresolvedCell = settings.enabled("unresolved", true) && unresolved.find();
            if (unresolvedCell) {
                String symbolic = cellText(table, cell, ParamMode.DWGTABLE_FULL);
                flagUnresolved(Topic.TITLE_BLOCK, sheet, label, actual, symbolic);
            }
            if (actual.isEmpty()) {
                add(Topic.TITLE_BLOCK, Severity.WARNING, sheet, label, "Blank", "A filled title block field");
            } else if (!unresolvedCell && !NexusDrawingCheckSettings.REQUIRED.equals(rule.source)) {
                String expected = expectedValue(table, cell, rule);
                if (expected.isEmpty()) {
                    manual(Topic.TITLE_BLOCK, sheet, label, NexusDrawingCheckSettings.NEXUS_ITEM.equals(rule.source)
                        ? (metadata.reason.isEmpty() ? "The Nexus Item value is blank." : metadata.reason)
                        : "The configured " + rule.source.toLowerCase(Locale.ROOT)
                            + " " + rule.value + " is unavailable.");
                } else if (!normalize(actual).equals(normalize(expected))) {
                    add(Topic.TITLE_BLOCK, Severity.WARNING, sheet, label, actual, expected);
                }
            }
        } catch (jxthrowable error) {
            manual(Topic.TITLE_BLOCK, sheet, label, "Creo could not read the configured cell or parameter: " + error.toString());
        }
    }

    static boolean hasMarker(Table table, String marker) throws jxthrowable {
        int rows = table.GetRowCount();
        int columns = table.GetColumnCount();
        for (int row = 1; row <= rows; row++) {
            for (int column = 1; column <= columns; column++) {
                String text = cellText(table, pfcTable.TableCell_Create(row, column), ParamMode.DWGTABLE_NORMAL);
                if (normalize(text).contains(marker)) return true;
            }
        }
        return false;
    }

    private static String cellText(Table table, TableCell cell, ParamMode mode) throws jxthrowable {
        try {
            return stringText(table.GetText(cell, mode)).trim();
        } catch (XToolkitGeneralError empty) {
            // Creo 3 reports empty table cells with this exception.
            return "";
        }
    }

    private String expectedValue(Table table, TableCell cell, NexusDrawingTitleTables.Rule rule) throws jxthrowable {
        if (NexusDrawingCheckSettings.FIXED.equals(rule.source)) return rule.value;
        if (NexusDrawingCheckSettings.NEXUS_ITEM.equals(rule.source)) return MiniJson.text(metadata.values, rule.value);
        Model model = drawing;
        if (NexusDrawingCheckSettings.MODEL_PARAMETER.equals(rule.source)) {
            try {
                model = table.GetCellReferenceModel(cell);
            } catch (XToolkitNotFound noReference) {
                model = null;
            }
            if (model == null) {
                Models models = drawing.ListModels();
                if (models == null || models.getarraysize() != 1) return "";
                model = models.get(0);
            }
        }
        String value = readParameter(model, rule.value);
        return value == null ? "" : value.trim();
    }

    private static String readParameter(Model model, String name) throws jxthrowable {
        if (model == null) return null;
        try {
            Parameter parameter = model.GetParam(name);
            ParamValue value = parameter == null ? null : parameter.GetValue();
            if (value == null) return null;
            ParamValueType kind = value.Getdiscr();
            if (kind == ParamValueType.PARAM_STRING) {
                String text = value.GetStringValue();
                return text == null ? "" : text;
            }
            if (kind == ParamValueType.PARAM_INTEGER) return String.valueOf(value.GetIntValue());
            if (kind == ParamValueType.PARAM_DOUBLE) return String.valueOf(value.GetDoubleValue());
            if (kind == ParamValueType.PARAM_BOOLEAN) return String.valueOf(value.GetBoolValue());
        } catch (XToolkitNotFound missing) {
            return null;
        }
        return null;
    }

    private void checkMappedParameters() {
        Model model = null;
        String modelLabel = "Model parameter";
        String modelReason = "Could not identify a reference model. Select Model to check in Drawing Check Settings.";
        boolean modelLookedUp = false;
        for (String field : NexusDrawingMetadata.FIELDS) {
            String expected = metadata.expected(settings, field);
            String drawingParam = NexusDrawingMetadata.parameter(settings, field, false);
            if (!drawingParam.isEmpty()) {
                checkMappedParameter(Topic.DRAWING_PARAMETERS, drawing, "Drawing parameter", drawingParam, field, expected, "");
            }
            String modelParam = NexusDrawingMetadata.parameter(settings, field, true);
            if (modelParam.isEmpty()) continue;
            if (!modelLookedUp) {
                modelLookedUp = true;
                try {
                    model = metadata.referenceModel(drawing, settings);
                    if (model != null) modelLabel += " (" + model.GetFileName() + ")";
                } catch (Exception error) {
                    modelReason = "Creo could not read the drawing's reference models: " + error.toString();
                }
            }
            checkMappedParameter(Topic.MODEL_PARAMETERS, model, modelLabel, modelParam, field, expected, modelReason);
        }
    }

    private void checkMappedParameter(Topic topic, Model model, String scope, String name, String field, String expected,
            String modelReason) {
        String label = scope + " " + name + " [" + field + "]";
        if (expected == null) {
            String reason = "Set an expected value in Drawing Check Settings.";
            manual(topic, 0, label, metadata.reason.isEmpty() ? reason : metadata.reason + " " + reason);
            return;
        }
        if (model == null) {
            add(topic, Severity.MANUAL, 0, label, modelReason, expected);
            return;
        }
        try {
            String actual = readParameter(model, name);
            if (actual == null) add(topic, Severity.WARNING, 0, label, "Parameter unavailable", expected);
            else add(topic, expected.equals(actual) ? Severity.MATCH : Severity.WARNING, 0, label, actual, expected);
        } catch (jxthrowable error) {
            add(topic, Severity.MANUAL, 0, label, "Creo could not read the parameter: " + error.toString(), expected);
        }
    }

    private void scanDimensions(int sheet) {
        List<ModelItemType> types = new ArrayList<ModelItemType>();
        types.add(ModelItemType.ITEM_DIMENSION);
        if (settings.enabled("references", false)) types.add(ModelItemType.ITEM_REF_DIMENSION);
        for (ModelItemType type : types) {
            try {
                ModelItems drafted = drawing.ListItems(type);
                for (int index = 0; drafted != null && index < drafted.getarraysize(); index++) {
                    ModelItem item = drafted.get(index);
                    if (item instanceof Dimension2D) inspectDimension(sheet, drawing, (Dimension2D) item);
                    else if (item != null && checkedDimensions.add("drafted|" + type + "|" + item.GetId())) {
                        manual(Topic.DIMENSIONS, 0, "Drawing dimension " + item.GetId(),
                            "This drawing dimension is not exposed as a displayed dimension by J-Link.");
                    }
                }
            } catch (XToolkitNotFound none) {
                // The drawing may have no drawing-owned dimensions of this type.
            } catch (jxthrowable error) {
                manual(Topic.DIMENSIONS, sheet, "Drawing dimensions",
                    "Creo could not list drawing-owned dimensions: " + error.toString());
            }
        }
        try {
            Models owners = drawing.ListModels();
            for (int index = 0; owners != null && index < owners.getarraysize(); index++) {
                Model owner = owners.get(index);
                if (owner == null) continue;
                for (ModelItemType type : types) {
                    try {
                        Dimension2Ds shown = drawing.ListShownDimensions(owner, type);
                        for (int dim = 0; shown != null && dim < shown.getarraysize(); dim++) {
                            inspectDimension(sheet, owner, shown.get(dim));
                        }
                    } catch (XToolkitNotFound none) {
                        // No model dimensions of this type are shown.
                    } catch (jxthrowable error) {
                        manual(Topic.DIMENSIONS, sheet, "Model dimensions",
                            "Creo could not list shown dimensions: " + error.toString());
                    }
                }
            }
        } catch (XToolkitNotFound none) {
            // A drawing can contain drafted dimensions only.
        } catch (jxthrowable error) {
            manual(Topic.DIMENSIONS, sheet, "Model dimensions",
                "Creo could not list the drawing models: " + error.toString());
        }
    }

    private void inspectDimension(int sheet, Model owner, Dimension2D dimension) {
        if (dimension == null) return;
        try {
            if (!dimension.GetIsDisplayed()) return;
            String text = NexusDrawingExtractor.dimensionPatternText(dimension);
            boolean reference = settings.isReference(dimension.GetIsReference(), text);
            if (!reference && settings.hasReferencePattern()) {
                reference = settings.isReference(false, NexusDrawingExtractor.readableDimensionText(dimension, text));
            }
            if (reference && !settings.enabled("references", false)) return;
            View2D view;
            try {
                view = dimension.GetView();
            } catch (XToolkitNotFound noView) {
                view = null;
            }
            int locatedSheet = view == null ? 0 : view.GetSheetNumber();
            if (locatedSheet != 0 && locatedSheet != sheet) return;
            String viewName = view == null ? "" : view.GetName();
            if (viewName == null) viewName = "";
            int id = dimension.GetId();
            String key = owner.GetFileName() + "|" + reference + "|" + id + "|" + locatedSheet + "|" + viewName;
            if (!checkedDimensions.add(key)) return;
            String label = "Dimension " + id + (viewName.isEmpty() ? "" : " / " + viewName);
            if (settings.enabled("override", true)) {
                if (OVERRIDE.matcher(text).find()) {
                    add(Topic.DIMENSIONS, Severity.WARNING, locatedSheet, label, text,
                        "Review the @O display override. Nominal value: " + dimension.GetDimValue());
                }
            }
            if (settings.enabled("tolerance", false) && !dimension.GetIsToleranceDisplayed()) {
                add(Topic.DIMENSIONS, Severity.WARNING, locatedSheet, label, "No visible tolerance", "Display a tolerance on this dimension");
            }
        } catch (jxthrowable error) {
            manual(Topic.DIMENSIONS, sheet, "Dimension", "Creo could not read a displayed dimension: " + error.toString());
        }
    }

    private void flagUnresolved(Topic topic, int sheet, String label, String actual, String symbolic) {
        Matcher matches = PARAMETER.matcher(actual);
        String normalizedSymbolic = normalize(symbolic);
        while (matches.find()) {
            if (normalizedSymbolic.contains(normalize(matches.group()))) {
                add(topic, Severity.WARNING, sheet, label, actual, "Resolve the parameter " + matches.group());
                return;
            }
        }
    }

    private void manual(Topic topic, int sheet, String check, String detail) {
        add(topic, Severity.MANUAL, sheet, check, detail, "");
    }

    private void add(Topic topic, Severity severity, int sheet, String check, String actual, String expected) {
        findings.add(new Finding(topic, severity, sheet, check, actual, expected));
    }

    private void showReport() throws jxthrowable {
        int warnings = 0;
        int matches = 0;
        for (Finding finding : findings) {
            if (finding.severity == Severity.WARNING) warnings++;
            if (finding.severity == Severity.MATCH) matches++;
        }

        final JTabbedPane tabs = new JTabbedPane();
        tabs.setTabLayoutPolicy(JTabbedPane.SCROLL_TAB_LAYOUT);
        tabs.setPreferredSize(new Dimension(960, 380));
        final JButton go = new JButton("Go to Sheet");
        ListSelectionListener selectionChanged = new ListSelectionListener() {
            public void valueChanged(ListSelectionEvent event) {
                updateSheetButton(go, tabs);
            }
        };
        int firstWithResults = -1;
        for (Topic topic : Topic.values()) {
            List<Finding> results = new ArrayList<Finding>();
            for (Finding finding : findings) {
                if (finding.topic == topic) results.add(finding);
            }
            if (results.isEmpty()) {
                if (topic != Topic.DRAWING) tabs.addTab(topic.label, new JScrollPane(emptyTopic()));
                continue;
            }
            if (firstWithResults < 0) firstWithResults = tabs.getTabCount();
            FindingsTable table = new FindingsTable(results);
            table.setRowSelectionInterval(0, 0);
            table.getSelectionModel().addListSelectionListener(selectionChanged);
            tabs.addTab(topic.label + " (" + results.size() + ")", new JScrollPane(table));
        }
        if (firstWithResults >= 0) tabs.setSelectedIndex(firstWithResults);
        tabs.addChangeListener(new ChangeListener() {
            public void stateChanged(ChangeEvent event) {
                updateSheetButton(go, tabs);
            }
        });
        updateSheetButton(go, tabs);

        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.add(new JLabel(drawing.GetFileName() + "  |  Warnings: " + warnings
            + "  |  Matches: " + matches + "  |  Manual review: " + (findings.size() - warnings - matches)),
            BorderLayout.NORTH);
        panel.add(tabs, BorderLayout.CENTER);
        final JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
            findings.isEmpty() ? new Object[] {"Close"} : new Object[] {go, "Close"}, "Close");
        go.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent event) {
                pane.setValue(go);
            }
        });
        if (go == NexusDialogs.show(pane, "Nexus Drawing Check")) {
            Finding finding = selectedFinding(tabs);
            if (finding != null && finding.sheet > 0) drawing.SetCurrentSheetNumber(finding.sheet);
        }
    }

    private static JLabel emptyTopic() {
        JLabel message = new JLabel("No results for this topic.");
        message.setVerticalAlignment(JLabel.TOP);
        message.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        return message;
    }

    private static Finding selectedFinding(JTabbedPane tabs) {
        JScrollPane scroll = (JScrollPane) tabs.getSelectedComponent();
        Component view = scroll == null ? null : scroll.getViewport().getView();
        return view instanceof FindingsTable ? ((FindingsTable) view).selectedFinding() : null;
    }

    private static void updateSheetButton(JButton button, JTabbedPane tabs) {
        Finding finding = selectedFinding(tabs);
        button.setEnabled(finding != null && finding.sheet > 0);
    }

    static String normalize(String value) {
        return value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String stringText(stringseq values) throws jxthrowable {
        StringBuilder text = new StringBuilder();
        for (int index = 0; values != null && index < values.getarraysize(); index++) {
            if (index > 0) text.append(' ');
            text.append(values.get(index));
        }
        return text.toString();
    }

    private enum Topic {
        DRAWING("Drawing"), NOTES("Notes"), TITLE_BLOCK("Title Block"), DIMENSIONS("Dimensions"), GTOLS("GTOLs"),
        DRAWING_PARAMETERS("Drawing Parameters"), MODEL_PARAMETERS("Model Parameters");

        final String label;
        Topic(String label) { this.label = label; }
    }

    private enum Severity {
        MATCH("Match", new Color(21, 87, 52), new Color(232, 247, 236)),
        WARNING("Warning", new Color(119, 66, 6), new Color(255, 243, 218)),
        MANUAL("Manual review", new Color(68, 80, 94), new Color(240, 243, 247));

        final String label;
        final Color text, background;
        Severity(String label, Color text, Color background) {
            this.label = label;
            this.text = text;
            this.background = background;
        }
    }

    private static final class Finding {
        final Topic topic;
        final Severity severity;
        final String check, actual, expected;
        final int sheet;

        Finding(Topic topic, Severity severity, int sheet, String check, String actual, String expected) {
            this.topic = topic;
            this.severity = severity;
            this.sheet = sheet;
            this.check = check;
            this.actual = actual;
            this.expected = expected;
        }
    }

    private static final class FindingsTable extends JTable {
        private static final long serialVersionUID = 1L;
        private final FindingsModel results;

        FindingsTable(List<Finding> findings) {
            super(new FindingsModel(findings));
            results = (FindingsModel) getModel();
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            setRowHeight(25);
            setAutoCreateRowSorter(true);
            setFillsViewportHeight(true);
            getColumnModel().getColumn(0).setPreferredWidth(115);
            getColumnModel().getColumn(1).setMaxWidth(60);
            getColumnModel().getColumn(2).setPreferredWidth(290);
            getColumnModel().getColumn(3).setPreferredWidth(230);
            getColumnModel().getColumn(4).setPreferredWidth(230);
            setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
                private static final long serialVersionUID = 1L;
                public Component getTableCellRendererComponent(JTable table, Object value,
                        boolean selected, boolean focused, int row, int column) {
                    super.getTableCellRendererComponent(table, value, selected, focused, row, column);
                    Severity severity = findingAt(row).severity;
                    boolean statusCell = convertColumnIndexToModel(column) == 0;
                    if (!selected || statusCell) setBackground(severity.background);
                    Color rowText = selected ? table.getSelectionForeground() : table.getForeground();
                    setForeground(statusCell ? severity.text : rowText);
                    if (statusCell) setFont(table.getFont().deriveFont(Font.BOLD));
                    return this;
                }
            });
        }

        private Finding findingAt(int row) { return results.findings.get(convertRowIndexToModel(row)); }

        Finding selectedFinding() {
            int row = getSelectedRow();
            return row < 0 ? null : findingAt(row);
        }

        public String getToolTipText(MouseEvent event) {
            int row = rowAtPoint(event.getPoint());
            int column = columnAtPoint(event.getPoint());
            return row < 0 || column < 0 ? null : String.valueOf(getValueAt(row, column));
        }
    }

    private static final class FindingsModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private static final String[] LABELS = {"Result", "Sheet", "Check", "Found", "Expected"};
        private final List<Finding> findings;
        FindingsModel(List<Finding> findings) { this.findings = findings; }
        public int getRowCount() { return findings.size(); }
        public int getColumnCount() { return LABELS.length; }
        public String getColumnName(int column) { return LABELS[column]; }
        public Object getValueAt(int row, int column) {
            Finding finding = findings.get(row);
            switch (column) {
                case 0: return finding.severity.label;
                case 1: return finding.sheet == 0 ? "-" : String.valueOf(finding.sheet);
                case 2: return finding.check;
                case 3: return finding.actual;
                default: return finding.expected;
            }
        }
    }
}
