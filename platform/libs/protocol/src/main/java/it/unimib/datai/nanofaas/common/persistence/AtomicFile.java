package it.unimib.datai.nanofaas.common.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.regex.Pattern;

/** Durable file updates. Rename and unlink are the visibility boundaries. */
public final class AtomicFile {
    private AtomicFile() {}

    public static final class NotCommitted extends IllegalStateException {
        private NotCommitted(Path file, Throwable cause) {
            super("Cannot update " + file, cause);
        }
    }

    public static final class CommitUncertain extends IllegalStateException {
        private CommitUncertain(Path file, Throwable cause) {
            super("Updated " + file + " but could not sync its directory", cause);
        }
    }

    @FunctionalInterface
    interface DirectorySync {
        void sync(Path directory) throws IOException;
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void createPrivateDirectories(Path directory, boolean posix, DirectorySync sync) throws IOException {
        if (Files.isDirectory(directory)) {
            return;
        }
        Path parent = directory.getParent();
        if (parent == null) {
            throw new IOException("Missing filesystem root " + directory);
        }
        createPrivateDirectories(parent, posix, sync);
        try {
            if (posix) {
                Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
            } else {
                Files.createDirectory(directory);
            }
        } catch (FileAlreadyExistsException concurrentCreation) {
            if (!Files.isDirectory(directory)) {
                throw concurrentCreation;
            }
        }
        sync.sync(parent);
    }

    public static void replace(Path file, byte[] bytes) {
        replace(file, bytes, AtomicFile::syncDirectory);
    }

    static void replace(Path file, byte[] bytes, DirectorySync sync) {
        Path target = file.toAbsolutePath();
        Path parent = target.getParent();
        Path temporary = null;
        try {
            if (parent == null) {
                throw new IOException("Cannot replace a filesystem root");
            }
            boolean posix = Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null;
            createPrivateDirectories(parent, posix, sync);
            if (posix) {
                temporary = Files.createTempFile(parent, prefix(target), ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                temporary = Files.createTempFile(parent, prefix(target), ".tmp");
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeAndSync(channel, bytes);
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException failure) {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw new NotCommitted(file, failure);
        }
        syncAfterUpdate(file, parent, sync);
    }

    private static void writeAndSync(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) {
            channel.write(buffer);
        }
        channel.force(true);
    }

    /** Exclusive backup in an existing directory. Keep the source until this returns. */
    public static void createNew(Path backup, byte[] bytes) throws IOException {
        var options = Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW);
        var parent = backup.toAbsolutePath().getParent();
        if (parent == null) throw new IOException("Cannot back up to a filesystem root");
        var file = Files.getFileAttributeView(parent, PosixFileAttributeView.class) == null
                ? FileChannel.open(backup, options)
                : FileChannel.open(backup, options, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rw-------")));
        try (file) {
            writeAndSync(file, bytes);
        } catch (IOException | RuntimeException failure) {
            try {
                Files.deleteIfExists(backup);
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        syncDirectory(parent);
    }

    /** Returns false for a missing file. A failed sync after deletion is a CommitUncertain. */
    public static boolean deleteIfExists(Path file) {
        return deleteIfExists(file, AtomicFile::syncDirectory);
    }

    static boolean deleteIfExists(Path file, DirectorySync sync) {
        Path target = file.toAbsolutePath();
        try {
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Refusing to delete directory " + file);
            }
            if (!Files.deleteIfExists(target)) {
                return false;
            }
        } catch (IOException | RuntimeException failure) {
            throw new NotCommitted(file, failure);
        }
        syncAfterUpdate(file, target.getParent(), sync);
        return true;
    }

    private static void syncAfterUpdate(Path file, Path parent, DirectorySync sync) {
        try {
            sync.sync(parent);
        } catch (IOException | RuntimeException failure) {
            throw new CommitUncertain(file, failure);
        }
    }

    private static String prefix(Path file) {
        return file.getFileName() + ".~";
    }

    /** Only call before starting writers for this path. */
    public static void removeStaleTempFiles(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            return;
        }
        Pattern owned = Pattern.compile(Pattern.quote(prefix(file)) + "\\d+\\.tmp");
        try (var stale = Files.newDirectoryStream(parent, path -> {
            Path name = path.getFileName();
            return name != null && owned.matcher(name.toString()).matches();
        })) {
            for (Path path : stale) {
                Files.deleteIfExists(path);
            }
        }
    }
}
