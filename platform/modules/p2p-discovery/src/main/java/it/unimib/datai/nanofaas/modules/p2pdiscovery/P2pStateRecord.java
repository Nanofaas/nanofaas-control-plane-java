package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import it.unimib.datai.nanofaas.controlplaneapi.persistence.ModuleRecordStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;

/** Operator settings remain in application configuration. Only node state belongs in this record. */
record P2pStateRecord(ModuleRecordStore records, String key) implements P2pStateStore {
    private static final String SPACE = "p2p-discovery";

    @Override
    public P2pFile load() {
        try {
            var bytes = records.get(SPACE, key);
            if (bytes.isEmpty()) return new P2pFile(null, null);
            // Do not generate a new identity over an unreadable record.
            var state = P2pStateFile.YAML.readValue(bytes.get(), P2pFile.State.class);
            return new P2pFile(null, Objects.requireNonNull(state, "Empty P2P state record"));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read P2P state record " + key, e);
        }
    }

    @Override
    public void saveState(P2pFile.State state) {
        try {
            records.put(SPACE, key, P2pStateFile.YAML.writeValueAsBytes(state));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot save P2P state record " + key, e);
        }
    }
}
