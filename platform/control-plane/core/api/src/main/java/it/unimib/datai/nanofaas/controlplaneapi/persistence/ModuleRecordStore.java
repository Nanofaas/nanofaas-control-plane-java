package it.unimib.datai.nanofaas.controlplaneapi.persistence;

import it.unimib.datai.nanofaas.common.persistence.AtomicFile;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Blocking storage for small records on one control plane. Each module owns a namespace.
 * Names start with a lowercase ASCII letter or digit and may also contain '-' and '_'.
 * Namespaces allow 64 characters. Keys allow 128 characters and may also contain dots.
 *
 * <p>Each update is atomic for one key. Validation, capacity and I/O checks precede publication.
 * {@link AtomicFile.NotCommitted} leaves the previous value intact. After
 * {@link AtomicFile.CommitUncertain} the change is visible but durability is unknown.
 * Read the key before deciding whether to retry.
 */
public interface ModuleRecordStore {
    int MAX_RECORD_BYTES = 1 << 20;
    int MAX_RECORDS = 1024;

    /** Insert or replace. Replacements remain possible at the per-namespace record limit. */
    void put(String namespace, String key, byte[] value) throws IOException;

    /** A missing key yields an empty optional. An empty value is a present record. */
    Optional<byte[]> get(String namespace, String key) throws IOException;

    /** Return true if a record was removed. */
    boolean delete(String namespace, String key) throws IOException;

    /** Return the keys in ascending order, without reading the values. */
    List<String> list(String namespace) throws IOException;
}
