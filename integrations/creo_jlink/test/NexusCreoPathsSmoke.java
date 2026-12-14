import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Exercises the legacy Creo path adapter without opening Creo or changing CAD. */
public final class NexusCreoPathsSmoke {
    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("nexus-legacy-path-");
        Path first = root.resolve("source with spaces and 'quotes' across Windows folders 0123456789");
        Path second = first.resolve("product version history and design workspace with a long name 0123");
        Path third = second.resolve("engineering release preparation and file outputs 012345678901234567");
        Path source = third.resolve("final nested Creo CAD source and attachment staging 0123456789012345");
        Path file = source.resolve("test.prt.1");
        Path nativePath = null;
        try {
            Files.createDirectories(source);
            if (source.toAbsolutePath().toString().length() <= 260) throw new AssertionError("Test needs a long path");
            nativePath = NexusCreoPaths.nativeDirectory(source);
            if (java.io.File.separatorChar == '\\' && nativePath.toString().length() >= 20) {
                throw new AssertionError("Creo received the long directory: " + nativePath);
            }
            if (!nativePath.equals(NexusCreoPaths.nativeDirectory(source))) throw new AssertionError("Alias was not reused");
            Files.write(nativePath.resolve(file.getFileName()), "saved CAD".getBytes(StandardCharsets.UTF_8));
            if (!Files.isRegularFile(file) || !Files.isSameFile(file, nativePath.resolve(file.getFileName()))) {
                throw new AssertionError("The short path did not write into the original directory");
            }
            if (!NexusCreoPaths.canonicalFile(nativePath.resolve(file.getFileName()).toString()).toPath().equals(file.toRealPath())) {
                throw new AssertionError("The alias leaked into the source identity");
            }
        } finally {
            NexusCreoPaths.releaseAliases();
            Files.deleteIfExists(file);
            Files.deleteIfExists(source);
            Files.deleteIfExists(third);
            Files.deleteIfExists(second);
            Files.deleteIfExists(first);
            Files.deleteIfExists(root);
        }
        if (nativePath != null && Files.exists(nativePath)) throw new AssertionError("Alias remained after cleanup");
        System.out.println("Verified the Creo path adapter with a " + source.toString().length() + "-character source directory.");
    }
}
