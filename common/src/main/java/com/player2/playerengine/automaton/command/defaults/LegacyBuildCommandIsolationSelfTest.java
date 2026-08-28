package com.player2.playerengine.automaton.command.defaults;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Source-level release gate for the reviewed schematic command graph's legacy kill boundary. */
public final class LegacyBuildCommandIsolationSelfTest {
    private static final Pattern LEGACY_BUILD_COMMAND_REFERENCE = Pattern.compile(
            "(?<![\\w$])BuildCommand(?![\\w$])");
    private static final List<String> FORBIDDEN_PRODUCTION_TOKENS = List.of(
            "BuildStructureCommand",
            "BuildStructureTask",
            "BuilderProcess",
            "IBuilderProcess",
            "DefaultSchematicFormats",
            "MCEditSchematic",
            "SpongeSchematic",
            "StructureTemplateManager",
            "java.io.File",
            "java.nio.file.Path",
            "java.nio.file.Files");
    private static final Set<String> APPROVED_INTERNAL_PERSISTENCE_BOUNDARIES = Set.of(
            "com/player2/playerengine/tasks/construction/schematic/SchematicBuildSiteAuthorityStore.java",
            "com/player2/playerengine/tasks/construction/schematic/SchematicTemporaryStorageCheckpointStore.java");
    private static final Set<String> APPROVED_INTERNAL_PERSISTENCE_TOKENS = Set.of(
            "java.nio.file.Path",
            "java.nio.file.Files");

    private LegacyBuildCommandIsolationSelfTest() {
    }

    public static void main(String[] args) throws Exception {
        assertLegacyBuildCommandPatternFixtures();
        Path javaRoot = locateJavaRoot();
        assertLegacyCommandDeregistered(javaRoot);
        List<Path> production = reviewedGraphSources(javaRoot);
        if (production.isEmpty()) {
            throw new AssertionError("reviewed schematic production graph is empty");
        }
        for (Path source : production) {
            String text = withoutComments(Files.readString(source, StandardCharsets.UTF_8));
            String relative = javaRoot.relativize(source).toString().replace('\\', '/');
            if (LEGACY_BUILD_COMMAND_REFERENCE.matcher(text).find()) {
                throw new AssertionError("legacy boundary token BuildCommand reached by "
                        + relative);
            }
            for (String forbidden : FORBIDDEN_PRODUCTION_TOKENS) {
                if (text.contains(forbidden)) {
                    // These exact stores persist bounded internal state under the server's world root;
                    // they are not user- or model-addressable schematic file loaders.
                    if (APPROVED_INTERNAL_PERSISTENCE_BOUNDARIES.contains(relative)
                            && APPROVED_INTERNAL_PERSISTENCE_TOKENS.contains(forbidden)) {
                        continue;
                    }
                    throw new AssertionError("legacy boundary token " + forbidden + " reached by "
                            + relative);
                }
            }
        }
        System.out.println("LegacyBuildCommandIsolationSelfTest: all checks passed");
    }

    private static void assertLegacyBuildCommandPatternFixtures() {
        String reviewedCommand = "import com.player2.playerengine.commands.SchematicBuildCommand;\n"
                + "new SchematicBuildCommand();";
        if (LEGACY_BUILD_COMMAND_REFERENCE.matcher(reviewedCommand).find()) {
            throw new AssertionError("SchematicBuildCommand must not match the legacy BuildCommand boundary");
        }

        String legacyImport = "import com.player2.playerengine.automaton.command.defaults.BuildCommand;";
        if (!LEGACY_BUILD_COMMAND_REFERENCE.matcher(legacyImport).find()) {
            throw new AssertionError("legacy BuildCommand imports must be rejected");
        }

        String legacyConstruction = "new BuildCommand(...);";
        if (!LEGACY_BUILD_COMMAND_REFERENCE.matcher(legacyConstruction).find()) {
            throw new AssertionError("legacy BuildCommand construction must be rejected");
        }
    }

    private static void assertLegacyCommandDeregistered(Path javaRoot) throws IOException {
        Path defaults = javaRoot.resolve(
                "com/player2/playerengine/automaton/command/defaults/DefaultCommands.java");
        String source = withoutComments(Files.readString(defaults, StandardCharsets.UTF_8));
        if (Pattern.compile("\\bnew\\s+BuildCommand\\s*\\(").matcher(source).find()) {
            throw new AssertionError("legacy BuildCommand remains registered");
        }
    }

    private static List<Path> reviewedGraphSources(Path javaRoot) throws IOException {
        List<Path> sources = new ArrayList<>();
        addRequired(sources, javaRoot.resolve(
                "com/player2/playerengine/commands/SchematicBuildCommand.java"));
        addRequired(sources, javaRoot.resolve(
                "com/player2/playerengine/commands/SchematicRepairCommand.java"));
        addProductionTree(sources, javaRoot.resolve("com/player2/playerengine/schematics"));
        addProductionTree(sources, javaRoot.resolve(
                "com/player2/playerengine/tasks/construction/schematic"));
        return List.copyOf(sources);
    }

    private static void addProductionTree(List<Path> destination, Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new AssertionError("missing reviewed schematic source directory: " + root);
        }
        try (Stream<Path> paths = Files.walk(root)) {
            paths.filter(path -> Files.isRegularFile(path)
                            && path.getFileName().toString().endsWith(".java")
                            && !path.getFileName().toString().contains("SelfTest"))
                    .sorted()
                    .forEach(destination::add);
        }
    }

    private static void addRequired(List<Path> destination, Path source) {
        if (!Files.isRegularFile(source)) {
            throw new AssertionError("missing reviewed schematic source: " + source);
        }
        destination.add(source);
    }

    private static Path locateJavaRoot() {
        Path cursor = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (int depth = 0; cursor != null && depth < 8; depth++, cursor = cursor.getParent()) {
            Path candidate = cursor.resolve("common/src/main/java");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        throw new AssertionError("could not locate common/src/main/java from user.dir");
    }

    private static String withoutComments(String source) {
        String withoutBlocks = source.replaceAll("(?s)/\\*.*?\\*/", "");
        return withoutBlocks.replaceAll("(?m)//.*$", "");
    }
}
