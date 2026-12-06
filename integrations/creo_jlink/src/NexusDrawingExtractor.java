import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import com.ptc.pfc.pfcView2D.View2D;
import com.ptc.pfc.pfcView2D.View2Ds;

/** Read-only Phase 1 extraction using Creo 3.0 M020 J-Link interfaces. */
public final class NexusDrawingExtractor {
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
    }

    static final class Balloon {
        final int sheet, id;
        final String label;

        Balloon(int sheet, int id, String label) {
            this.sheet = sheet;
            this.id = id;
            this.label = label;
        }
    }

    public static Report extract(Model2D drawing) throws jxthrowable {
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
                            String label = NexusBalloonEdits.balloonNumber((DetailSymbolInstItem) item);
                            if (label != null) report.balloons.add(new Balloon(sheet, item.GetId(), label));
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
            item.viewName = view == null ? "" : view.GetName();
            String key = ownerName.toLowerCase(java.util.Locale.ROOT) + "|" + typeName + "|" + id
                + "|" + item.sheetNumber + "|" + item.viewName;
            if (found.containsKey(key)) return;
            item.itemId = id;
            item.itemType = typeName;
            item.characteristicType = classify(dimension.GetDimType());
            item.dimensionText = readText(dimension.GetTexts());
            item.x = location == null ? Double.NaN : location.get(0);
            item.y = location == null ? Double.NaN : location.get(1);
            item.z = location == null ? Double.NaN : location.get(2);
            item.ownerName = ownerName;
            item.stableKey = key;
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

    private static String readText(stringseq lines) throws jxthrowable {
        if (lines == null || lines.getarraysize() == 0) return "";
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < lines.getarraysize(); i++) {
            if (i > 0) text.append(" | ");
            text.append(lines.get(i));
        }
        return text.toString();
    }

}
