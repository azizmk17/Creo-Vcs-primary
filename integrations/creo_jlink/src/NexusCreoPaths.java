import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.bind.DatatypeConverter;

import com.ptc.pfc.pfcSession.Session;

/** Presents short directory paths to legacy Creo while keeping the real files in place. */
final class NexusCreoPaths {
    // Leave room for Creo to append native filenames and iteration suffixes.
    private static final int NATIVE_DIRECTORY_LIMIT = 160;
    private static final Pattern ALIAS_RESULT = Pattern.compile("(?m)^NEXUS_DRIVE=([D-Z]:)$");
    private static final Map<String, Path> ALIASES = new LinkedHashMap<String, Path>();
    private static final String ALIAS_SCRIPT =
        "$ErrorActionPreference = 'Stop'\n$ProgressPreference = 'SilentlyContinue'\n"
        + "Add-Type @'\nusing System;\nusing System.Text;\nusing System.Runtime.InteropServices;\n"
        + "public static class NexusDosDevice {\n"
        + "[DllImport(\"kernel32.dll\", CharSet=CharSet.Unicode, SetLastError=true)]\n"
        + "public static extern bool DefineDosDevice(uint flags, string device, string target);\n"
        + "[DllImport(\"kernel32.dll\", CharSet=CharSet.Unicode, SetLastError=true)]\n"
        + "public static extern uint QueryDosDevice(string device, StringBuilder target, uint capacity);\n"
        + "}\n'@\n"
        + "$target = $env:NEXUS_ALIAS_TARGET\n"
        + "if ($env:NEXUS_ALIAS_REMOVE) {\n"
        // Remove exactly our mapping, without changing a preexisting mapping for the same letter.
        + "  [void][NexusDosDevice]::DefineDosDevice(15, $env:NEXUS_ALIAS_REMOVE, $target); exit\n"
        + "}\n"
        + "$mutex = New-Object System.Threading.Mutex($false, 'Local\\NexusCreoPathAlias')\n"
        + "try { $locked = $mutex.WaitOne(10000) } catch [System.Threading.AbandonedMutexException] { $locked = $true }\n"
        + "if (!$locked) { throw 'Another process is allocating a short Creo path.' }\n"
        + "try {\n"
        + "  $current = New-Object System.Text.StringBuilder 32768\n"
        + "  foreach ($letter in 'ZYXWVUTSRQPONMLKJIHGFED'.ToCharArray()) {\n"
        + "    $drive = [string]$letter + ':'\n"
        + "    if ([NexusDosDevice]::QueryDosDevice($drive, $current, $current.Capacity) -ne 0) { continue }\n"
        + "    if ([NexusDosDevice]::DefineDosDevice(9, $drive, $target)) { [Console]::WriteLine('NEXUS_DRIVE=' + $drive); exit }\n"
        + "  }\n"
        + "  throw 'Windows could not allocate a temporary drive for Creo.'\n"
        + "} finally { $mutex.ReleaseMutex(); $mutex.Dispose() }\n";

    private NexusCreoPaths() { }

    static File canonicalFile(String value) throws IOException {
        Path path = originalPath(value);
        if (Files.exists(path)) return path.toRealPath().toFile();
        Path parent = path.getParent();
        if (parent != null && Files.isDirectory(parent)) return parent.toRealPath().resolve(path.getFileName()).toFile();
        return path.toFile();
    }

    static Path originalPath(String value) {
        return actualPath(new File(value).toPath());
    }

    private static synchronized Path actualPath(Path path) {
        path = path.toAbsolutePath().normalize();
        String drive = path.getRoot().toString().toUpperCase(Locale.ROOT);
        Path target = ALIASES.get(drive);
        return target == null ? path : target.resolve(path.getRoot().relativize(path));
    }

    static boolean needsAlias(File directory) {
        return isLongNativePath(actualPath(directory.toPath()).toString());
    }

    static boolean isLongNativePath(String path) {
        return File.separatorChar == '\\' && path != null && path.length() >= NATIVE_DIRECTORY_LIMIT;
    }

    static void changeDirectory(Session session, String directory) throws Exception {
        session.ChangeDirectory(nativeDirectory(new File(directory).toPath()).toString());
    }

    static synchronized Path nativeDirectory(Path directory) throws IOException {
        Path path = actualPath(directory);
        if (!needsAlias(path.toFile())) return path;
        path = path.toRealPath();
        for (Map.Entry<String, Path> alias : ALIASES.entrySet()) {
            if (!path.startsWith(alias.getValue())) continue;
            Path relative = alias.getValue().relativize(path);
            Path shortened = new File(alias.getKey()).toPath().resolve(relative);
            if (!isLongNativePath(shortened.toString()) && Files.exists(shortened) && Files.isSameFile(shortened, path)) {
                return shortened;
            }
        }
        String output = runAliasScript(path, "");
        Matcher result = ALIAS_RESULT.matcher(output);
        if (!result.find()) throw new IOException("Windows did not supply a short Creo path for " + path + ": " + output);
        String drive = result.group(1);
        Path alias = new File(drive + File.separator).toPath();
        try {
            if (!Files.isSameFile(alias, path)) throw new IOException("The short Creo path points to a different folder: " + path);
        } catch (IOException error) {
            try { runAliasScript(path, drive); } catch (IOException cleanup) { error.addSuppressed(cleanup); }
            throw error;
        }
        ALIASES.put(alias.toString(), path);
        return alias;
    }

    static synchronized void releaseAliases() {
        for (Map.Entry<String, Path> alias : ALIASES.entrySet()) {
            try { runAliasScript(alias.getValue(), alias.getKey().substring(0, 2)); }
            catch (IOException error) { System.err.println(error.getMessage()); }
        }
        ALIASES.clear();
    }

    private static String runAliasScript(Path directory, String removeDrive) throws IOException {
        String target = directory.toString();
        if (target.startsWith("\\\\?\\")) target = target.substring(4);
        else if (target.startsWith("\\\\")) target = "UNC\\" + target.substring(2);
        String script = DatatypeConverter.printBase64Binary(ALIAS_SCRIPT.getBytes("UTF-16LE"));
        ProcessBuilder builder = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", script);
        builder.environment().put("NEXUS_ALIAS_TARGET", "\\??\\" + target);
        builder.environment().put("NEXUS_ALIAS_REMOVE", removeDrive);
        if (isLongNativePath(builder.environment().get("TEMP")) || isLongNativePath(builder.environment().get("TMP"))) {
            // Windows PowerShell compiles the interop definitions in its own temporary directory.
            for (String root : new String[] {System.getenv("LOCALAPPDATA"), System.getenv("SystemRoot")}) {
                if (root == null || root.isEmpty()) continue;
                Path temp = new File(root, "Temp").toPath();
                if (isLongNativePath(temp.toString()) || !Files.isDirectory(temp) || !Files.isWritable(temp)) continue;
                builder.environment().put("TEMP", temp.toString());
                builder.environment().put("TMP", temp.toString());
                break;
            }
        }
        Process process = builder.redirectErrorStream(true).start();
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) output.append(line).append('\n');
            if (process.waitFor() == 0) return output.toString().trim();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            process.destroy();
            throw new IOException("Interrupted while preparing Creo's short path for " + directory, error);
        }
        throw new IOException("Could not prepare a short Creo path for " + directory + ": " + output.toString().trim());
    }
}
