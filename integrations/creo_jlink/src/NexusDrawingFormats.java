import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.ptc.cipjava.jxthrowable;
import com.ptc.pfc.pfcExceptions.XToolkitNotFound;
import com.ptc.pfc.pfcModel.Model;
import com.ptc.pfc.pfcModel.ModelDescriptor;
import com.ptc.pfc.pfcModel.Models;
import com.ptc.pfc.pfcModel.pfcModel;
import com.ptc.pfc.pfcModel2D.Model2D;
import com.ptc.pfc.pfcSession.Session;

/** Reads sheet format references from Creo and loads local copies from Nexus. */
final class NexusDrawingFormats {
    private static final Pattern FORMAT = Pattern.compile("^(.+\\.frm)(?:\\.(\\d+))?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DRAWING = Pattern.compile("^(.+\\.drw)(?:\\.(\\d+))?$", Pattern.CASE_INSENSITIVE);

    private NexusDrawingFormats() { }

    static boolean isFormat(String name) {
        return name != null && FORMAT.matcher(name).matches();
    }

    static List<String> loaded(Session session) throws jxthrowable {
        List<String> names = new ArrayList<String>();
        Models models = session.ListModels();
        for (int index = 0; models != null && index < models.getarraysize(); index++) {
            Model model = models.get(index);
            String name = model == null ? "" : model.GetFileName();
            if (name != null) {
                name = new File(name).getName();
                if (isFormat(name)) names.add(name);
            }
        }
        return names;
    }

    static List<Map<String, Object>> references(Session session, Model2D drawing) throws Exception {
        Map<String, Map<String, Object>> references = new LinkedHashMap<String, Map<String, Object>>();
        for (int sheet = 1; sheet <= drawing.GetNumberOfSheets(); sheet++) {
            ModelDescriptor descriptor;
            try {
                descriptor = drawing.GetSheetFormatDescr(sheet);
            } catch (XToolkitNotFound absent) {
                continue;
            }
            if (descriptor == null) continue;
            String filename = descriptor.GetFileName();
            if (filename == null) continue;
            Matcher format = FORMAT.matcher(new File(filename).getName());
            if (!format.matches()) continue;
            String name = format.group(0);
            Integer version = null;
            try { version = descriptor.GetFileVersion(); }
            catch (XToolkitNotFound unversioned) { }
            if (format.group(2) == null && version != null && version.intValue() > 0) name += "." + version;
            String key = name.toLowerCase(Locale.ROOT);
            if (references.containsKey(key)) continue;
            Map<String, Object> reference = new LinkedHashMap<String, Object>();
            reference.put("name", name);
            File source = sourceFor(session, drawing, sheet, descriptor, name);
            if (source != null) reference.put("source", NexusCreoPaths.canonicalFile(source.getPath()).getPath());
            references.put(key, reference);
        }
        return new ArrayList<Map<String, Object>>(references.values());
    }

    private static File sourceFor(Session session, Model2D drawing, int sheet, ModelDescriptor descriptor,
            String name) throws Exception {
        List<String> locations = new ArrayList<String>();
        try {
            Model format = session.GetModelFromDescr(descriptor);
            if (format != null) locations.add(format.GetOrigin());
        } catch (jxthrowable unavailable) { }
        try {
            Model format = drawing.GetSheetFormat(sheet);
            if (format != null) locations.add(format.GetOrigin());
        } catch (jxthrowable unavailable) { }
        try { locations.add(descriptor.GetPath()); }
        catch (jxthrowable unavailable) { }
        locations.add(drawing.GetOrigin());
        locations.add(session.GetCurrentDirectory());
        try { locations.add(session.GetConfigOption("pro_format_dir")); }
        catch (jxthrowable unavailable) { }
        for (String location : locations) {
            if (location == null || location.trim().length() == 0) continue;
            File path = new File(location);
            if (!path.isAbsolute()) path = new File(session.GetCurrentDirectory(), location);
            if (Files.isRegularFile(path.toPath())) {
                Matcher wanted = FORMAT.matcher(name);
                Matcher found = FORMAT.matcher(path.getName());
                if (wanted.matches() && found.matches() && wanted.group(1).equalsIgnoreCase(found.group(1))
                    && (wanted.group(2) == null || name.equalsIgnoreCase(path.getName()))) return path;
            }
            try {
                File found = find(Files.isDirectory(path.toPath()) ? path : path.getParentFile(), name);
                if (found != null) return found;
            } catch (IOException unavailable) {
                // A configured format location can be unavailable while the workspace copy is usable.
            }
        }
        return null;
    }

    private static File find(File directory, String name) throws IOException {
        if (directory == null || !Files.isDirectory(directory.toPath())) return null;
        Matcher wanted = FORMAT.matcher(name);
        if (!wanted.matches()) return null;
        File best = null;
        long version = -1;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory.toPath())) {
            for (Path candidate : files) {
                String filename = candidate.getFileName().toString();
                Matcher found = FORMAT.matcher(filename);
                if (!found.matches() || !wanted.group(1).equalsIgnoreCase(found.group(1)) || !Files.isRegularFile(candidate)) continue;
                if (wanted.group(2) != null) {
                    if (name.equalsIgnoreCase(filename)) return candidate.toFile();
                    continue;
                }
                long iteration = found.group(2) == null ? 0 : Long.parseLong(found.group(2));
                if (iteration > version) {
                    version = iteration;
                    best = candidate.toFile();
                }
            }
        }
        return best;
    }

    static List<String> prepare(Session session, Map<String, Object> result, File workspace) {
        List<String> warnings = new ArrayList<String>();
        for (Object value : MiniJson.array(result.get("files"))) {
            Map<String, Object> row = MiniJson.object(value);
            loadFormats(session, row, workspace, warnings);
            String warning = MiniJson.text(row, "format_warning");
            if (!warning.isEmpty()) warnings.add(warning);
        }
        return warnings;
    }

    static void complete(Session session, NexusApiClient api, Map<String, Object> workspace, Map<String, Object> result,
            List<String> warnings) {
        File root = new File(MiniJson.text(workspace, "path"));
        for (Object value : MiniJson.array(result.get("files"))) {
            Map<String, Object> row = MiniJson.object(value);
            File file = new File(MiniJson.text(row, "path"));
            if (!DRAWING.matcher(file.getName()).matches()) continue;
            List<Object> missing = MiniJson.array(row.get("missing_formats"));
            if (MiniJson.bool(row, "format_metadata_known") && missing.isEmpty()) continue;
            try {
                Model model = retrieveLocal(session, file, root, DRAWING);
                if (!(model instanceof Model2D) || !matchesDrawingCopy(model, file)) {
                    throw new IllegalStateException("Creo has another copy of this drawing in session.");
                }
                Map<String, Object> synced = api.syncDrawingFormats(
                    MiniJson.text(workspace, "id"), NexusCreoPaths.canonicalFile(file.getPath()).getPath(),
                    references(session, (Model2D) model), loaded(session)
                );
                loadFormats(session, synced, root, warnings);
                missing = MiniJson.array(synced.get("missing_formats"));
            } catch (Exception error) {
                warnings.add(file.getName() + ": Creo could not read the drawing formats. " + error.toString());
            }
            if (!missing.isEmpty()) warnings.add(file.getName() + ": Format files unavailable in Nexus " + missing);
        }
        if (!warnings.isEmpty()) NexusDialogs.warning(join(warnings), "Drawing Formats");
    }

    private static boolean matchesDrawingCopy(Model model, File drawing) throws Exception {
        File origin = NexusCreoPaths.canonicalFile(model.GetOrigin());
        File requested = NexusCreoPaths.canonicalFile(drawing.getPath());
        if (origin.equals(requested)) return true;
        if (!origin.equals(requested.getParentFile())) return false;
        Integer iteration = model.GetDescr().GetFileVersion();
        Matcher name = DRAWING.matcher(requested.getName());
        return name.matches() && (name.group(2) == null || (iteration != null && name.group(2).equals(iteration.toString())));
    }

    private static void loadFormats(Session session, Map<String, Object> result, File workspace, List<String> warnings) {
        for (Object value : MiniJson.array(result.get("format_paths"))) {
            File file = new File(String.valueOf(value));
            try {
                Matcher name = FORMAT.matcher(file.getName());
                if (!name.matches()) continue;
                boolean present = false;
                for (String loadedName : loaded(session)) {
                    Matcher loadedFormat = FORMAT.matcher(loadedName);
                    if (loadedFormat.matches() && loadedFormat.group(1).equalsIgnoreCase(name.group(1))) present = true;
                }
                if (!present && retrieveLocal(session, file, workspace, FORMAT) == null) {
                    throw new IllegalStateException("Creo could not retrieve the local format.");
                }
            } catch (Exception error) {
                warnings.add(file.getName() + ": " + error.toString());
            }
        }
    }

    private static Model retrieveLocal(Session session, File file, File workspace, Pattern pattern) throws Exception {
        File source = NexusCreoPaths.canonicalFile(file.getPath());
        if (!source.toPath().startsWith(NexusCreoPaths.canonicalFile(workspace.getPath()).toPath())
            || !Files.isRegularFile(source.toPath())) {
            throw new IllegalArgumentException("The file is unavailable in the local Nexus workspace.");
        }
        Matcher name = pattern.matcher(source.getName());
        if (!name.matches()) throw new IllegalArgumentException("Invalid Creo filename " + source.getName());
        ModelDescriptor descriptor = pfcModel.ModelDescriptor_CreateFromFileName(name.group(1));
        if (name.group(2) != null) descriptor.SetFileVersion(Integer.valueOf(name.group(2)));
        String previous = session.GetCurrentDirectory();
        try {
            NexusCreoPaths.changeDirectory(session, source.getParent());
            return session.RetrieveModel(descriptor);
        } finally {
            NexusCreoPaths.changeDirectory(session, previous);
        }
    }

    private static String join(List<String> messages) {
        StringBuilder text = new StringBuilder();
        for (String message : messages) {
            if (text.length() > 0) text.append("\n");
            text.append(message);
        }
        return text.toString();
    }
}
