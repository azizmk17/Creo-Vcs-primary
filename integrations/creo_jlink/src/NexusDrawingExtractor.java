import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.ptc.cipjava.jxthrowable;
import com.ptc.cipjava.stringseq;
import com.ptc.pfc.pfcBase.Point3D;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailSymbolInstItem;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDimension.DimensionType;
import com.ptc.pfc.pfcDimension2D.Dimension2D;
import com.ptc.pfc.pfcDimension2D.Dimension2Ds;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.Models;
import com.ptc.pfc.pfcModelItem.ModelItem;
import com.ptc.pfc.pfcModelItem.ModelItems;
import com.ptc.pfc.pfcModelItem.ModelItemType;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSelect.Selection;
import com.ptc.pfc.pfcView2D.View2D;
import com.ptc.pfc.pfcView2D.View2Ds;

/** Read-only Phase 1 extraction using Creo 3.0 M020 J-Link interfaces. */
public final class NexusDrawingExtractor {
    private static final Pattern TEXT_SPAN = Pattern.compile("\\{[0-9]+:|[{}]");
    private NexusDrawingExtractor() { }

    public static final class Characteristic {
        public int sheetNumber;
        public int itemId;
        public String itemType;
        public String characteristicType;
        public String dimensionText;
        public double x;
        public double y;
        public double z;
        public String viewName;
        public String ownerName;
        public String stableKey;
        public boolean referenceDimension;
        public boolean coordinateFrameVerified;
        String dimensionKey;
        String symbolicText;
        String balloonNumbers = "";
        String balloonStatus;
        boolean balloonWarning;
        final List<Balloon> relatedBalloons = new ArrayList<Balloon>();
    }

    public static final class Report {
        public String drawingName;
        public int sheetCount;
        public int viewCount;
        public int unreadableViews;
        public int unclassifiedDetailEntities;
        public final List<Characteristic> characteristics = new ArrayList<Characteristic>();
        public final List<String> warnings = new ArrayList<String>();
        final List<Balloon> balloons = new ArrayList<Balloon>();
        final Set<Integer> incompleteBalloonSheets = new LinkedHashSet<Integer>();
        final Set<Integer> incompleteLinks = new LinkedHashSet<Integer>();
    }

    static final class Balloon {
        final int sheet, id;
        final String label;
        final Integer number;
        String referenceKey, referenceView;

        Balloon(int sheet, int id, String label) {
            this.sheet = sheet;
            this.id = id;
            this.label = label;
            number = parseNumber(label);
        }
    }

    public static Report extract(Model2D drawing, NexusDrawingCheckSettings settings) throws jxthrowable {
        if (drawing == null) throw new IllegalArgumentException("drawing is required");
        Report report = new Report();
        report.drawingName = drawing.GetFileName();
        report.sheetCount = drawing.GetNumberOfSheets();
        scanBalloons(drawing, report);
        try {
            View2Ds views = drawing.List2DViews();
            if (views != null) {
                report.viewCount = views.getarraysize();
                for (int i = 0; i < views.getarraysize(); i++) {
                    if (views.get(i) == null) report.unreadableViews++;
                }
            }
        } catch (XToolkitNotFound none) {
            // A drawing can contain draft items without model views.
        } catch (jxthrowable error) {
            report.warnings.add("Could not list drawing views: " + error.toString());
        }
        if (report.sheetCount < 1) report.warnings.add("Creo reported no drawing sheets.");
        try {
            DetailItems entities = drawing.ListDetailItems(DetailType.DETAIL_ENTITY, null);
            report.unclassifiedDetailEntities = entities == null ? 0 : entities.getarraysize();
        } catch (XToolkitNotFound none) {
            // No drawing detail entities.
        } catch (jxthrowable error) {
            report.warnings.add("Could not enumerate drawing detail entities: " + error.toString());
        }

        Map<String, Characteristic> found = new LinkedHashMap<String, Characteristic>();
        collect(drawing, drawing, report.drawingName, ModelItemType.ITEM_DIMENSION, found, report);
        collect(drawing, drawing, report.drawingName, ModelItemType.ITEM_REF_DIMENSION, found, report);
        try {
            Models models = drawing.ListModels();
            for (int i = 0; models != null && i < models.getarraysize(); i++) {
                Model owner = models.get(i);
                if (owner == null || owner instanceof Model2D) continue;
                String ownerName = owner.GetFileName();
                collect(drawing, owner, ownerName, ModelItemType.ITEM_DIMENSION, found, report);
                collect(drawing, owner, ownerName, ModelItemType.ITEM_REF_DIMENSION, found, report);
            }
        } catch (XToolkitNotFound none) {
            // A drawing can contain draft dimensions only.
        } catch (jxthrowable error) {
            report.warnings.add("Could not read drawing models: " + error.toString());
        }
        report.characteristics.addAll(found.values());
        checkCoverage(report, settings);
        return report;
    }

