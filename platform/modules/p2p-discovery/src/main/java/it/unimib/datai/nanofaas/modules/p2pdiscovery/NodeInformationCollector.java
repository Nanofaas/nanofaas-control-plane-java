package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventory;
import it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventorySource;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;
import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import static it.unimib.datai.nanofaas.modules.p2pdiscovery.NodeInformation.*;

/** Reads existing local observations; scheduling and publication decisions belong to the exchange. */
public final class NodeInformationCollector {
    public record EnvironmentMemory(long totalBytes, long freeBytes) {}
    private static final String ENVIRONMENT_CPU = "system_cpu_usage";
    private static final String PROCESS_CPU = "process_cpu_usage";
    private static final String HEAP_USED = "jvm_memory_used_bytes";
    private static final String HEAP_MAX = "jvm_memory_max_bytes";
    static final Set<String> READS = Set.of(ENVIRONMENT_CPU, PROCESS_CPU, HEAP_USED, HEAP_MAX);
    private final FunctionCatalogView catalog;
    private final WorkloadMetricsSource workloads;
    private final ImageInventorySource images;
    private final MetricReadings readings;
    private final Clock clock;
    private final Supplier<EnvironmentMemory> memory;

    public NodeInformationCollector(FunctionCatalogView catalog, WorkloadMetricsSource workloads,
                                    ImageInventorySource images, MetricReadings readings, Clock clock,
                                    Supplier<EnvironmentMemory> memory) {
        this.catalog = catalog; this.workloads = workloads; this.images = images;
        this.readings = readings; this.clock = clock; this.memory = memory;
    }

    static EnvironmentMemory visibleMemory() {
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            return new EnvironmentMemory(os.getTotalMemorySize(), os.getFreeMemorySize());
        }
        return new EnvironmentMemory(-1, -1);
    }

    public Category<List<FunctionInfo>> collectFunctions() {
        if (catalog == null) return Category.unavailable("NO_CATALOG");
        var registered = catalog.listRegistered();
        if (registered.size() > NodeInformationCodec.MAX_ENTRIES) return Category.unavailable("LIMIT_EXCEEDED");
        List<FunctionInfo> data = registered.stream().map(f -> new FunctionInfo(f.name(),
                f.deploymentMetadata().effectiveExecutionMode().name(), f.spec().image(),
                f.deploymentMetadata().deploymentBackend())).sorted(Comparator.comparing(FunctionInfo::name)).toList();
        return new Category<>(Status.AVAILABLE, clock.instant(), "function-catalog", "local-node", null, data, 0);
    }

    public Category<ImageInventory> collectImages(Duration timeout) {
        if (images == null) return Category.unavailable("NO_PROVIDER");
        ImageInventory inventory = images.snapshot(timeout, NodeInformationCodec.MAX_ENTRIES);
        if (inventory.status() == ImageInventory.Status.UNAVAILABLE) return Category.unavailable(inventory.reasonCode());
        return new Category<>(inventory.status() == ImageInventory.Status.PARTIAL ? Status.PARTIAL : Status.AVAILABLE,
                inventory.collectedAt(), inventory.backend(), inventory.scope(), inventory.reasonCode(), inventory, 0);
    }

    public Category<ResourceInfo> collectResources() {
        MetricReading reading = readings.now(READS);
        Double environmentCpu = ratio(reading, ENVIRONMENT_CPU);
        Double processCpu = ratio(reading, PROCESS_CPU);
        Long heapUsed = heap(reading, HEAP_USED);
        Long heapMax = heap(reading, HEAP_MAX);
        Long total = null;
        Long used = null;
        try {
            EnvironmentMemory m = memory.get();
            if (m.totalBytes() >= 0 && m.freeBytes() >= 0 && m.freeBytes() <= m.totalBytes()) {
                total = m.totalBytes(); used = m.totalBytes() - m.freeBytes();
            }
        } catch (RuntimeException _) { /* unsupported observation, not a synthetic zero */ }
        List<FunctionLoad> load = List.of();
        boolean loadAvailable = catalog != null && workloads != null;
        if (loadAvailable) {
            var registered = catalog.listRegistered();
            if (registered.size() > NodeInformationCodec.MAX_ENTRIES) return Category.unavailable("LIMIT_EXCEEDED");
            load = registered.stream().map(f -> new FunctionLoad(f.name(), workloads.queueDepth(f.name()),
                    workloads.inFlight(f.name()), workloads.effectiveConcurrency(f.name()),
                    workloads.dispatchableBacklog(f.name()))).sorted(Comparator.comparing(FunctionLoad::name)).toList();
        }
        if (environmentCpu == null && processCpu == null && heapUsed == null && heapMax == null
                && total == null && !loadAvailable) return Category.unavailable("NO_MEASUREMENTS");
        boolean complete = environmentCpu != null && processCpu != null && heapUsed != null && heapMax != null
                && total != null && loadAvailable;
        return new Category<>(complete ? Status.AVAILABLE : Status.PARTIAL, clock.instant(),
                "micrometer-and-platform-management", "control-plane-visible-environment;control-plane-process;jvm-heap;nanofaas-workload",
                complete ? null : "MISSING_MEASUREMENTS",
                new ResourceInfo(environmentCpu, used, total, processCpu, heapUsed, heapMax, load), 0);
    }

    private static Double ratio(MetricReading reading, String name) {
        double value = reading.sum(name, Map.of()).orElse(-1);
        return value >= 0 && value <= 1 ? value : null;
    }

    private static Long heap(MetricReading reading, String name) {
        double value = reading.sum(name, Map.of("area", "heap")).orElse(-1);
        return value >= 0 && value <= Long.MAX_VALUE ? (long) value : null;
    }
}
