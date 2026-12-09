import java.awt.GridLayout;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import javax.swing.JDialog;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcCommand.DefaultUICommandActionListener;
import com.ptc.pfc.pfcCommand.UICommand;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailSymbolDefItem;
import com.ptc.pfc.pfcDetail.DetailSymbolInstInstructions;
import com.ptc.pfc.pfcDetail.DetailSymbolInstItem;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDetail.DetailVariantText;
import com.ptc.pfc.pfcDetail.DetailVariantTexts;
import com.ptc.pfc.pfcDetail.pfcDetail;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcGlobal.pfcGlobal;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.ModelType;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;
import com.ptc.pfc.pfcWindow.Window;

/** Renumbers existing drawing symbols from a single Creo command. */
public final class BalloonRenumber {
    private static final String TITLE = "Renumber Balloons";
    private static final Pattern N_LABEL = Pattern.compile("[Nn][0-9]{3}");
    private static final Pattern ORIGINAL_LABEL = Pattern.compile("[0-9]{1,3}");
    private static final Pattern FOUR_DIGIT_LABEL = Pattern.compile("[0-9]{4}");
    private static String lastSymbol = "";
    private static String lastTextVariable = "number";

    private BalloonRenumber() { }

    public static void start() throws jxthrowable {
        final Session session = pfcGlobal.GetProESession();
        String messages = "balloon_renumber.txt";
        // Register the parent menu before designating its command in Creo 3.
        session.UIAddMenu("BalloonRenumberMenu", "Applications", messages, null);
        UICommand command = session.UICreateCommand("BalloonRenumber.Renumber", new DefaultUICommandActionListener() {
            @Override public void OnCommand() {
                try {
                    renumber(session);
                } catch (Exception error) {
                    error.printStackTrace();
                    message(error.getMessage() == null ? error.toString() : error.getMessage(), JOptionPane.ERROR_MESSAGE);
                }
            }
        });
        command.Designate(messages, "BalloonRenumberCommand", "BalloonRenumberHelp", "BalloonRenumberHelp");
        session.UIAddButton(command, "BalloonRenumberMenu", null, "BalloonRenumberCommand", "BalloonRenumberHelp", messages);
        System.out.println("Balloon Renumber J-Link command registered.");
    }

    public static void stop() { }

    private static void renumber(Session session) throws Exception {
        Model current = session.GetCurrentModel();
        if (!(current instanceof Model2D) || current.GetType() != ModelType.MDL_DRAWING) {
            message("Open a Creo drawing first.", JOptionPane.WARNING_MESSAGE);
            return;
        }
        Model2D drawing = (Model2D) current;
        int sheetCount = drawing.GetNumberOfSheets();
        JTextField symbol = new JTextField(lastSymbol, 26);
        JTextField textVariable = new JTextField(lastTextVariable);
        JTextField page = new JTextField("1", 5);
        JPanel settings = new JPanel(new GridLayout(0, 2, 8, 6));
        settings.add(new JLabel("Balloon symbol filename"));
        settings.add(symbol);
        settings.add(new JLabel("Text variable name"));
        settings.add(textVariable);
        settings.add(new JLabel("Page number for first sheet"));
        settings.add(page);
        JOptionPane options = new JOptionPane(settings, JOptionPane.PLAIN_MESSAGE,
            JOptionPane.DEFAULT_OPTION, null, new Object[] {"Renumber", "Cancel"}, "Renumber");
        while (true) {
            options.setValue(JOptionPane.UNINITIALIZED_VALUE);
            show(options);
            if (!"Renumber".equals(options.getValue())) return;
            String variableName = textVariable.getText().trim();
            if (variableName.isEmpty()) {
                message("Enter the balloon text variable name.", JOptionPane.WARNING_MESSAGE);
                continue;
            }
            if (!symbolName(symbol.getText()).isEmpty() && page.getText().trim().matches("[0-9]{1,2}")) {
                int firstPage = Integer.parseInt(page.getText().trim());
                if (firstPage > 0 && firstPage + sheetCount - 1 <= 99) {
                    lastSymbol = symbol.getText().trim();
                    lastTextVariable = variableName;
                    applyPlan(session, drawing, buildPlan(drawing, symbolName(lastSymbol), variableName, firstPage, sheetCount));
                    return;
                }
            }
            message("Enter a balloon symbol filename and a first page number that keeps all sheets within pages 01 to 99.",
                JOptionPane.WARNING_MESSAGE);
        }
    }

