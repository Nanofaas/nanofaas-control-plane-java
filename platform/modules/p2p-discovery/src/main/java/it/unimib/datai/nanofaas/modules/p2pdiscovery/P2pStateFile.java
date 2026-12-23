package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import it.unimib.datai.nanofaas.common.persistence.AtomicFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** Loads the YAML file at boot and rewrites only its {@code state} section, atomically. */
public final class P2pStateFile implements P2pStateStore {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final Logger log = LoggerFactory.getLogger(P2pStateFile.class);
    // strict: a misspelled operator key is an error (warned, and the text backed up before any rewrite), not silence
    static final YAMLMapper YAML = YAMLMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    private final Path path;

    public P2pStateFile(Path path) {
        this.path = path;
    }

    /** Never throws: a missing, empty or corrupt file yields an empty model (and is left untouched). */
    @Override
    public P2pFile load() {
        try {
            return parse(readBounded());
        } catch (IOException | RuntimeException e) {
            log.warn("ignoring unreadable p2p state file {}: {}", path, e.toString());
            return new P2pFile(null, null);
        }
    }

    private byte[] readBounded() throws IOException {
        try {
            if (!Files.readAttributes(path, BasicFileAttributes.class).isRegularFile()) {
                throw new IOException("Expected a regular P2P state file");
            }
            try (var input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("P2P state exceeds 4 MiB");
                return bytes;
            }
        } catch (NoSuchFileException missing) {
            return new byte[0];
        }
    }

    private static P2pFile parse(byte[] bytes) {
        if (bytes.length == 0) return new P2pFile(null, null);
        P2pFile f = YAML.readValue(bytes, P2pFile.class);
        return f == null ? new P2pFile(null, null) : f;
    }

    /** The current file, or an empty model after copying an unparsable one aside so its text is not lost. */
    private P2pFile existingOrBackedUp() throws IOException {
        byte[] bytes = readBounded();
        try {
            return parse(bytes);
        } catch (RuntimeException e) {
            Path backup = freeBackupName();
            AtomicFile.createNew(backup, bytes);
            log.warn("p2p state file {} is unreadable ({}); original kept as {}", path, e.getMessage(), backup);
            return new P2pFile(null, null);
        }
    }

    /** {@code <file>.corrupt}, then {@code .corrupt.1}, ...: a second corruption never overwrites the first copy. */
    private Path freeBackupName() {
        Path candidate = path.resolveSibling(path.getFileName() + ".corrupt");
        for (int n = 1; Files.exists(candidate); n++) {
            candidate = path.resolveSibling(path.getFileName() + ".corrupt." + n);
        }
        return candidate;
    }

    /**
     * Deletes temporary files a killed process left next to the file; call at startup, before any save.
     * Only names {@link #saveState} itself creates ({@code <file>.~<digits>.tmp}) are touched: a prefix
     * match alone also caught the operator's files and those of another state path such as {@code <file>-peer}.
     */
    public void removeStaleTempFiles() {
        try {
            AtomicFile.removeStaleTempFiles(path);
        } catch (IOException e) {
            log.debug("could not clean temporary files next to {}: {}", path, e.getMessage());
        }
    }

    /** Preserve operator configuration and persist only the updated state. */
    @Override
    public synchronized void saveState(P2pFile.State state) {
        try {
            P2pFile out = new P2pFile(existingOrBackedUp().config(), state);
            byte[] bytes = YAML.writeValueAsBytes(out);
            if (bytes.length > MAX_BYTES) throw new IOException("P2P state exceeds 4 MiB");
            AtomicFile.replace(path, bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
