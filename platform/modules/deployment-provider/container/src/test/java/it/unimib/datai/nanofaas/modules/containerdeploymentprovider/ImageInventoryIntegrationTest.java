package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventory;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ImageInventoryIntegrationTest {
    // A cold CLI can take several seconds even when the daemon is already healthy.
    private static final Duration ENGINE_TIMEOUT = Duration.ofSeconds(15);

    @Test void javaAndCliReadTheRealEngineInventory() throws Exception {
        try (var client = ContainerDeploymentProviderConfiguration.createDockerClient()) {
            boolean available;
            try { client.pingCmd().exec(); available = true; }
            catch (RuntimeException e) { available = false; }
            assumeTrue(available, "Docker engine unavailable");
            var images = client.listImagesCmd().withShowAll(true).exec();
            assumeTrue(!images.isEmpty(), "Needs an existing image to create a test-owned alias");
            String id = images.getFirst().getId();
            String tag = UUID.randomUUID().toString();
            String repository = "nanofaas-p2p-inventory-test";
            String alias = repository + ":" + tag;
            client.tagImageCmd(id, repository, tag).exec();
            try {
                assertAlias("Docker Java", new DockerImageInventorySource(client)
                        .snapshot(ENGINE_TIMEOUT, 5000), alias, id);
                assertAlias("Docker CLI", new CliImageInventorySource("docker", new ImageInventoryCommand())
                        .snapshot(ENGINE_TIMEOUT, 5000), alias, id);
            } finally {
                // Remove the unique test-owned alias only; the original image remains registered.
                client.removeImageCmd(alias).exec();
            }
        }
    }

    private static void assertAlias(String source, ImageInventory inventory, String alias, String id) {
        assertThat(inventory.status()).as("%s inventory (reason %s)", source, inventory.reasonCode())
                .isEqualTo(ImageInventory.Status.AVAILABLE);
        // Keep unrelated local images out of assertion failures.
        var match = inventory.entries().stream().filter(entry -> entry.references().contains(alias)).findFirst();
        assertThat(match.isPresent()).as("%s inventory missing test alias %s", source, alias).isTrue();
        assertThat(match.orElseThrow().imageId()).as("%s image ID for %s", source, alias).isEqualTo(id);
    }

    @Test void reportsBackendFailureBeforeLookingForTheAlias() {
        var unavailable = new ImageInventory("container-local", "local-engine", Instant.now(),
                ImageInventory.Status.UNAVAILABLE, "BACKEND_ERROR", List.of());
        assertThatThrownBy(() -> assertAlias("Docker CLI", unavailable, "test:owned", "id"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("Docker CLI")
                .hasMessageContaining("BACKEND_ERROR").hasMessageNotContaining("missing test alias");
    }

    @Test void missingAliasFailsEvenWhenAnotherTagPointsToTheExpectedImage() {
        var inventory = new ImageInventory("container-local", "local-engine", Instant.now(),
                ImageInventory.Status.AVAILABLE, null,
                List.of(new ImageInventory.Entry(null, List.of("unrelated:private"), null, "id")));
        assertThatThrownBy(() -> assertAlias("Docker CLI", inventory, "test:owned", "id"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("missing test alias test:owned")
                .hasMessageNotContaining("unrelated:private");
    }
}