    private static void scanBalloons(Model2D drawing, Report report) {
        for (int sheet = 1; sheet <= report.sheetCount; sheet++) {
            try {
                DetailItems items = drawing.ListDetailItems(DetailType.DETAIL_SYM_INSTANCE, Integer.valueOf(sheet));
                for (int index = 0; items != null && index < items.getarraysize(); index++) {
                    try {
                        DetailItem item = items.get(index);
                        if (item instanceof DetailSymbolInstItem) {
                            DetailSymbolInstItem symbol = (DetailSymbolInstItem) item;
                            String label = NexusBalloonEdits.balloonNumber(symbol);
                            if (label != null) {
                                Balloon balloon = new Balloon(sheet, item.GetId(), label);
                                report.balloons.add(balloon);
                                try {
                                    readBalloonReference(symbol, balloon);
                                } catch (jxthrowable error) {
                                    report.incompleteLinks.add(Integer.valueOf(sheet));
                                    report.warnings.add("Could not read the attachment of balloon "
                                        + label + " on sheet " + sheet + ": " + error.toString());
                                }
                            }
                        }
                    } catch (jxthrowable error) {
                        report.incompleteBalloonSheets.add(Integer.valueOf(sheet));
                        report.warnings.add("Could not read a symbol on sheet " + sheet + ": " + error.toString());
                    }
                }
            } catch (XToolkitNotFound none) {
                // This sheet has no symbol instances.
            } catch (jxthrowable error) {
                report.incompleteBalloonSheets.add(Integer.valueOf(sheet));
                report.warnings.add("Could not list symbols on sheet " + sheet + ": " + error.toString());
            }
        }
    }

    private static void readBalloonReference(DetailSymbolInstItem symbol, Balloon balloon) throws jxthrowable {
        Selection selection = NexusBalloonEdits.balloonReference(symbol);
        if (selection == null) return;
        ModelItem item = selection.GetSelItem();
        if (item == null) return;
        ModelItemType type = item.GetType();
        if (type != ModelItemType.ITEM_DIMENSION && type != ModelItemType.ITEM_REF_DIMENSION) return;
        Model owner = item.GetDBParent() instanceof Model ? (Model) item.GetDBParent() : selection.GetSelModel();
        if (owner == null) return;
        balloon.referenceKey = dimensionKey(owner.GetFileName(), type, item.GetId());
        try {
            View2D view = selection.GetSelView2D();
            if (view != null) balloon.referenceView = view.GetName();
        } catch (XToolkitNotFound noView) {
            // Drafted dimensions may have no model view.
        }
    }

    private static String dimensionKey(String owner, ModelItemType type, int id) {
        return NexusJLink.logicalCreoFileName(owner).toLowerCase(java.util.Locale.ROOT) + "|" + type.getValue() + "|" + id;
    }

    private static Integer parseNumber(String label) {
        if (!label.matches("[0-9]+")) return null;
        try {
            return Integer.valueOf(label);
        } catch (NumberFormatException tooLarge) {
            return null;
        }
    }

