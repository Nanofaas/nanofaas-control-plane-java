package it.unimib.datai.nanofaas.controlplane;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ControlPlaneAutoConfigurationImportsTest {
    private static final Map<String, String> MODULE_CONFIGURATIONS = Map.ofEntries(
            Map.entry("async-queue", "it.unimib.datai.nanofaas.modules.asyncqueue.AsyncQueueConfiguration"),
            Map.entry("autoscaler", "it.unimib.datai.nanofaas.modules.autoscaler.AutoscalerConfiguration"),
            Map.entry("build-metadata", "it.unimib.datai.nanofaas.modules.buildmetadata.BuildMetadataConfiguration"),
            Map.entry("concurrency-control", "it.unimib.datai.nanofaas.modules.concurrencycontrol.ConcurrencyControlConfiguration"),
            Map.entry("container-deployment-provider", "it.unimib.datai.nanofaas.modules.containerdeploymentprovider.ContainerDeploymentProviderConfiguration"),
            Map.entry("containerd-deployment-provider", "it.unimib.datai.nanofaas.modules.containerddeploymentprovider.ContainerdDeploymentProviderConfiguration"),
            Map.entry("k8s-deployment-provider", "it.unimib.datai.nanofaas.modules.k8s.KubernetesDeploymentProviderConfiguration"),
            Map.entry("forecasting-wasm", "it.unimib.datai.nanofaas.modules.forecastingwasm.ForecastingWasmConfiguration"),
            Map.entry("forecasting", "it.unimib.datai.nanofaas.modules.forecasting.ForecastingConfiguration"),
            Map.entry("offload", "it.unimib.datai.nanofaas.modules.offload.OffloadConfiguration"),
            Map.entry("p2p-discovery", "it.unimib.datai.nanofaas.modules.p2pdiscovery.P2pConfiguration"),
            Map.entry("runtime-config", "it.unimib.datai.nanofaas.modules.runtimeconfig.RuntimeConfigConfiguration"),
            Map.entry("sync-queue", "it.unimib.datai.nanofaas.modules.syncqueue.SyncQueueConfiguration")
    );

    @Test
    void selectedModulesPublishSpringBootAutoConfigurations() {
        Set<String> selected = Arrays.stream(System.getProperty(
                        "nanofaas.selectedControlPlaneModules", "").split(","))
                .filter(module -> !module.isBlank())
                .collect(java.util.stream.Collectors.toSet());
        var candidates = ImportCandidates.load(
                AutoConfiguration.class, Thread.currentThread().getContextClassLoader()).getCandidates();

        // Integrations may have separate conditional entries. The primary configuration
        // of each bundled module must appear exactly once, and only when selected.
        MODULE_CONFIGURATIONS.forEach((module, configuration) -> {
            if (selected.contains(module)) {
                assertThat(candidates).as(module).containsOnlyOnce(configuration);
            } else {
                assertThat(candidates).as(module).doesNotContain(configuration);
            }
        });
        String bridge = "it.unimib.datai.nanofaas.modules.syncqueue.SyncQueueRuntimeConfigAutoConfiguration";
        if (selected.containsAll(Set.of("sync-queue", "runtime-config"))) {
            assertThat(candidates).containsOnlyOnce(bridge);
        } else {
            assertThat(candidates).doesNotContain(bridge);
        }
    }
}
