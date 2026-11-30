package club.boyuan.official;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Source-level contract tests run from either the module directory or the repository root in an IDE. */
public final class ReactorSources {
    public static final Path ROOT = findRoot();
    public static final List<Path> JAVA_ROOTS = List.of("dal", "integration", "core", "start").stream()
            .map(module -> ROOT.resolve("official-" + module + "/src/main/java")).toList();

    private ReactorSources() {}

    private static Path findRoot() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("official-start/pom.xml"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Cannot locate the official Maven reactor");
    }

    public static List<Path> javaFiles() throws IOException {
        List<Path> files = new ArrayList<>();
        for (Path root : JAVA_ROOTS) {
            try (var paths = Files.walk(root)) {
                files.addAll(paths.filter(p -> p.toString().endsWith(".java")).toList());
            }
        }
        return files;
    }
}