    private static Plan buildPlan(Model2D drawing, String symbol, String variableName, int firstPage, int sheetCount)
            throws jxthrowable {
        Plan plan = new Plan(variableName);
        for (int sheet = 1; sheet <= sheetCount; sheet++) {
            DetailItems items;
            try {
                items = drawing.ListDetailItems(DetailType.DETAIL_SYM_INSTANCE, Integer.valueOf(sheet));
            } catch (XToolkitNotFound emptySheet) {
                continue;
            }
            List<Balloon> regular = new ArrayList<Balloon>();
            Set<String> reserved = new HashSet<String>();
            for (int index = 0; items != null && index < items.getarraysize(); index++) {
                DetailItem item = items.get(index);
                if (!(item instanceof DetailSymbolInstItem)) continue;
                DetailSymbolInstItem instance = (DetailSymbolInstItem) item;
                DetailSymbolInstInstructions instructions = instance.GetInstructions(true);
                DetailSymbolDefItem definition = instructions.GetSymbolDef();
                if (definition == null || !symbol.equals(symbolName(definition.GetInstructions().GetName()))) continue;
                plan.matched++;
                DetailVariantTexts texts = instructions.GetTextValues();
                int slot = textSlot(texts, variableName);
                String value = slot < 0 ? null : texts.get(slot).GetValue();
                String label = value == null ? "" : value.trim();
                if (N_LABEL.matcher(label).matches()) {
                    String next = "0" + label.substring(1);
                    plan.changes.add(new Change(new Balloon(instance, sheet, slot, value, 0), next));
                    reserved.add(next);
                } else if (ORIGINAL_LABEL.matcher(label).matches()) {
                    regular.add(new Balloon(instance, sheet, slot, value, Integer.parseInt(label)));
                } else if (FOUR_DIGIT_LABEL.matcher(label).matches()) {
                    // A four-digit label can be either a page number or the result of an N conversion.
                    reserved.add(label);
                } else {
                    plan.skipped++;
                }
            }
            Collections.sort(regular, new Comparator<Balloon>() {
                @Override public int compare(Balloon first, Balloon second) {
                    int byNumber = Integer.compare(first.order, second.order);
                    return byNumber == 0 ? Integer.compare(first.id, second.id) : byNumber;
                }
            });
            int page = firstPage + sheet - 1;
            int sequence = 1;
            for (Balloon balloon : regular) {
                String next;
                do {
                    if (sequence > 99) {
                        throw new IllegalArgumentException("Sheet " + sheet + " has run out of two-digit balloon numbers.");
                    }
                    next = String.format(Locale.ROOT, "%02d%02d", page, sequence++);
                } while (reserved.contains(next));
                plan.changes.add(new Change(balloon, next));
            }
        }
        return plan;
    }