    private static void checkCoverage(Report report, NexusDrawingCheckSettings settings) {
        Map<String, Integer> counts = new LinkedHashMap<String, Integer>();
        for (Balloon balloon : report.balloons) {
            String numberKey = balloon.sheet + "|" + balloon.number;
            Integer count = counts.get(numberKey);
            if (balloon.number != null) counts.put(numberKey, count == null ? 1 : count.intValue() + 1);
            if (balloon.referenceKey == null) continue;
            Characteristic match = null;
            for (Characteristic dimension : report.characteristics) {
                if (!balloon.referenceKey.equals(dimension.dimensionKey)
                        || (dimension.sheetNumber != 0 && balloon.sheet != dimension.sheetNumber)
                        || (balloon.referenceView != null && !balloon.referenceView.isEmpty()
                            && !balloon.referenceView.equalsIgnoreCase(dimension.viewName))) continue;
                if (match != null) {
                    report.incompleteLinks.add(Integer.valueOf(balloon.sheet));
                    match = null;
                    break;
                }
                match = dimension;
            }
            if (match != null) {
                match.relatedBalloons.add(balloon);
            } else {
                report.warnings.add("Could not resolve the dimension linked to balloon "
                    + balloon.label + " on sheet " + balloon.sheet + ".");
            }
        }
        for (Characteristic dimension : report.characteristics) {
            dimension.referenceDimension = settings.isReference(dimension.referenceDimension, dimension.symbolicText)
                || settings.isReference(false, dimension.dimensionText);
            if (dimension.relatedBalloons.isEmpty()) {
                boolean optional = dimension.referenceDimension && !settings.enabled("referenceBalloons", false);
                boolean incomplete = dimension.sheetNumber == 0
                    ? !report.incompleteBalloonSheets.isEmpty() || !report.incompleteLinks.isEmpty()
                    : report.incompleteBalloonSheets.contains(Integer.valueOf(dimension.sheetNumber))
                        || report.incompleteLinks.contains(Integer.valueOf(dimension.sheetNumber));
                dimension.balloonWarning = !optional;
                dimension.balloonStatus = optional ? "Reference - balloon optional"
                    : incomplete ? "Balloon link could not be verified" : "Missing balloon";
                continue;
            }
            List<String> issues = new ArrayList<String>();
            if (dimension.relatedBalloons.size() > 1) issues.add("Multiple balloons");
            boolean invalid = false, duplicate = false;
            StringBuilder labels = new StringBuilder();
            for (Balloon balloon : dimension.relatedBalloons) {
                if (labels.length() > 0) labels.append(", ");
                labels.append(balloon.label.isEmpty() ? "(blank)" : balloon.label);
                if (balloon.number == null) invalid = true;
                else if (counts.get(balloon.sheet + "|" + balloon.number).intValue() > 1) duplicate = true;
            }
            if (invalid) issues.add("Invalid label");
            if (duplicate) issues.add("Duplicate number on sheet");
            dimension.balloonNumbers = labels.toString();
            dimension.balloonWarning = !issues.isEmpty();
            dimension.balloonStatus = issues.isEmpty() ? "Linked" : join(issues);
        }
    }

