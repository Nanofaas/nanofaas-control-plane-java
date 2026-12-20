package it.unimib.datai.nanofaas.common.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class AtomicFileTest {
    @TempDir Path directory;

    @Test
    void rejectsFilesystemRootBeforeCreatingATemporaryFile() {
        var failure = assertThrows(AtomicFile.NotCommitted.class, () ->
                AtomicFile.replace(directory.toAbsolutePath().getRoot(), new byte[0]));
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @Test
    void failedRenamePreservesTargetAndRemovesSyncedTemporaryFile() throws IOException {
        Path target = Files.createDirectory(directory.resolve("state"));
        Path original = Files.writeString(target.resolve("keep"), "old");
        assertThrows(AtomicFile.NotCommitted.class, () ->
                AtomicFile.replace(target, "new".getBytes(UTF_8), ignored -> fail("no rename")));
        assertEquals("old", Files.readString(original));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(target), files.toList());
        }
    }

    @Test
    void directorySyncFailureReportsVisibleButUncertainReplacement() throws IOException {
        Path target = Files.writeString(directory.resolve("state"), "old");
        IOException failure = new IOException("sync failed");
        var error = assertThrows(AtomicFile.CommitUncertain.class, () ->
                AtomicFile.replace(target, "new".getBytes(UTF_8), parent -> {
                    assertEquals(directory, parent);
                    assertEquals("new", Files.readString(target));
                    throw failure;
                }));
        assertSame(failure, error.getCause());
        assertEquals("new", Files.readString(target));
    }
}
