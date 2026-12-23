package it.unimib.datai.nanofaas.common.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class AtomicFileTest {
    @TempDir Path directory;

    @Test
    void exclusiveBackupIsPrivateAndNeverReplacesAnExistingFile() throws IOException {
        Path backup = directory.resolve("state.corrupt");
        AtomicFile.createNew(backup, "original".getBytes(UTF_8));
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> AtomicFile.createNew(backup, "other".getBytes(UTF_8)));
        assertEquals("original", Files.readString(backup));
        if (Files.getFileStore(directory).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(backup)));
        }
    }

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

    @Test
    void syncsEachNewDirectoryEntryBeforePublishingTheFile() {
        Path first = directory.resolve("first");
        Path second = first.resolve("second");
        Path target = second.resolve("state");
        var synced = new ArrayList<Path>();
        AtomicFile.replace(target, new byte[0], parent -> {
            assertEquals(parent.equals(second), Files.exists(target));
            synced.add(parent);
        });
        assertEquals(List.of(directory, first, second), synced);
        synced.clear();
        AtomicFile.replace(target, new byte[0], synced::add);
        assertEquals(List.of(second), synced);
    }

    @Test
    void ancestorSyncFailureStopsBeforePublication() {
        Path target = directory.resolve("new/state");
        IOException failure = new IOException("ancestor sync");
        var error = assertThrows(AtomicFile.NotCommitted.class, () ->
                AtomicFile.replace(target, new byte[0], ignored -> { throw failure; }));
        assertSame(failure, error.getCause());
        assertFalse(Files.exists(target));
    }

    @Test
    void deleteReportsUncertainOnlyAfterRemoval() throws IOException {
        Path file = Files.writeString(directory.resolve("state"), "value");
        assertThrows(AtomicFile.CommitUncertain.class, () ->
                AtomicFile.deleteIfExists(file, parent -> {
                    assertEquals(directory, parent);
                    assertFalse(Files.exists(file));
                    throw new IOException("sync failed");
                }));
        assertFalse(AtomicFile.deleteIfExists(file, ignored -> fail("no change")));
        assertThrows(AtomicFile.NotCommitted.class, () -> AtomicFile.deleteIfExists(directory));
        assertTrue(Files.isDirectory(directory));
    }
}
