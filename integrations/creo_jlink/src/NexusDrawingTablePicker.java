import java.awt.BorderLayout;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTable;
import javax.swing.ListSelectionModel;
import javax.swing.table.DefaultTableModel;

import com.ptc.cipjava.jxthrowable;
import com.ptc.cipjava.stringseq;
import com.ptc.pfc.pfcBase.Outline3D;
import com.ptc.pfc.pfcBase.Point3D;
import com.ptc.pfc.pfcExceptions.XToolkitAbort;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcExceptions.XToolkitUserAbort;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSelect.Selection;
import com.ptc.pfc.pfcSelect.SelectionBuffer;
import com.ptc.pfc.pfcSelect.Selections;
import com.ptc.pfc.pfcSession.MouseButton;
import com.ptc.pfc.pfcSession.MouseStatus;
import com.ptc.pfc.pfcSession.Session;
import com.ptc.pfc.pfcTable.ParamMode;
import com.ptc.pfc.pfcTable.Table;
import com.ptc.pfc.pfcTable.TableCell;
import com.ptc.pfc.pfcTable.TableInfo;
import com.ptc.pfc.pfcTable.Tables;
import com.ptc.pfc.pfcTable.pfcTable;

/** Identifies a drawing table or a cell without changing the drawing. */
final class NexusDrawingTablePicker {
    private static final int PREVIEW_ROWS = 40;
    static final class Pick {
        final String drawing;
        final int id, sheet;
        final String description;

        Pick(String drawing, int id, int sheet, String description) {
            this.drawing = drawing;
            this.id = id;
            this.sheet = sheet;
            this.description = description;
        }

        public String toString() {
            return "Sheet " + sheet + " / Table " + id + description;
        }
    }

    static final class Result {
        final Pick table;
        final Table item;
        final int row, column;

        Result(Pick table, Table item, int row, int column) {
            this.table = table;
            this.item = item;
            this.row = row;
            this.column = column;
        }
    }

    static String drawingKey(Model2D drawing) throws jxthrowable {
        String local = NexusDrawingMetadata.localDrawingScope(drawing);
        return local.isEmpty() ? NexusJLink.logicalCreoFileName(drawing.GetFileName()) : local;
    }

    static boolean onSheet(Table table, int sheet) throws jxthrowable {
        for (int segment = 0; segment < table.GetSegmentCount(); segment++) {
            if (table.GetSegmentSheet(segment) == sheet) return true;
        }
        return false;
    }

    static List<Table> tables(Model2D drawing) throws jxthrowable {
        List<Table> result = new ArrayList<Table>();
        try {
            Tables tables = drawing.ListTables();
            for (int index = 0; tables != null && index < tables.getarraysize(); index++) {
                Table table = tables.get(index);
                if (table != null) result.add(table);
            }
        } catch (XToolkitNotFound absent) {
            // A drawing can have no tables.
        }
        return result;
    }

    static Result pick(Session session, Model2D drawing, boolean cell, Pick preferred) throws jxthrowable {
        Result hit = null;
        String stage = "read the drawing click";
        try {
            showPickPrompt(session, cell);
            MouseStatus mouse = session.UIGetNextMousePick(null);
            if (mouse == null || mouse.GetSelectedButton() != MouseButton.MOUSE_BTN_LEFT) return null;

            stage = "locate the clicked table";
            Model current = session.GetCurrentModel();
            if (!(current instanceof Model2D)
                    || !drawingKey(drawing).equalsIgnoreCase(drawingKey((Model2D) current))) {
                throw new IllegalArgumentException("Return to the drawing before picking a table.");
            }
            int sheet = drawing.GetCurrentSheetNumber();
            hit = atPoint(sheetTables(drawing, sheet), mouse.GetPosition(), cell);
        } catch (XToolkitAbort | XToolkitUserAbort canceled) {
            return null;
        } catch (jxthrowable unavailable) {
            System.out.println("Nexus could not " + stage + ". Opening the table preview. " + unavailable);
        }
        if (hit == null) return fromPreview(drawing, cell, preferred);
        if (!cell) return hit;
        try {
            return chooseCell(hit.table, hit.item, hit.row, hit.column);
        } catch (jxthrowable unavailable) {
            System.out.println("Nexus could not open the grid for the clicked table: " + unavailable);
            return fromPreview(drawing, true, preferred);
        }
    }

    private static void showPickPrompt(Session session, boolean cell) {
        try {
            session.UIDisplayMessage("nexus_jlink.txt", cell ? "NexusDrawingCellPrompt" : "NexusDrawingTablePrompt", null);
        } catch (jxthrowable unavailable) {
            System.out.println("Nexus drawing table pick prompt unavailable: " + unavailable);
        }
    }

