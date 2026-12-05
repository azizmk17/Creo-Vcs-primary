import java.awt.BorderLayout;
import java.awt.Dimension;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.table.AbstractTableModel;

/** Read-only Phase 1 characteristic list; never edits the active drawing. */
public final class NexusBalloonReviewDialog {
    private NexusBalloonReviewDialog() { }

    public static void show(NexusDrawingExtractor.Report report) {
        final JTable table = new JTable(new CharacteristicTableModel(report.characteristics));
        table.setAutoCreateRowSorter(true);
        table.setFillsViewportHeight(true);
        table.setRowHeight(23);
        table.setPreferredScrollableViewportSize(new Dimension(1050, 440));
        String warning = "Read-only extraction: " + report.characteristics.size()
            + " dimensions on " + report.sheetCount + " sheet(s). Coordinates are raw Creo "
            + "location values and have NOT been validated as sheet coordinates. GD&T and "
            + "balloon placement are not included; this dialog cannot apply changes.";

        JPanel content = new JPanel(new BorderLayout(8, 8));
        content.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        JLabel banner = new JLabel("<html><b>" + escape(warning) + "</b></html>", SwingConstants.LEFT);
        content.add(banner, BorderLayout.NORTH);
        content.add(new JScrollPane(table), BorderLayout.CENTER);
        StringBuilder footer = new StringBuilder();
        footer.append(report.drawingName).append(" — ").append(report.viewCount).append(" view(s)");
        footer.append("; unclassified detail entities: ").append(report.unclassifiedDetailEntities);
        if (report.unreadableViews > 0) footer.append("; unreadable view entries: ").append(report.unreadableViews);
        footer.append(". Cancel or close to finish; no drawing changes were made.");
        content.add(new JLabel(footer.toString()), BorderLayout.SOUTH);

        JDialog dialog = new JDialog((java.awt.Frame) null, "Nexus Ballooning — Analysis", true);
        dialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        dialog.setContentPane(content);
        dialog.pack();
        dialog.setLocationRelativeTo(null);
        dialog.setAlwaysOnTop(true);
        dialog.setVisible(true);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static final class CharacteristicTableModel extends AbstractTableModel {
        private static final long serialVersionUID = 1L;
        private final String[] columns = new String[] {
            "Sheet", "View", "Owner", "Item ID", "Item type", "Characteristic",
            "Creo text", "Raw X", "Raw Y", "Raw Z", "Coordinate status"
        };
        private final List<NexusDrawingExtractor.Characteristic> rows;
        CharacteristicTableModel(List<NexusDrawingExtractor.Characteristic> rows) { this.rows = rows; }
        public int getRowCount() { return rows.size(); }
        public int getColumnCount() { return columns.length; }
        public String getColumnName(int column) { return columns[column]; }
        public Object getValueAt(int row, int column) {
            NexusDrawingExtractor.Characteristic item = rows.get(row);
            switch (column) {
                case 0: return Integer.valueOf(item.sheetNumber);
                case 1: return item.viewName;
                case 2: return item.ownerName;
                case 3: return Integer.valueOf(item.itemId);
                case 4: return item.itemType;
                case 5: return item.characteristicType;
                case 6: return item.dimensionText;
                case 7: return Double.valueOf(item.x);
                case 8: return Double.valueOf(item.y);
                case 9: return Double.valueOf(item.z);
                case 10: return item.coordinateFrameVerified ? "Verified" : "UNVERIFIED";
                default: return "";
            }
        }
        public boolean isCellEditable(int row, int column) { return false; }
    }
}
