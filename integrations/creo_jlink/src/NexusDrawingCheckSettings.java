import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTabbedPane;
import javax.swing.JTextArea;
import javax.swing.JTextField;

import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;

/** Local settings shared by the drawing check command and its settings window. */
final class NexusDrawingCheckSettings {
    static final String REQUIRED = "Required";
    static final String FIXED = "Fixed text";
    static final String DRAWING_PARAMETER = "Drawing parameter";
    static final String MODEL_PARAMETER = "Model parameter";
    static final String NEXUS_ITEM = "Nexus Item";
    static final String[] SOURCES = {REQUIRED, FIXED, DRAWING_PARAMETER, MODEL_PARAMETER, NEXUS_ITEM};

    private final Properties values = new Properties();
    private Pattern referencePattern;

    static NexusDrawingCheckSettings load() throws Exception {
        NexusDrawingCheckSettings settings = new NexusDrawingCheckSettings();
        File file = settingsFile();
        if (file.isFile()) {
            try (FileInputStream input = new FileInputStream(file)) {
                settings.values.load(input);
            }
        }
        settings.referencePattern = compileReferencePattern(settings.text("referenceRegex"));
        return settings;
    }

    String text(String key) { return values.getProperty(key, ""); }
    String value(String key) { return values.getProperty(key); }
    boolean enabled(String key, boolean fallback) {
        return Boolean.parseBoolean(values.getProperty(key, String.valueOf(fallback)));
    }

    static void open(Session session, Model2D drawing, NexusApiClient api) throws Exception {
        open(session, drawing, api, false);
    }

