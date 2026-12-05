import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.ptc.cipjava.jxthrowable;
import com.ptc.cipjava.stringseq;
import com.ptc.pfc.pfcBase.Point3D;
import com.ptc.pfc.pfcDetail.DetailItem;
import com.ptc.pfc.pfcDetail.DetailItems;
import com.ptc.pfc.pfcDetail.DetailType;
import com.ptc.pfc.pfcDimension.DimensionType;
import com.ptc.pfc.pfcDimension2D.Dimension2D;
import com.ptc.pfc.pfcDimension2D.Dimension2Ds;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.Models;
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
    }

    public static Report extract(Model2D drawing) throws jxthrowable {
        if (drawing == null) throw new IllegalArgumentException("drawing is required");
        Report report = new Report();
        report.drawingName = drawing.GetFileName();
        report.sheetCount = drawing.GetNumberOfSheets();
        View2Ds views = drawing.List2DViews();
        if (views != null) {
            report.viewCount = views.getarraysize();
            for (int i = 0; i < views.getarraysize(); i++) {
                View2D view = views.get(i);
                if (view == null) report.unreadableViews++;
            }
        }
        if (report.sheetCount < 1) report.warnings.add("Creo reported no drawing sheets.");
        try {
            DetailItems entities = drawing.ListDetailItems(DetailType.DETAIL_ENTITY, null);
            report.unclassifiedDetailEntities = entities == null ? 0 : entities.getarraysize();
        } catch (jxthrowable error) {
            report.warnings.add("Could not enumerate drawing detail entities: " + error.toString());
        }

        Map<String, Model> owners = new LinkedHashMap<String, Model>();
        owners.put(ownerKey(drawing), drawing);
        Models models = drawing.ListModels();
        if (models != null) {
            for (int i = 0; i < models.getarraysize(); i++) {
                Model model = models.get(i);
                if (model != null) owners.put(ownerKey(model), model);
            }
        }

        Map<String, Characteristic> found = new LinkedHashMap<String, Characteristic>();
        for (Model owner : owners.values()) {
            collect(drawing, owner, ModelItemType.ITEM_DIMENSION, false, found, report);
            collect(drawing, owner, ModelItemType.ITEM_REF_DIMENSION, true, found, report);
        }

        for (Characteristic characteristic : found.values()) report.characteristics.add(characteristic);
        report.warnings.add("Coordinates are raw Dimension2D.GetLocation values; sheet-coordinate "
            + "conversion has not been runtime-validated. No balloon positions were calculated.");
        report.warnings.add("GD&T frames are not classified in this phase; detail entities are "
            + "counted only as unclassified annotations.");
        return report;
    }

    private static void collect(Model2D drawing, Model owner, ModelItemType itemType,
        boolean reference, Map<String, Characteristic> found, Report report) throws jxthrowable {
        Dimension2Ds dimensions = drawing.ListShownDimensions(owner, itemType);
        if (dimensions == null) return;
        for (int i = 0; i < dimensions.getarraysize(); i++) {
            Dimension2D dimension = dimensions.get(i);
            if (dimension == null || !dimension.GetIsDisplayed()) continue;
            View2D view = dimension.GetView();
            if (view == null) {
                report.warnings.add("Skipped dimension without an owning drawing view: "
                    + owner.GetFileName() + " / item " + dimension.GetId());
                continue;
            }
            Point3D location = dimension.GetLocation();
            if (location == null) {
                report.warnings.add("Skipped dimension without a location: "
                    + owner.GetFileName() + " / item " + dimension.GetId());
                continue;
            }
            int id = dimension.GetId();
            String ownerName = owner.GetFileName();
            String typeName = reference ? "REFERENCE_DIMENSION" : "DIMENSION";
            String key = ownerName.toLowerCase(java.util.Locale.ENGLISH) + "|"
                + typeName + "|" + id;
            if (found.containsKey(key)) continue;

            Characteristic item = new Characteristic();
            item.sheetNumber = view.GetSheetNumber();
            item.itemId = id;
            item.itemType = typeName;
            item.characteristicType = classify(dimension.GetDimType());
            item.dimensionText = readText(dimension.GetTexts());
            item.x = location.get(0);
            item.y = location.get(1);
            item.z = location.get(2);
            item.viewName = view.GetName();
            item.ownerName = ownerName;
            item.stableKey = key;
            item.referenceDimension = dimension.GetIsReference() || reference;
            item.coordinateFrameVerified = false;
            found.put(key, item);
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

    private static String ownerKey(Model model) throws jxthrowable {
        return model.GetFileName().toLowerCase(java.util.Locale.ENGLISH);
    }
}