    private static String join(List<String> values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            if (result.length() > 0) result.append(" / ");
            result.append(value);
        }
        return result.toString();
    }

    private static void collect(Model2D drawing, Model owner, String ownerName, ModelItemType itemType,
            Map<String, Characteristic> found, Report report) {
        boolean reference = itemType == ModelItemType.ITEM_REF_DIMENSION;
        try {
            if (owner == drawing) {
                ModelItems items = drawing.ListItems(itemType);
                for (int i = 0; items != null && i < items.getarraysize(); i++) {
                    ModelItem item = items.get(i);
                    if (item instanceof Dimension2D) collectDimension((Dimension2D) item, ownerName, reference, found, report);
                }
            } else {
                Dimension2Ds dimensions = drawing.ListShownDimensions(owner, itemType);
                for (int i = 0; dimensions != null && i < dimensions.getarraysize(); i++) {
                    collectDimension(dimensions.get(i), ownerName, reference, found, report);
                }
            }
        } catch (XToolkitNotFound none) {
            // No dimensions of this type.
        } catch (jxthrowable error) {
            report.warnings.add("Could not list " + (reference ? "reference dimensions" : "dimensions")
                + " for " + ownerName + ": " + error.toString());
        }
    }

    private static void collectDimension(Dimension2D dimension, String ownerName, boolean reference,
            Map<String, Characteristic> found, Report report) {
        try {
            if (dimension == null || !dimension.GetIsDisplayed()) return;
            View2D view;
            try {
                view = dimension.GetView();
            } catch (XToolkitNotFound none) {
                view = null;
            }
            Point3D location = dimension.GetLocation();
            int id = dimension.GetId();
            String typeName = reference ? "REFERENCE_DIMENSION" : "DIMENSION";
            Characteristic item = new Characteristic();
            item.sheetNumber = view == null ? 0 : view.GetSheetNumber();
            item.viewName = view == null || view.GetName() == null ? "" : view.GetName();
            String key = ownerName.toLowerCase(java.util.Locale.ROOT) + "|" + typeName + "|" + id
                + "|" + item.sheetNumber + "|" + item.viewName;
            if (found.containsKey(key)) return;
            item.itemId = id;
            item.itemType = typeName;
            item.characteristicType = classify(dimension.GetDimType());
            item.symbolicText = dimensionPatternText(dimension);
            item.dimensionText = readableDimensionText(dimension, item.symbolicText);
            item.x = location == null ? Double.NaN : location.get(0);
            item.y = location == null ? Double.NaN : location.get(1);
            item.z = location == null ? Double.NaN : location.get(2);
            item.ownerName = ownerName;
            item.stableKey = key;
            item.dimensionKey = dimensionKey(ownerName, dimension.GetType(), id);
            item.referenceDimension = dimension.GetIsReference() || reference;
            item.coordinateFrameVerified = false;
            found.put(key, item);
        } catch (jxthrowable error) {
            report.warnings.add("Could not read a dimension for " + ownerName + ": " + error.toString());
        }
    }

    private static String classify(DimensionType type) {
        if (type == null) return "UNKNOWN_DIMENSION";
        int value = type.getValue();
        if (value == DimensionType._DIM_LINEAR) return "LINEAR";
        if (value == DimensionType._DIM_RADIAL) return "RADIUS";
        if (value == DimensionType._DIM_DIAMETER) return "DIAMETER";
        if (value == DimensionType._DIM_ANGULAR) return "ANGULAR";
        return "UNKNOWN_DIMENSION_" + value;
    }

    static String dimensionPatternText(Dimension2D dimension) throws jxthrowable {
        stringseq lines = dimension.GetTexts();
        StringBuilder text = new StringBuilder();
        for (int i = 0; lines != null && i < lines.getarraysize(); i++) {
            if (i > 0) text.append('\n');
            String line = lines.get(i);
            if (line != null) text.append(line);
        }
        return stripTextSpans(text.toString());
    }

    private static String stripTextSpans(String text) {
        // Creo wraps formatted text runs in numbered braces, including nested runs.
        Matcher markers = TEXT_SPAN.matcher(text);
        Deque<Boolean> groups = new ArrayDeque<Boolean>();
        StringBuilder result = new StringBuilder(text.length());
        int cursor = 0;
        while (markers.find()) {
            result.append(text, cursor, markers.start());
            String marker = markers.group();
            if ("}".equals(marker)) {
                if (groups.isEmpty() || !groups.pop().booleanValue()) result.append('}');
            } else {
                boolean style = marker.length() > 1;
                groups.push(Boolean.valueOf(style));
                if (!style) result.append('{');
            }
            cursor = markers.end();
        }
        return result.append(text, cursor, text.length()).toString();
    }

    static String readableDimensionText(Dimension2D dimension, String symbolic) {
        String result = symbolic;
        try {
            if (result.contains("@D")) {
                double value = dimension.GetDimValue();
                if (!Double.isNaN(value) && !Double.isInfinite(value)) {
                    result = result.replace("@D", BigDecimal.valueOf(value).stripTrailingZeros().toPlainString());
                }
            }
            if (result.contains("@S")) {
                String symbol = dimension.GetSymbol();
                if (symbol != null && !symbol.isEmpty()) result = result.replace("@S", symbol);
            }
        } catch (jxthrowable unavailable) {
            // The normalized token text remains available for matching.
        }
        return normalizeDiameterSymbol(result);
    }

    static String normalizeDiameterSymbol(String text) {
        // Creo's legacy symbol font encodes the diameter as Ctrl-A, n, Ctrl-B.
        return text.replace("\001n\002", "\u2300").replace("^An^B", "\u2300");
    }
}