    private static Result atPoint(List<SheetTable> tables, Point3D point, boolean cell) throws jxthrowable {
        SheetTable hit = null;
        for (SheetTable table : tables) {
            if (!table.contains(point)) continue;
            if (hit != null) return null;
            hit = table;
        }
        if (hit == null) return null;

        if (cell) {
            try {
                Result positioned = hit.cellAt(point);
                if (positioned != null) return positioned;
            } catch (jxthrowable unavailable) {
                System.out.println("Nexus drawing cell position unavailable: " + unavailable);
            }
        }
        return new Result(hit.pick, hit.item, 0, 0);
    }

    static Result preselectedTable(Session session, Model2D drawing) throws jxthrowable {
        Selection selection;
        Table table;
        try {
            SelectionBuffer buffer = session.GetCurrentSelectionBuffer();
            Selections selected = buffer == null ? null : buffer.GetContents();
            if (selected == null || selected.getarraysize() != 1) return null;
            selection = selected.get(0);
            if (!(selection.GetSelItem() instanceof Table)) return null;
            table = (Table) selection.GetSelItem();
        } catch (XToolkitNotFound absent) {
            return null;
        }
        Integer segment = null;
        try {
            segment = selection.GetSelTableSegment();
        } catch (jxthrowable absent) {
            // A table selected in the tree can have no selected segment.
        }
        int active = drawing.GetCurrentSheetNumber();
        int sheet = segment != null && segment.intValue() >= 0 && segment.intValue() < table.GetSegmentCount()
            ? table.GetSegmentSheet(segment.intValue()) : onSheet(table, active) ? active : table.GetSegmentSheet(0);
        return new Result(new Pick(drawingKey(drawing), table.GetId(), sheet, ""), table, 0, 0);
    }

    private static List<SheetTable> sheetTables(Model2D drawing, int sheet) throws jxthrowable {
        List<SheetTable> result = new ArrayList<SheetTable>();
        String key = drawingKey(drawing);
        for (Table table : tables(drawing)) {
            int segmentCount = table.GetSegmentCount();
            for (int segment = 0; segment < segmentCount; segment++) {
                if (table.GetSegmentSheet(segment) != sheet) continue;
                try {
                    TableInfo info = table.GetInfo(segment);
                    Outline3D outline = info == null ? null : info.GetOutline();
                    if (outline != null) {
                        result.add(new SheetTable(new Pick(key, table.GetId(), sheet, ""), table, segment,
                            info, outline.get(0), outline.get(1)));
                    }
                } catch (jxthrowable unavailable) {
                    // The list and cell grid can still show tables without readable bounds.
                }
            }
        }
        return result;
    }

    private static final class SheetTable {
        final Pick pick;
        final Table item;
        final int segment;
        final TableInfo info;
        final double left, right, bottom, top;

        SheetTable(Pick pick, Table item, int segment, TableInfo info, Point3D first, Point3D second)
                throws jxthrowable {
            this.pick = pick;
            this.item = item;
            this.segment = segment;
            this.info = info;
            left = Math.min(first.get(0), second.get(0));
            right = Math.max(first.get(0), second.get(0));
            bottom = Math.min(first.get(1), second.get(1));
            top = Math.max(first.get(1), second.get(1));
        }

        boolean contains(Point3D point) throws jxthrowable {
            return point != null && right > left && top > bottom && point.get(0) >= left
                && point.get(0) <= right && point.get(1) >= bottom && point.get(1) <= top;
        }

        Result cellAt(Point3D point) throws jxthrowable {
            if (item.GetSegmentCount() != 1 || Math.abs(info.GetRotation() % 360.0) > 0.01) return null;
            Point3D origin = info.GetOrigin();
            if (origin == null || Math.abs(origin.get(0) - left) > 0.5 || Math.abs(origin.get(1) - top) > 0.5) return null;
            int row = indexAt((top - point.get(1)) / (top - bottom), true);
            int column = indexAt((point.get(0) - left) / (right - left), false);
            return row > 0 && column > 0 ? new Result(pick, item, row, column) : null;
        }

        private int indexAt(double fraction, boolean rows) throws jxthrowable {
            int count = rows ? item.GetRowCount() : item.GetColumnCount();
            double[] edges = new double[count + 1];
            for (int i = 1; i <= count; i++) {
                double size = rows ? item.GetRowSize(segment, i) : item.GetColumnSize(segment, i);
                if (!(size > 0) || Double.isInfinite(size)) return 0;
                edges[i] = edges[i - 1] + size;
            }
            double location = fraction * edges[count];
            for (int i = 1; i <= count; i++) {
                if (location < edges[i]) return i;
            }
            return count;
        }
    }

