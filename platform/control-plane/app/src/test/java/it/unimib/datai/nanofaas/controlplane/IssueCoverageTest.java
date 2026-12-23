package it.unimib.datai.nanofaas.controlplane;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IssueCoverageTest {
    @Test
    void issue001_structureExists() {
        Path root = repoRoot();
        assertTrue(Files.isDirectory(root.resolve("platform/control-plane")));
        assertFalse(Files.exists(root.resolve("platform/function-runtime")));
        assertTrue(Files.isDirectory(root.resolve("shared/java/common")));
    }

    @Test
    void issue002_buildConfigExists() {
        Path root = repoRoot();
        assertTrue(Files.exists(root.resolve("build.gradle")));
        assertTrue(Files.exists(root.resolve("gradle.properties")));
    }

    @Test
    void issue003_dockerfilesExist() {
        Path root = repoRoot();
        assertTrue(Files.exists(root.resolve("platform/control-plane/app/Dockerfile")));
    }

    @Test
    void issue004_javaOwnsPackagingOnly() {
        Path root = repoRoot();
        assertTrue(Files.isRegularFile(root.resolve("packaging/Dockerfile.jvm")));
        assertTrue(Files.isRegularFile(root.resolve("packaging/Dockerfile.native")));
        assertFalse(Files.exists(root.resolve("deploy")));
    }

    @Test
    void issue005_openApiExists() {
        assertTrue(Files.exists(repoRoot().resolve("openapi/core.yaml")));
    }

    private Path repoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("settings.gradle"))) {
            current = current.getParent();
        }
        return current == null ? Path.of("") : current;
    }
}
