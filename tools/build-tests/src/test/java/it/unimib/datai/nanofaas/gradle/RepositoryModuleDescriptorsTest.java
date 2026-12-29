package it.unimib.datai.nanofaas.gradle;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class RepositoryModuleDescriptorsTest {

    /** Selectable modules: descriptor ID to its directory under {@code platform/modules}. */
    private static final Map<String, String> MODULES = Map.ofEntries(
            Map.entry("async-queue", "async-queue"),
            Map.entry("autoscaler", "autoscaler"),
            Map.entry("build-metadata", "build-metadata"),
            Map.entry("concurrency-control", "concurrency-control"),
            Map.entry("container-deployment-provider", "container-deployment-provider"),
            Map.entry("containerd-deployment-provider", "containerd-deployment-provider"),
            Map.entry("forecasting", "forecasting"),
            Map.entry("forecasting-wasm", "forecasting-wasm"),
            Map.entry("k8s-deployment-provider", "k8s-deployment-provider"),
            Map.entry("offload", "offload"),
            Map.entry("p2p-discovery", "p2p-discovery"),
            Map.entry("runtime-config", "runtime-config"),
            Map.entry("sync-queue", "sync-queue"));

    /** Structural projects owned by the Java host. */
    private static final Map<String, String> PLATFORM_PROJECTS = Map.ofEntries(
            Map.entry(":forecasting-math", "platform/libs/forecasting-math"),
            Map.entry(":control-plane", "platform/control-plane/app"),
            Map.entry(":http-api", "platform/control-plane/core/http/api"),
            Map.entry(":core-services", "platform/control-plane/core/core-services"),
            Map.entry(":protocol", "platform/libs/protocol"),
            Map.entry(":core-api", "platform/control-plane/core/core-services/api"),
            Map.entry(":scheduler", "platform/libs/scheduler"),
            Map.entry(":scheduler-api", "platform/libs/scheduler/api"),
            Map.entry(":execution-runtime", "platform/control-plane/core/execution-runtime"),
            Map.entry(":execution-runtime-api", "platform/control-plane/core/execution-runtime/api"),
            Map.entry(":metrics", "platform/control-plane/core/metrics"),
            Map.entry(":metrics-api", "platform/control-plane/core/metrics/api"),
            Map.entry(":container-runtime", "platform/libs/container-runtime"),
            Map.entry(":deployment-provider-api", "platform/libs/container-runtime/api"));

    private static final Pattern PROJECT_DIR =
            Pattern.compile("project\\('([^']+)'\\)\\.projectDir = file\\('([^']+)'\\)");

    @Test
    void descriptorsFormTheExpectedModuleMap() throws IOException {
        Path modulesRoot = repositoryRoot().resolve("platform/modules");
        Set<Path> discovered = discoveredDescriptors(modulesRoot);
        Map<String, String> found = new TreeMap<>();
        Map<String, ModuleDescriptor> descriptors = new TreeMap<>();
        for (Path file : discovered) {
            ModuleDescriptor descriptor = new ModuleDescriptorReader().read(file);
            assertThat(descriptor.schemaVersion()).as(file.toString()).isEqualTo(1);
            String directory = modulesRoot.relativize(file.getParent()).toString().replace('\\', '/');
            assertThat(found.put(descriptor.id(), directory)).as("duplicate id " + descriptor.id()).isNull();
            descriptors.put(descriptor.id(), descriptor);
        }

        assertThat(found).isEqualTo(new TreeMap<>(MODULES));
        // A descriptor that discovery cannot reach (under api/, beside no build file) is a mistake;
        // build output and source fixtures are not part of the layout.
        try (Stream<Path> all = Files.walk(modulesRoot)) {
            Set<Path> everyDescriptor = all
                    .filter(path -> path.getFileName().toString().equals("module.properties"))
                    .filter(path -> !modulesRoot.relativize(path).toString().matches("(.*/)?(build|src)/.*"))
                    .collect(java.util.stream.Collectors.toCollection(TreeSet::new));
            assertThat(everyDescriptor).isEqualTo(discovered);
        }
        for (ModuleDescriptor descriptor : descriptors.values()) {
            Stream.of(descriptor.strongRequirements(), descriptor.oneOfRequirements(),
                            descriptor.weakRequirements(), descriptor.conflicts())
                    .flatMap(java.util.Collection::stream)
                    .forEach(reference -> assertThat(MODULES).containsKey(reference));
        }
    }

    @Test
    void controlPlaneLayoutResolvesFromProjectDir() throws IOException {
        Path root = repositoryRoot();
        var matcher = PROJECT_DIR.matcher(Files.readString(root.resolve("settings.gradle")));
        Map<String, Path> dirs = new TreeMap<>();
        while (matcher.find()) {
            dirs.put(matcher.group(1), root.resolve(matcher.group(2)));
        }
        Path base = root.resolve("platform/control-plane");
        assertThat(dirs).containsEntry(":control-plane", base.resolve("app"))
                .containsEntry(":core-api", base.resolve("core/core-services/api"))
                .containsEntry(":execution-runtime", base.resolve("core/execution-runtime"))
                .containsEntry(":execution-runtime-api", base.resolve("core/execution-runtime/api"))
                .containsEntry(":core-services", base.resolve("core/core-services"));
        assertThat(dirs.get(":control-plane").resolve("Dockerfile")).isRegularFile();
        assertThat(dirs.get(":control-plane").resolve("Dockerfile.from-source")).isRegularFile();
    }

    @Test
    void structuralProjectsAreRegisteredBySettingsAndCarryNoDescriptor() throws IOException {
        Path root = repositoryRoot();
        String settings = Files.readString(root.resolve("settings.gradle"));
        Map<String, String> registered = new TreeMap<>();
        var matcher = PROJECT_DIR.matcher(settings);
        while (matcher.find()) {
            registered.put(matcher.group(1), matcher.group(2));
        }

        // verifyModuleContracts checks the resolved API project paths after Gradle evaluates settings.
        assertThat(registered).containsAllEntriesOf(PLATFORM_PROJECTS);
        assertThat(root.resolve("platform/modules/execution-runtime/build.gradle")).doesNotExist();
        assertThat(root.resolve("platform/control-plane/core/execution-runtime/build.gradle")).isRegularFile();
        assertThat(root.resolve("platform/control-plane/core/execution-runtime/api/build.gradle")).isRegularFile();

        var registeredPlatformApis = registered.keySet().stream()
                .filter(path -> path.endsWith("-api"))
                .toList();
        var expectedPlatformApis = PLATFORM_PROJECTS.keySet().stream()
                .filter(path -> path.endsWith("-api"))
                .toList();
        assertThat(registeredPlatformApis).containsExactlyInAnyOrderElementsOf(expectedPlatformApis);

        for (String directory : MODULES.values()) {
            Path module = root.resolve("platform/modules").resolve(directory);
            assertThat(module.resolve("module.properties")).as(directory).isRegularFile();
            var descriptor = new ModuleDescriptorReader().read(module.resolve("module.properties"));
            assertThat(Files.isRegularFile(module.resolve("cli.properties"))).isEqualTo(descriptor.cli());
            assertThat(isGradleProject(module.resolve("api"))).as(directory).isTrue();
            assertThat(module.resolve("api/module.properties")).as(directory).doesNotExist();
        }
        for (String directory : PLATFORM_PROJECTS.values()) {
            Path project = root.resolve(directory);
            assertThat(isGradleProject(project)).as(directory).isTrue();
            assertThat(project.resolve("module.properties")).as(directory).doesNotExist();
        }
        var libraries = java.util.List.of("protocol", "scheduler", "container-runtime", "forecasting-math");
        for (String name : libraries) {
            Path library = root.resolve("platform/libs").resolve(name);
            assertThat(library.resolve("cli")).doesNotExist();
            assertThat(library.resolve("cli.properties")).doesNotExist();
            requireJava(library, "api/src/main/java", "src/main/java", "tests/java");
        }
        for (String directory : Stream.concat(
                MODULES.values().stream().map(dir -> "platform/modules/" + dir),
                Stream.of("core-services", "execution-runtime", "metrics", "http")
                        .map(dir -> "platform/control-plane/core/" + dir)).toList()) {
            Path module = root.resolve(directory);
            requireJava(module, "src/main/java", "tests/java", "api/src/test/java");
            assertThat(module.resolve("cli")).isDirectory();
            if (Files.exists(module.resolve("module.properties")) && !Files.exists(module.resolve("cli.properties"))) {
                assertThat(module.resolve("cli/src")).doesNotExist();
            } else {
                requireJava(module, "cli/src/main/java", "cli/src/test/java");
            }
        }
    }

    private static void requireJava(Path owner, String... paths) throws IOException {
        for (String path : paths) {
            Path sources = owner.resolve(path);
            try (Stream<Path> files = Files.walk(sources)) {
                assertThat(files.anyMatch(file -> file.toString().endsWith(".java"))).as("%s", sources).isTrue();
            }
        }
    }

    @Test
    void deploymentProvidersHaveOneDefaultAndSymmetricConflicts() {
        Path modulesRoot = repositoryRoot().resolve("platform/modules");
        ModuleDescriptor k8s = read(modulesRoot, "k8s-deployment-provider");
        ModuleDescriptor container = read(modulesRoot, "container-deployment-provider");
        ModuleDescriptor containerd = read(modulesRoot, "containerd-deployment-provider");

        assertThat(k8s.defaultEnabled()).isTrue();
        assertThat(container.defaultEnabled()).isFalse();
        assertThat(containerd.defaultEnabled()).isFalse();
        assertThat(k8s.conflicts()).containsExactly("container-deployment-provider", "containerd-deployment-provider");
        assertThat(container.conflicts()).containsExactly("containerd-deployment-provider", "k8s-deployment-provider");
        assertThat(containerd.conflicts()).containsExactly("container-deployment-provider", "k8s-deployment-provider");
    }

    private static ModuleDescriptor read(Path modulesRoot, String id) {
        return new ModuleDescriptorReader().read(modulesRoot.resolve(MODULES.get(id)).resolve("module.properties"));
    }

    /**
     * The plugin's discovery rules: descend through containers (no build file), read a project's root
     * descriptor and stop there; skip build output, sources, hidden directories and links.
     */
    private static Set<Path> discoveredDescriptors(Path modulesRoot) throws IOException {
        Set<Path> files = new TreeSet<>();
        Files.walkFileTree(modulesRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName().toString();
                if (!dir.equals(modulesRoot)
                        && (name.startsWith(".") || name.equals("build") || name.equals("src"))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!isGradleProject(dir)) {
                    return FileVisitResult.CONTINUE;
                }
                if (Files.isRegularFile(dir.resolve("module.properties"))) {
                    files.add(dir.resolve("module.properties"));
                }
                return FileVisitResult.SKIP_SUBTREE;
            }
        });
        return files;
    }

    private static boolean isGradleProject(Path path) {
        return Files.isRegularFile(path.resolve("build.gradle"))
                || Files.isRegularFile(path.resolve("build.gradle.kts"));
    }

    private static Path repositoryRoot() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int i = 0; i < 4; i++) {
            if (Files.isDirectory(current.resolve("platform/modules"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root");
    }
}