    static void open(Session session, Model2D drawing, NexusApiClient api, boolean showChecklist) throws Exception {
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
        JCheckBox everySheet = new JCheckBox("Check each matching sheet", current.enabled("everySheet", false));
        JPanel titleOptions = new JPanel(new GridLayout(0, 2, 6, 5));
        titleOptions.add(new JLabel("Format filename, optional (e.g. a3.frm)"));
        titleOptions.add(format);
        titleOptions.add(new JLabel("Content-based rules (default is sheet 1)"));
        titleOptions.add(everySheet);
        NexusDrawingTitleTables.Editor titleEditor = new NexusDrawingTitleTables.Editor(current, session, drawing);
        JPanel titlePanel = new JPanel(new BorderLayout(6, 6));
        titlePanel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        titlePanel.add(titleOptions, BorderLayout.NORTH);
        titlePanel.add(titleEditor.panel, BorderLayout.CENTER);
        tabs.addTab("Title Block Tables", titlePanel);

        JCheckBox override = new JCheckBox("Flag dimension text with the Creo @O override marker", current.enabled("override", true));
        JCheckBox tolerance = new JCheckBox("Require a visible tolerance on each checked dimension", current.enabled("tolerance", false));
        JCheckBox references = new JCheckBox("Include reference dimensions", current.enabled("references", false));
        JTextField referenceRegex = new JTextField(current.text("referenceRegex"));
        referenceRegex.setToolTipText("In a full Java regex, escape literal parentheses with a backslash.");
        JCheckBox referenceBalloons = new JCheckBox("Require balloons on reference dimensions",
            current.enabled("referenceBalloons", false));
        JCheckBox gtol = new JCheckBox("Remind the reviewer to inspect GTOLs manually", current.enabled("gtol", true));
        JPanel dimensions = new JPanel(new GridLayout(0, 1, 5, 5));
        dimensions.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        dimensions.add(override);
        dimensions.add(tolerance);
        dimensions.add(references);
        dimensions.add(new JLabel("Reference text pattern (Java regex). Example: ($dim) matches a dimension in parentheses."));
        dimensions.add(new JLabel("The pattern checks dimension text without Creo formatting codes. Use $dim for a value or symbol."));
        dimensions.add(referenceRegex);
        dimensions.add(referenceBalloons);
        dimensions.add(gtol);
        JPanel dimensionTab = new JPanel(new BorderLayout());
        dimensionTab.add(dimensions, BorderLayout.NORTH);
        tabs.addTab("Dimensions & GTOLs", dimensionTab);
        NexusDrawingMetadata metadata = NexusDrawingMetadata.load(drawing, api);
        NexusDrawingMetadata.Editor metadataEditor = metadata.new Editor(drawing, current);
        tabs.addTab("Nexus Metadata", metadataEditor.panel);
        NexusDrawingValidation.ChecklistEditor checklist = new NexusDrawingValidation.ChecklistEditor(current);
        tabs.addTab("Validation Checklist", checklist.panel);
        if (showChecklist) tabs.setSelectedComponent(checklist.panel);
        tabs.setPreferredSize(new Dimension(950, 450));

        while (true) {
            String save = "Save Settings";
            JOptionPane pane = new JOptionPane(tabs, JOptionPane.PLAIN_MESSAGE, 0, null,
                new Object[] {save, "Cancel"}, save);
            titleEditor.setSettingsPane(pane);
            Object action = NexusDialogs.show(pane, "Nexus Drawing Check Settings");
            if (titleEditor.handle(action)) continue;
            if (!save.equals(action)) return;
            if (!titleEditor.finishEditing()) continue;
            if (!metadataEditor.finishEditing()) continue;
            if (!checklist.finishEditing()) continue;
            NexusDrawingCheckSettings updated = new NexusDrawingCheckSettings();
            updated.values.putAll(current.values);
            for (String key : current.values.stringPropertyNames()) {
                if (key.startsWith("title.")) updated.values.remove(key);
            }
            try {
                compileReferencePattern(referenceRegex.getText().trim());
                titleEditor.saveTo(updated);
                metadataEditor.saveTo(updated);
                checklist.saveTo(updated);
            } catch (PatternSyntaxException error) {
                NexusDialogs.warning("Invalid reference dimension regex: " + error.getDescription(), "Drawing Check Settings");
                continue;
            } catch (IllegalArgumentException error) {
                NexusDialogs.warning(error.getMessage(), "Drawing Check Settings");
                continue;
            }
            updated.put("notes", notes.getText());
            updated.put("unresolved", unresolved.isSelected());
            updated.put("format", format.getText().trim());
            updated.put("marker", null);
            updated.put("everySheet", everySheet.isSelected());
            updated.put("override", override.isSelected());
            updated.put("tolerance", tolerance.isSelected());
            updated.put("references", references.isSelected());
            updated.put("referenceRegex", referenceRegex.getText().trim());
            updated.put("referenceBalloons", referenceBalloons.isSelected());
            updated.put("gtol", gtol.isSelected());
            updated.save();
            return;
        }
    }

    boolean isReference(boolean creoReference, String dimensionText) {
        return creoReference || (referencePattern != null && referencePattern.matcher(dimensionText.trim()).find());
    }

    boolean hasReferencePattern() { return referencePattern != null; }

    private static Pattern compileReferencePattern(String expression) {
        if (expression.isEmpty()) return null;
        String regex = "($dim)".equals(expression) ? "(?m)^\\s*\\(\\s*$dim\\s*\\)\\s*$" : expression;
        return Pattern.compile(regex.replace("$dim", "(?:(?i:@D|@S)|[+-]?(?:\\d+(?:[.,]\\d+)?|[.,]\\d+))"));
    }

    void put(String key, Object value) {
        if (value == null) values.remove(key);
        else values.setProperty(key, String.valueOf(value));
    }

    static File settingsDirectory() {
        String local = System.getenv("LOCALAPPDATA");
        if (local == null || local.trim().isEmpty()) {
            local = new File(System.getProperty("user.home"), "AppData" + File.separator + "Local").getPath();
        }
        return new File(local, "CreoVCS" + File.separator + "jlink");
    }

    private static File settingsFile() { return new File(settingsDirectory(), "drawing-check.properties"); }

    void save() throws Exception {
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
