package it.unimib.datai.nanofaas.common.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.regex.Pattern;

/** Durable same-directory replacement. A successful rename is the visibility boundary. */
public final class AtomicFile {
    private AtomicFile() {}

    public static final class NotCommitted extends IllegalStateException {
        private NotCommitted(Path file, Throwable cause) {
            super("Cannot replace " + file, cause);
        }
    }

    public static final class CommitUncertain extends IllegalStateException {
        private CommitUncertain(Path file, Throwable cause) {
            super("Replaced " + file + " but could not sync its directory", cause);
        }
    }

    @FunctionalInterface
    interface DirectorySync {
        void sync(Path directory) throws IOException;
    }

    public static void replace(Path file, byte[] bytes) {
        replace(file, bytes, directory -> {
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        });
    }

    static void replace(Path file, byte[] bytes, DirectorySync sync) {
        Path target = file.toAbsolutePath();
        Path parent = target.getParent();
        Path temporary = null;
        try {
            if (parent == null) {
                throw new IOException("Cannot replace a filesystem root");
            }
            if (Files.getFileAttributeView(parent, PosixFileAttributeView.class) != null) {
                Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(
                        PosixFilePermissions.fromString("rwx------")));
                temporary = Files.createTempFile(parent, prefix(target), ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            } else {
                Files.createDirectories(parent);
                temporary = Files.createTempFile(parent, prefix(target), ".tmp");
            }
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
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