    static Result fromPreview(Model2D drawing, boolean cell, Pick preferred) throws jxthrowable {
        List<Table> drawingTables;
        try {
            drawingTables = tables(drawing);
        } catch (jxthrowable unavailable) {
            throw new IllegalStateException("Creo could not list the drawing's tables. Activate the drawing and reopen Settings.", unavailable);
        }
        String drawingId = drawingKey(drawing);
        Pick current = preferred != null && (preferred.drawing.equalsIgnoreCase(drawingId)
                || preferred.drawing.equalsIgnoreCase(NexusJLink.logicalCreoFileName(drawing.GetFileName()))) ? preferred : null;
        if (cell && current != null) {
            for (Table table : drawingTables) {
                try {
                    if (table.GetId() == current.id && onSheet(table, current.sheet)) {
                        return chooseCell(current, table, 0, 0);
                    }
                } catch (jxthrowable unavailable) {
                    System.out.println("Nexus could not read a table for the cell grid: " + unavailable);
                }
            }
        }
        List<Pick> chosen = chooseTables(drawing, drawingTables, false, current);
        if (chosen.isEmpty()) return null;
        Pick pick = chosen.get(0);
        for (Table table : drawingTables) {
            int id;
            try {
                id = table.GetId();
            } catch (jxthrowable unavailable) {
                continue;
            }
            if (pick.id == id) {
                return cell ? chooseCell(pick, table, 0, 0) : new Result(pick, table, 0, 0);
            }
        }
        return null;
    }

    private static int[] tableSize(Table table) throws jxthrowable {
        try {
            return new int[] {table.GetRowCount(), table.GetColumnCount()};
        } catch (jxthrowable unavailable) {
            if (table.GetSegmentCount() != 1) throw unavailable;
            TableInfo info = table.GetInfo(0);
            if (info == null) throw unavailable;
            return new int[] {info.GetNumberOfRows(), info.GetNumberOfColumns()};
        }
    }

    private static Result chooseCell(Pick pick, Table table, int pickedRow, int pickedColumn) throws jxthrowable {
        int[] size = tableSize(table);
        int rowCount = size[0], columnCount = size[1];
        if (rowCount < 1 || columnCount < 1) {
            throw new IllegalArgumentException("Creo did not report any rows or columns for the selected table.");
        }
        String[] headers = new String[columnCount + 1];
        headers[0] = "Row";
        for (int column = 1; column <= columnCount; column++) headers[column] = "C" + column;
        DefaultTableModel model = new DefaultTableModel(headers, 0) {
            private static final long serialVersionUID = 1L;
            public boolean isCellEditable(int row, int column) { return false; }
        };
        JTable grid = new JTable(model);
        grid.setCellSelectionEnabled(true);
        grid.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        grid.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        grid.getTableHeader().setReorderingAllowed(false);
        grid.getColumnModel().getColumn(0).setPreferredWidth(52);
        for (int column = 1; column <= columnCount; column++) grid.getColumnModel().getColumn(column).setPreferredWidth(145);
        JScrollPane scroll = new JScrollPane(grid);
        scroll.setPreferredSize(new Dimension(600, 260));
        JLabel instruction = new JLabel("Choose the cell to check. For merged cells, use the top-left cell.");
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.add(instruction, BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        int firstRow = pickedRow > 0 ? (pickedRow - 1) / PREVIEW_ROWS * PREVIEW_ROWS + 1 : 1;
        String use = "Use Cell", previous = "Previous Rows", next = "Next Rows";
        while (true) {
            model.setRowCount(0);
            int lastRow = Math.min(firstRow + PREVIEW_ROWS - 1, rowCount);
            for (int row = firstRow; row <= lastRow; row++) {
                Object[] cells = new Object[columnCount + 1];
                cells[0] = Integer.valueOf(row);
                for (int column = 1; column <= columnCount; column++) cells[column] = cellText(table, row, column);
                model.addRow(cells);
            }
            if (pickedRow >= firstRow && pickedRow <= lastRow && pickedColumn > 0 && pickedColumn <= columnCount) {
                grid.changeSelection(pickedRow - firstRow, pickedColumn, false, false);
            }
            List<String> actions = new ArrayList<String>();
            actions.add(use);
            if (firstRow > 1) actions.add(previous);
            if (lastRow < rowCount) actions.add(next);
            actions.add("Cancel");
            JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
                actions.toArray(), use);
            Object action = NexusDialogs.show(pane, "Choose Cell - " + pick.toString());
            if (previous.equals(action)) firstRow -= PREVIEW_ROWS;
            else if (next.equals(action)) firstRow += PREVIEW_ROWS;
            else if (use.equals(action)) {
                int row = grid.getSelectedRow(), column = grid.getSelectedColumn();
                if (row >= 0 && column > 0) return new Result(pick, table, firstRow + row, column);
                instruction.setText("Select a cell in a numbered column.");
            } else return null;
        }
    }

