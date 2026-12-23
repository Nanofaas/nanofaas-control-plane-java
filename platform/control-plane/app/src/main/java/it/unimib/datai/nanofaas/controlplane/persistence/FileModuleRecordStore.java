package it.unimib.datai.nanofaas.controlplane.persistence;

import it.unimib.datai.nanofaas.common.persistence.AtomicFile;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionCatalogProperties;
import it.unimib.datai.nanofaas.controlplaneapi.persistence.ModuleRecordStore;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.util.Objects.requireNonNull;

@Component
final class FileModuleRecordStore implements ModuleRecordStore {
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    private static final Pattern KEY = Pattern.compile("[a-z0-9][a-z0-9._-]{0,127}");
    private static final String SUFFIX = ".record";
    private final Path root;

    FileModuleRecordStore(FunctionCatalogProperties catalog) {
        Path path = catalog.path();
        root = path.resolveSibling(path.getFileName() + ".records");
    }

    // One writer per control plane keeps the capacity check and publication together.
    @Override
    public synchronized void put(String namespace, String key, byte[] value) throws IOException {
        if (value.length > MAX_RECORD_BYTES) {
            throw new IllegalArgumentException("Record exceeds " + MAX_RECORD_BYTES + " bytes");
        }
        Path file = record(namespace, key);
        if (!isRecord(file) && keys(requireNonNull(file.getParent())).size() >= MAX_RECORDS) {
            throw new IOException("Record limit reached for " + namespace);
        }
        AtomicFile.replace(file, value);
    }

    @Override
    public Optional<byte[]> get(String namespace, String key) throws IOException {
        Path file = record(namespace, key);
        if (!isRecord(file)) {
            return Optional.empty();
        }
        try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_RECORD_BYTES + 1);
            if (bytes.length > MAX_RECORD_BYTES) {
                throw new IOException("Oversized record " + file);
            }
            return Optional.of(bytes);
        } catch (NoSuchFileException removed) {
            return Optional.empty();
        }
    }

    @Override
    public synchronized boolean delete(String namespace, String key) throws IOException {
        Path file = record(namespace, key);
        return isRecord(file) && AtomicFile.deleteIfExists(file);
    }

    @Override
    public synchronized List<String> list(String namespace) throws IOException {
        return keys(directory(namespace)).stream().sorted().toList();
    }

    private Path directory(String namespace) throws IOException {
        if (!NAMESPACE.matcher(namespace).matches()) {
            throw new IllegalArgumentException("Invalid record namespace");
        }
        Path directory = root.resolve(namespace);
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(directory)) {
            throw new IOException("Symbolic link in record directory " + directory);
        }
        return directory;
    }

    private Path record(String namespace, String key) throws IOException {
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("Invalid record key");
        }
        return directory(namespace).resolve(key + SUFFIX);
    }

    private static boolean isRecord(Path file) throws IOException {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class, NOFOLLOW_LINKS).isRegularFile()) {
                throw new IOException("Expected a regular record file " + file);
            }
            return true;
        } catch (NoSuchFileException missing) {
            return false;
        }
    }

    private static List<String> keys(Path directory) throws IOException {
        var keys = new ArrayList<String>();
        try (var files = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
            for (Path file : files) {
                String name = requireNonNull(file.getFileName()).toString();
                String key = name.substring(0, name.length() - SUFFIX.length());
                if (KEY.matcher(key).matches() && isRecord(file)) {
                    if (keys.size() == MAX_RECORDS) {
                        throw new IOException("Too many records in " + directory);
                    }
                    keys.add(key);
                }
            }
        } catch (NoSuchFileException missing) {
            return List.of();
        } catch (DirectoryIteratorException failure) {
            throw failure.getCause();
        }
        return keys;
    }
}
