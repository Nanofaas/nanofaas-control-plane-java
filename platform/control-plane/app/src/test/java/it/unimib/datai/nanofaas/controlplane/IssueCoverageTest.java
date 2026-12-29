package it.unimib.datai.nanofaas.controlplane;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IssueCoverageTest {
    @Test
    void issue001StructureExists() {
        Path root = repoRoot();
        assertTrue(Files.isDirectory(root.resolve("platform/control-plane")));
        assertFalse(Files.exists(root.resolve("platform/function-runtime")));
        assertTrue(Files.isDirectory(root.resolve("platform/libs/protocol")));
    }

    @Test
    void issue002BuildConfigExists() {
        Path root = repoRoot();
        assertTrue(Files.exists(root.resolve("build.gradle")));
        assertTrue(Files.exists(root.resolve("gradle.properties")));
    }

    @Test
    void issue003DockerfilesExist() {
        Path root = repoRoot();
        assertTrue(Files.exists(root.resolve("platform/control-plane/app/Dockerfile")));
    }

    @Test
    void issue004JavaOwnsPackagingOnly() {
        Path root = repoRoot();
        assertTrue(Files.isRegularFile(root.resolve("packaging/Dockerfile.jvm")));
        assertTrue(Files.isRegularFile(root.resolve("packaging/Dockerfile.native")));
        assertFalse(Files.exists(root.resolve("deploy")));
    }

    @Test
    void issue005OpenApiExists() {
        assertTrue(Files.exists(repoRoot().resolve("platform/control-plane/core/http/api/openapi/core.yaml")));
    }

    private Path repoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("settings.gradle"))) {
            current = current.getParent();
        }
        return current == null ? Path.of("") : current;
    }
}
