package it.unimib.datai.nanofaas.controlplane.config;

import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Configuration;
import it.unimib.datai.nanofaas.metrics.MetricSampler;
import it.unimib.datai.nanofaas.metrics.PrometheusExport;
import org.springframework.context.annotation.Bean;

import java.time.InstantSource;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** The recent past of the metrics named in {@code nanofaas.metrics.keep}. */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class MetricHistoryConfiguration {
    static final String THREAD = "metrics-history";

    @Bean
    MetricHistory metricHistory() {
        return new MetricHistory();
    }

    /** Always there, because a native executable fixes its beans when it is built; idle with nothing to keep. */
    @Bean
    MetricSampler metricSampler(MetricHistory history, MetricHistoryProperties settings, PrometheusExport metrics,
                                FunctionCatalogView functions, FunctionCapacityRegistry generations) {
        var timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name(THREAD).factory());
        var sampler = new MetricSampler(InstantSource.system(), timer, history,
                () -> metrics.read(settings.keep()), () -> configurations(functions, generations));
        if (!settings.keep().isEmpty()) {
            sampler.start();
        }
        return sampler;
    }

    /** Takes no function lock: one is held for as long as a deployment takes. */
    private static Map<String, Configuration> configurations(FunctionCatalogView functions,
                                                             FunctionCapacityRegistry generations) {
        var found = new HashMap<String, Configuration>();
        for (RegisteredFunction function : functions.listRegistered()) {
            var generation = generations.activeGeneration(function.name());
            if (generation != null) {
                var resources = function.effectiveSpec().resources();
                var limits = resources == null ? null : resources.limits();
                found.put(function.name(), new Configuration(generation.id(),
                        limits == null ? null : limits.cpu(), limits == null ? null : limits.memoryMiB()));
            }
        }
        return found;
    }
}
