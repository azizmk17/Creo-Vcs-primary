import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcSession.Session;

public final class NexusExportSettingsSmoke {
    private NexusExportSettingsSmoke() { }
    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name); field.setAccessible(true); return field;
    }
    private static void expect(Object actual, Object expected) {
        if (!expected.equals(actual)) throw new IllegalStateException("Expected " + expected + ", got " + actual);
    }
    public static void main(String[] args) throws Exception {
        Constructor<NexusDeliverableExporter> constructor = NexusDeliverableExporter.class.getDeclaredConstructor(Session.class);
        constructor.setAccessible(true);
        NexusDeliverableExporter exporter = constructor.newInstance(new Object[] {null});
        Properties settings = (Properties) field(NexusDeliverableExporter.class, "preferences").get(exporter);
        settings.setProperty("revisionParameter", "rev_code");
        Class<?> infoType = Class.forName("NexusDeliverableExporter$ModelInfo");
        Class<?> drawingType = Class.forName("NexusDeliverableExporter$DrawingRow");
        Constructor<?> infoConstructor = infoType.getDeclaredConstructor(Model.class, String.class);
        Constructor<?> drawingConstructor = drawingType.getDeclaredConstructor(Model.class, String.class);
        infoConstructor.setAccessible(true); drawingConstructor.setAccessible(true);
        Object info = infoConstructor.newInstance(null, "Part.prt");
        Object drawing = drawingConstructor.newInstance(null, "My Drawing.drw");
        Map<String, String> modelValues = new LinkedHashMap<String, String>();
        modelValues.put("NUMERO_ARTICLE", "P100"); modelValues.put("REV_CODE", "M2");
        Map<String, String> drawingValues = new LinkedHashMap<String, String>(); drawingValues.put("REV_CODE", "D3");
        field(infoType, "parameters").set(info, modelValues);
        field(drawingType, "parameters").set(drawing, drawingValues);
        Method task = NexusDeliverableExporter.class.getDeclaredMethod("createTask", String.class, Model.class,
            String.class, String.class, String.class, File.class, infoType, drawingType);
        task.setAccessible(true);
        Object pdf = task.invoke(exporter, "PDF", null, "My Drawing.drw.7", "{NUMERO_ARTICLE}", ".pdf", new File(args[0]), info, drawing);
        expect(((File) field(pdf.getClass(), "file").get(pdf)).getName(), "My_Drawing.pdf");
        expect(field(pdf.getClass(), "revision").get(pdf), "D3");
        Object step = task.invoke(exporter, "STEP", null, "Part.prt", "{NUMERO_ARTICLE}", ".step", new File(args[0]), info, null);
        expect(((File) field(step.getClass(), "file").get(step)).getName(), "Part.step");
        expect(field(step.getClass(), "revision").get(step), "M2");
        settings.setProperty("preserveSourceNames", "false");
        pdf = task.invoke(exporter, "PDF", null, "My Drawing.drw", "{NUMERO_ARTICLE}-{DRAWING.REV_CODE}", ".pdf", new File(args[0]), info, drawing);
        expect(((File) field(pdf.getClass(), "file").get(pdf)).getName(), "P100-D3.pdf");
        modelValues.put("NOM", "Base Plate");
        modelValues.put("LOCATION", "Shop/Line");
        modelValues.put("STATUS", "Review TBD");
        modelValues.put("FINISH", "ZP");
        settings.setProperty("filenamePrefix", "NX ");
        settings.setProperty("filenameSuffix", " Final");
        settings.setProperty("parameterFilterCount", "2");
        settings.setProperty("parameterFilter.0.parameter", "MODEL.STATUS");
        settings.setProperty("parameterFilter.0.match", "Contains");
        settings.setProperty("parameterFilter.0.value", "TBD");
        settings.setProperty("parameterFilter.0.action", "Ignore");
        settings.setProperty("parameterFilter.1.parameter", "FINISH");
        settings.setProperty("parameterFilter.1.match", "Equals");
        settings.setProperty("parameterFilter.1.value", "ZP");
        settings.setProperty("parameterFilter.1.action", "Replace");
        settings.setProperty("parameterFilter.1.replacement", "Zinc Plated");
        step = task.invoke(exporter, "STEP", null, "Part.prt",
            "{NOM}-{LOCATION}-{STATUS}-{FINISH}-{LOCATION}", ".step", new File(args[0]), info, null);
        expect(((File) field(step.getClass(), "file").get(step)).getName(), "NX_Base_Plate-Zinc_Plated_Final.step");
        settings.setProperty("revisionParameter", "DOES_NOT_EXIST");
        expect(NexusDeliverableExporter.configuredRevision(settings, drawingValues), "");
        settings.setProperty("revisionParameter", "");
        expect(NexusDeliverableExporter.configuredRevision(settings, modelValues), "");
        System.out.println("EXPORT_SETTINGS_OK");
    }
}
