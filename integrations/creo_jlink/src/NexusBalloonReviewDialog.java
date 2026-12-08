import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.swing.BorderFactory;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.JOptionPane;
import javax.swing.SpinnerNumberModel;
import javax.swing.event.ChangeEvent;
import javax.swing.event.ChangeListener;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;

/** Read-only Phase 1 characteristic list; never edits the active drawing. */
public final class NexusBalloonReviewDialog {
    private NexusBalloonReviewDialog() { }

    public static void show(NexusDrawingExtractor.Report report) {
        final List<NexusDrawingExtractor.Characteristic> dimensionsRead = report.characteristics;
        final JTable table = new JTable(new CharacteristicTableModel(dimensionsRead)) {
            private static final long serialVersionUID = 1L;
            public Component prepareRenderer(TableCellRenderer renderer, int row, int column) {
                Component cell = super.prepareRenderer(renderer, row, column);
                if (convertColumnIndexToModel(column) == 1 && cell instanceof JLabel) {
                    JLabel label = (JLabel) cell;
                    Font font = getFont();
                    if (label.getText().indexOf('\u2300') >= 0 && !font.canDisplay('\u2300')) {
                        Font symbols = new Font("Segoe UI Symbol", font.getStyle(), font.getSize());
                        if (symbols.canDisplay('\u2300')) font = symbols;
                        else label.setText(label.getText().replace('\u2300', '\u00d8'));
                    }
                    label.setFont(font);
                }
                if (!isCellSelected(row, column)) {
                    boolean warning = dimensionsRead.get(convertRowIndexToModel(row)).balloonWarning;
                    cell.setBackground(warning ? new Color(255, 240, 214) : getBackground());
                    cell.setForeground(warning ? new Color(90, 54, 14) : getForeground());
                }
                return cell;
            }
        };
        table.setAutoCreateRowSorter(true);
        table.setFillsViewportHeight(true);
        table.setRowHeight(23);
        table.getTableHeader().setToolTipText("Dimension text uses nominal values from Creo. Drawing precision and tolerances may display differently.");
        JPanel dimensions = new JPanel(new BorderLayout(6, 6));
        int flagged = 0;
        for (NexusDrawingExtractor.Characteristic dimension : dimensionsRead) if (dimension.balloonWarning) flagged++;
        dimensions.add(new JLabel(dimensionsRead.size() + " dimensions | " + flagged + " balloon issue(s)"), BorderLayout.NORTH);
        table.getColumnModel().getColumn(3).setPreferredWidth(220);
        table.getColumnModel().getColumn(1).setPreferredWidth(175);
        dimensions.add(new JScrollPane(table), BorderLayout.CENTER);
        JTabbedPane tabs = new JTabbedPane();
        tabs.setPreferredSize(new Dimension(910, 410));
        tabs.addTab("Balloon Check", balloonCheckPanel(report));
        tabs.addTab("Dimensions", dimensions);
        if (!report.warnings.isEmpty()) {
            JTextArea warnings = new JTextArea();
            for (String warning : report.warnings) warnings.append(warning + "\n");
            warnings.setEditable(false);
            warnings.setCaretPosition(0);
            tabs.addTab("Scan Notes", new JScrollPane(warnings));
        }
        JOptionPane pane = new JOptionPane(tabs, JOptionPane.PLAIN_MESSAGE, JOptionPane.DEFAULT_OPTION);
        NexusDialogs.show(pane, "Nexus Ballooning Analysis - " + report.drawingName);
    }

    private static JPanel balloonCheckPanel(final NexusDrawingExtractor.Report report) {
        final JComboBox<String> scope = new JComboBox<String>(new String[] {"By sheet", "Whole drawing"});
        final JSpinner increment = new JSpinner(new SpinnerNumberModel(1, 1, Integer.MAX_VALUE, 1));
        final DefaultTableModel results = new DefaultTableModel(
            new String[] {"Scope", "Check", "Number", "Details"}, 0) {
            private static final long serialVersionUID = 1L;
            public boolean isCellEditable(int row, int column) { return false; }
        };
        final JLabel status = new JLabel();
        final Runnable refresh = new Runnable() {
            public void run() {
                results.setRowCount(0);
                int step = ((Number) increment.getValue()).intValue();
                if (scope.getSelectedIndex() == 0) {
                    for (int sheet = 1; sheet <= report.sheetCount; sheet++) {
                        checkScope(results, report, sheet, step);
                    }
                } else {
                    checkScope(results, report, 0, step);
                }
                status.setText(report.balloons.size() + " numbered symbol(s) read. Gaps are checked between the first and last numbers in each scope.");
            }
        };
        scope.addActionListener(new ActionListener() {
            public void actionPerformed(ActionEvent event) { refresh.run(); }
        });
        increment.addChangeListener(new ChangeListener() {
            public void stateChanged(ChangeEvent event) { refresh.run(); }
        });
        refresh.run();
        JPanel options = new JPanel();
        options.add(new JLabel("Scope"));
        options.add(scope);
        options.add(new JLabel("Expected increment"));
        options.add(increment);
        JTable table = new JTable(results);
        table.setAutoCreateRowSorter(true);
        table.setFillsViewportHeight(true);
        table.setRowHeight(23);
        table.getColumnModel().getColumn(0).setPreferredWidth(90);
        table.getColumnModel().getColumn(1).setPreferredWidth(150);
        table.getColumnModel().getColumn(2).setPreferredWidth(130);
        table.getColumnModel().getColumn(3).setPreferredWidth(500);
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        panel.add(options, BorderLayout.NORTH);
        panel.add(new JScrollPane(table), BorderLayout.CENTER);
        panel.add(status, BorderLayout.SOUTH);
        return panel;
    }

