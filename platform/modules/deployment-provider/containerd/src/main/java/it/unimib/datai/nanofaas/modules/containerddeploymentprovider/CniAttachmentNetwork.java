package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import io.nanofaas.containerd.NetworkAttachment;
import io.nanofaas.containerd.spi.ContainerNetwork;
import it.unimib.datai.nanofaas.controlplaneapi.persistence.ModuleRecordStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The client serializes each attachment ID and journals the ADD result and pending DEL. */
final class CniAttachmentNetwork implements ContainerNetwork {
    private static final String SPACE = "containerd-deployment-provider";
    private final ContainerNetwork network;
    private final ModuleRecordStore records;
    private final String owner;

    CniAttachmentNetwork(ContainerNetwork network, ModuleRecordStore records, ContainerdProperties properties) {
        this.network = network;
        this.records = records;
        owner = String.join("\0", properties.socketPath(), properties.namespace(),
                properties.cniCacheDirectory().toString());
    }

    @Override
    public NetworkAttachment attach(String id, String name, int pid) {
        try {
            if (records.get(SPACE, id).isPresent()) {
                throw new IllegalStateException("CNI attachment already recorded for " + id);
            }
            records.put(SPACE, id, identity(id, name));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot record CNI attachment " + id, e);
        }
        // On failed ADD the client calls detach, including during restart recovery.
        return network.attach(id, name, pid);
    }

    @Override
    public void detach(String id, String name, int pid) {
        try {
            var recorded = records.get(SPACE, id);
            if (recorded.isPresent() && !Arrays.equals(recorded.get(), identity(id, name))) {
                throw new IllegalStateException("CNI attachment identity mismatch for " + id);
            }
            // Pre-upgrade journals have no module record. The library still owns their cleanup.
            network.detach(id, name, pid);
            if (recorded.isPresent()) {
                records.delete(SPACE, id);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot reconcile CNI attachment " + id, e);
        }
    }

    private byte[] identity(String id, String name) {
        return String.join("\0", owner, id, name).getBytes(StandardCharsets.UTF_8);
    }
}