    private static String cellText(Table table, int row, int column) {
        try {
            TableCell cell = pfcTable.TableCell_Create(row, column);
            stringseq text = table.GetText(cell, ParamMode.DWGTABLE_NORMAL);
            StringBuilder result = new StringBuilder();
            for (int index = 0; text != null && index < text.getarraysize(); index++) {
                String line = text.get(index);
                if (line != null && !line.isEmpty()) {
                    if (result.length() > 0) result.append(' ');
                    result.append(line);
                }
            }
            return result.toString().trim();
        } catch (jxthrowable empty) {
            return "";
        }
    }

    static List<Pick> fromList(Model2D drawing) throws jxthrowable {
        return chooseTables(drawing, tables(drawing), true, null);
    }

    private static List<Pick> chooseTables(Model2D drawing, List<Table> drawingTables, boolean multiple, Pick preferred)
            throws jxthrowable {
        List<Pick> entries = new ArrayList<Pick>();
        String name = drawingKey(drawing);
        for (Table table : drawingTables) {
            try {
                int id = table.GetId();
                int count = table.GetSegmentCount();
                String description = describe(table);
                for (int segment = 0; segment < count; segment++) {
                    try {
                        entries.add(new Pick(name, id, table.GetSegmentSheet(segment), description));
                    } catch (jxthrowable unavailable) {
                        System.out.println("Nexus could not read the sheet for drawing table " + id + ": " + unavailable);
                    }
                }
            } catch (jxthrowable unavailable) {
                System.out.println("Nexus could not list a drawing table: " + unavailable);
            }
        }
        if (entries.isEmpty()) throw new IllegalArgumentException("Creo did not provide any selectable tables for this drawing.");
        JList<Pick> list = new JList<Pick>(entries.toArray(new Pick[entries.size()]));
        if (!multiple) list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        int active = 0;
        try {
            active = drawing.GetCurrentSheetNumber();
        } catch (jxthrowable unavailable) {
            // The list can still present tables from all sheets.
        }
        int selectedIndex = 0;
        for (int index = 0; index < entries.size(); index++) {
            Pick entry = entries.get(index);
            if (preferred != null && entry.id == preferred.id && entry.sheet == preferred.sheet) {
                selectedIndex = index;
                break;
            }
            if (entry.sheet == active && entries.get(selectedIndex).sheet != active) selectedIndex = index;
        }
        list.setSelectedIndex(selectedIndex);
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.add(new JLabel(multiple ? "Select the tables to add. Use Ctrl or Shift to select several."
            : "Select a drawing table."), BorderLayout.NORTH);
        JScrollPane scroll = new JScrollPane(list);
        scroll.setPreferredSize(new Dimension(480, 220));
        panel.add(scroll, BorderLayout.CENTER);
        String accept = multiple ? "Add Selected Tables" : "Use Table";
        JOptionPane pane = new JOptionPane(panel, JOptionPane.PLAIN_MESSAGE, 0, null,
            new Object[] {accept, "Cancel"}, accept);
        return accept.equals(NexusDialogs.show(pane, "Drawing Tables"))
            ? list.getSelectedValuesList() : Collections.<Pick>emptyList();
    }

    private static String describe(Table table) {
        try {
            return " (" + table.GetRowCount() + " x " + table.GetColumnCount() + ")" + preview(table);
        } catch (jxthrowable unavailable) {
            return "";
        }
    }

    private static String preview(Table table) throws jxthrowable {
        int rows = Math.min(table.GetRowCount(), 3);
        int columns = Math.min(table.GetColumnCount(), 3);
        for (int row = 1; row <= rows; row++) {
            for (int column = 1; column <= columns; column++) {
                try {
                    stringseq text = table.GetText(pfcTable.TableCell_Create(row, column), ParamMode.DWGTABLE_NORMAL);
                    if (text != null && text.getarraysize() > 0) {
                        String first = text.get(0);
                        if (first != null && !first.trim().isEmpty()) {
                            first = first.trim();
                            return " - " + (first.length() > 48 ? first.substring(0, 48) + "..." : first);
                        }
                    }
                } catch (jxthrowable unreadable) {
                    // Preview text is optional for empty or merged cells.
                }
            }
        }
        return "";
    }
}