    private static void checkScope(DefaultTableModel results, NexusDrawingExtractor.Report report, int sheet, int step) {
        String scope = sheet == 0 ? "Whole drawing" : "Sheet " + sheet;
        boolean incomplete = sheet == 0 ? !report.incompleteBalloonSheets.isEmpty()
            : report.incompleteBalloonSheets.contains(Integer.valueOf(sheet));
        int firstRow = results.getRowCount();
        TreeMap<Integer, List<NexusDrawingExtractor.Balloon>> numbers = new TreeMap<Integer, List<NexusDrawingExtractor.Balloon>>();
        for (NexusDrawingExtractor.Balloon balloon : report.balloons) {
            if (sheet != 0 && balloon.sheet != sheet) continue;
            Integer number = balloon.number;
            if (number == null) {
                results.addRow(new Object[] {scope, "Invalid label", balloon.label.isEmpty() ? "(blank)" : balloon.label,
                    "Sheet " + balloon.sheet + ", symbol " + balloon.id});
                continue;
            }
            List<NexusDrawingExtractor.Balloon> instances = numbers.get(number);
            if (instances == null) {
                instances = new ArrayList<NexusDrawingExtractor.Balloon>();
                numbers.put(number, instances);
            }
            instances.add(balloon);
        }
        if (incomplete) {
            results.addRow(new Object[] {scope, "Incomplete scan", "", "See Scan Notes. Missing numbers could not be determined."});
        }
        long expected = numbers.isEmpty() ? 0L : numbers.firstKey().longValue();
        for (Map.Entry<Integer, List<NexusDrawingExtractor.Balloon>> entry : numbers.entrySet()) {
            int number = entry.getKey().intValue();
            if (entry.getValue().size() > 1) {
                StringBuilder locations = new StringBuilder();
                for (NexusDrawingExtractor.Balloon balloon : entry.getValue()) {
                    if (locations.length() > 0) locations.append(" | ");
                    locations.append("Sheet ").append(balloon.sheet).append(", symbol ").append(balloon.id);
                }
                results.addRow(new Object[] {scope, "Duplicate", number, locations.toString()});
            }
            if (incomplete) continue;
            long distance = number - expected;
            if (distance < 0 || distance % step != 0) {
                results.addRow(new Object[] {scope, "Off sequence", number, "Does not follow the expected increment"});
                continue;
            }
            if (distance > 0) {
                long last = number - (long) step;
                String gap = expected == last ? String.valueOf(expected) : expected + " to " + last;
                results.addRow(new Object[] {scope, "Missing number(s)", gap, (distance / step) + " missing"});
            }
            expected = number + (long) step;
        }
        if (firstRow == results.getRowCount()) {
            results.addRow(new Object[] {scope, numbers.isEmpty() ? "No numbered balloons" : "No issues found", "", ""});
        }
    }

    private static final class CharacteristicTableModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final String[] columns = new String[] {
            "Sheet", "Dimension text", "Balloon number(s)", "Balloon check", "Dimension kind", "View", "Owner",
            "Item ID", "Characteristic", "Raw X", "Raw Y", "Raw Z"
        };
        private final List<NexusDrawingExtractor.Characteristic> rows;
        CharacteristicTableModel(List<NexusDrawingExtractor.Characteristic> rows) { this.rows = rows; }
        public int getRowCount() { return rows.size(); }
        public int getColumnCount() { return columns.length; }
        public String getColumnName(int column) { return columns[column]; }
        public Object getValueAt(int row, int column) {
            NexusDrawingExtractor.Characteristic item = rows.get(row);
            switch (column) {
                case 0: return item.sheetNumber > 0 ? Integer.valueOf(item.sheetNumber) : "";
                case 1: return item.dimensionText.replace("\n", " | ");
                case 2: return item.balloonNumbers;
                case 3: return item.balloonStatus;
                case 4: return item.referenceDimension ? "Reference" : "Standard";
                case 5: return item.viewName;
                case 6: return item.ownerName;
                case 7: return Integer.valueOf(item.itemId);
                case 8: return item.characteristicType;
                case 9: return Double.isNaN(item.x) ? "" : Double.valueOf(item.x);
                case 10: return Double.isNaN(item.y) ? "" : Double.valueOf(item.y);
                case 11: return Double.isNaN(item.z) ? "" : Double.valueOf(item.z);
                default: return "";
            }
        }
        public boolean isCellEditable(int row, int column) { return false; }
    }
}