    private static void applyPlan(Session session, Model2D drawing, Plan plan) throws Exception {
        if (plan.matched == 0) {
            message("No existing balloons match the entered symbol filename.", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        int startingSheet = drawing.GetCurrentSheetNumber();
        int sheetCount = drawing.GetNumberOfSheets();
        List<Backup> backups = new ArrayList<Backup>();
        List<Integer> regenerationFailures = Collections.emptyList();
        Change current = null;
        try {
            for (Change change : plan.changes) {
                current = change;
                Balloon balloon = change.balloon;
                activateSheet(drawing, balloon.sheet);
                DetailSymbolInstInstructions original = balloon.item.GetInstructions(true);
                DetailVariantTexts texts = original.GetTextValues();
                if (textSlot(texts, plan.variableName) != balloon.slot || !balloon.value.equals(texts.get(balloon.slot).GetValue())) {
                    throw new IllegalStateException("The balloon text changed after it was read.");
                }
                DetailVariantTexts updatedTexts = DetailVariantTexts.create();
                for (int index = 0; index < texts.getarraysize(); index++) {
                    DetailVariantText text = texts.get(index);
                    updatedTexts.append(index == balloon.slot ? pfcDetail.DetailVariantText_Create(text.GetPrompt(), change.next) : text);
                }
                DetailSymbolInstInstructions updated = balloon.item.GetInstructions(true);
                updated.SetTextValues(updatedTexts);
                backups.add(new Backup(balloon, original));
                balloon.item.Modify(updated);
                DetailVariantTexts result = balloon.item.GetInstructions(true).GetTextValues();
                int slot = textSlot(result, plan.variableName);
                if (slot < 0 || !change.next.equals(result.get(slot).GetValue())) {
                    throw new IllegalStateException("Creo did not keep the new balloon number.");
                }
            }
            if (!backups.isEmpty()) regenerationFailures = regenerateDrawing(drawing, sheetCount);
        } catch (Exception error) {
            int failed = restoreBackups(drawing, backups, plan.variableName, error);
            String location = "sheet " + current.balloon.sheet + ", symbol " + current.balloon.id;
            String result = failed == 0 ? "Any attempted edits were restored."
                : "Creo could not restore " + failed + " edit(s). Review the drawing before saving.";
            throw new IllegalStateException("Could not renumber " + location + ". " + result, error);
        } finally {
            try {
                activateSheet(drawing, startingSheet);
                Window window = session.GetCurrentWindow();
                if (window != null && !backups.isEmpty()) window.Repaint();
            } catch (jxthrowable refreshError) {
                refreshError.printStackTrace();
                message("Creo could not restore or redraw the original sheet.", JOptionPane.WARNING_MESSAGE);
            }
        }
        String summary = "Renumbered " + plan.changes.size() + " of " + plan.matched + " matching balloon(s).";
        if (plan.skipped > 0) {
            summary += "\nSkipped " + plan.skipped + " with missing or unsupported text for \"" + plan.variableName + "\".";
        }
        if (!regenerationFailures.isEmpty()) {
            summary += "\nCreo could not regenerate these drawing sheets: " + regenerationFailures + ".";
        }
        if (!plan.changes.isEmpty()) summary += "\nReview the drawing and use Save when ready.";
        message(summary, regenerationFailures.isEmpty() ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE);
    }

    private static List<Integer> regenerateDrawing(Model2D drawing, int sheetCount) {
        List<Integer> failedSheets = new ArrayList<Integer>();
        for (int sheet = 1; sheet <= sheetCount; sheet++) {
            try {
                activateSheet(drawing, sheet);
                drawing.RegenerateSheet(sheet);
            } catch (jxthrowable error) {
                error.printStackTrace();
                failedSheets.add(Integer.valueOf(sheet));
            }
        }
        return failedSheets;
    }

    private static int restoreBackups(Model2D drawing, List<Backup> backups, String variableName, Exception error) {
        int failed = 0;
        for (int index = backups.size() - 1; index >= 0; index--) {
            Backup backup = backups.get(index);
            try {
                activateSheet(drawing, backup.balloon.sheet);
                backup.balloon.item.Modify(backup.instructions);
                DetailVariantTexts result = backup.balloon.item.GetInstructions(true).GetTextValues();
                int slot = textSlot(result, variableName);
                if (slot < 0 || !backup.balloon.value.equals(result.get(slot).GetValue())) {
                    throw new IllegalStateException("Creo did not restore balloon " + backup.balloon.id + ".");
                }
            } catch (Exception restoreError) {
                error.addSuppressed(restoreError);
                failed++;
            }
        }
        return failed;
    }

    private static void activateSheet(Model2D drawing, int sheet) throws jxthrowable {
        if (drawing.GetCurrentSheetNumber() != sheet) drawing.SetCurrentSheetNumber(sheet);
    }

    private static int textSlot(DetailVariantTexts values, String variableName) throws jxthrowable {
        for (int index = 0; values != null && index < values.getarraysize(); index++) {
            if (variableName.equalsIgnoreCase(values.get(index).GetPrompt())) return index;
        }
        return -1;
    }

    private static String symbolName(String entered) {
        if (entered == null) return "";
        String text = entered.trim().replace('\\', '/');
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) {
            text = text.substring(1, text.length() - 1).trim();
        }
        return text.substring(text.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT).replaceFirst("\\.sym(?:\\.[0-9]+)?$", "");
    }

    private static void message(String value, int type) {
        show(new JOptionPane(value, type, JOptionPane.DEFAULT_OPTION));
    }

    private static void show(final JOptionPane pane) {
        Runnable display = new Runnable() {
            @Override public void run() { showOnEventThread(pane); }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            display.run();
            return;
        }
        try {
            SwingUtilities.invokeAndWait(display);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("The balloon dialog was interrupted.", error);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Could not open the balloon dialog.", error.getCause());
        }
    }

    private static void showOnEventThread(JOptionPane pane) {
        JDialog dialog = pane.createDialog(null, TITLE);
        try {
            dialog.setAlwaysOnTop(true);
            dialog.setAutoRequestFocus(true);
            dialog.setVisible(true);
        } finally {
            dialog.dispose();
        }
    }

    private static final class Plan {
        final String variableName;
        final List<Change> changes = new ArrayList<Change>();
        int matched;
        int skipped;

        Plan(String variableName) { this.variableName = variableName; }
    }

    private static final class Balloon {
        final DetailSymbolInstItem item;
        final int id;
        final int sheet;
        final int slot;
        final String value;
        final int order;

        Balloon(DetailSymbolInstItem item, int sheet, int slot, String value, int order) throws jxthrowable {
            this.item = item;
            this.id = item.GetId();
            this.sheet = sheet;
            this.slot = slot;
            this.value = value;
            this.order = order;
        }
    }

    private static final class Change {
        final Balloon balloon;
        final String next;

        Change(Balloon balloon, String next) {
            this.balloon = balloon;
            this.next = next;
        }
    }

    private static final class Backup {
        final Balloon balloon;
        final DetailSymbolInstInstructions instructions;

        Backup(Balloon balloon, DetailSymbolInstInstructions instructions) {
            this.balloon = balloon;
            this.instructions = instructions;
        }
    }
}
