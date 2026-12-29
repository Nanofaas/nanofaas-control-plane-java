package it.unimib.datai.nanofaas.modules.k8s;

import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.client.KubernetesClient;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventory;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventorySource;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Node.status is the kubelet's last reported cache, not an authoritative registry listing. */
final class KubernetesImageInventorySource implements ImageInventorySource {
    private final KubernetesClient client;
    KubernetesImageInventorySource(KubernetesClient client) { this.client = client; }
    @Override public ImageInventory snapshot(Duration timeout, int maxEntries) {
        try {
            List<ImageInventory.Entry> entries = new ArrayList<>();
            String next = null;
            long deadline = System.nanoTime() + timeout.toNanos();
            do {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) return unavailable("TIMEOUT");
                var nodes = client.nodes().list(new io.fabric8.kubernetes.api.model.ListOptionsBuilder()
                        .withLimit(100L).withContinue(next).build());
                for (var node : nodes.getItems()) {
                    if (!addImages(node, entries, maxEntries)) return unavailable("LIMIT_EXCEEDED");
                }
                next = nodes.getMetadata() == null ? null : nodes.getMetadata().getContinue();
            } while (next != null && !next.isBlank());
            return new ImageInventory("k8s", "kubernetes-node-status", Instant.now(),
                    ImageInventory.Status.PARTIAL, "SOURCE_AGE_UNKNOWN", entries);
        } catch (RuntimeException _) { return unavailable("BACKEND_ERROR"); }
    }
    /** Whether they all fit in {@code maxEntries}. */
    private static boolean addImages(Node node, List<ImageInventory.Entry> entries, int maxEntries) {
        if (node.getStatus() == null || node.getStatus().getImages() == null) return true;
        for (var image : node.getStatus().getImages()) {
            // A record with no names adds no entry, so it cannot exceed the limit (#320).
            if (image.getNames() == null || image.getNames().isEmpty()) continue;
            if (entries.size() >= maxEntries) return false;
            entries.add(new ImageInventory.Entry(node.getMetadata().getName(),
                    image.getNames().stream().distinct().toList(), null, null));
        }
        return true;
    }
    private static ImageInventory unavailable(String reason) {
        return new ImageInventory("k8s", "kubernetes-node-status", Instant.now(),
                ImageInventory.Status.UNAVAILABLE, reason, List.of());
    }
}
