package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.controlplane.capacity.FunctionCapacityRegistry;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsageSource;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer;
import it.unimib.datai.nanofaas.metrics.MeterReadings;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Configuration;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import it.unimib.datai.nanofaas.metrics.MetricSampler;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.micrometer.metrics.actuate.endpoint.MetricsEndpoint;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.context.annotation.Bean;

import java.time.InstantSource;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * The recent past of the metrics named in {@code nanofaas.metrics.keep}, and the CPU and memory of
 * the functions, which are read only for someone who sees them.
 */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class MetricHistoryConfiguration {
    @Bean
    MetricHistory metricHistory() {
        return new MetricHistory();
    }

    /** Takes no function lock: one is held for as long as a deployment takes. */
    @Bean
    MeterReadings metricReadings(MeterRegistry registry, FunctionCatalogView functions,
                                 FunctionCapacityRegistry generations) {
        return new MeterReadings(registry, () -> {
            var found = new HashMap<String, Long>();
            for (RegisteredFunction function : functions.listRegistered()) {
                var generation = generations.activeGeneration(function.name());
                if (generation != null) {
                    found.put(function.name(), generation.id());
                }
            }
            return found;
        });
    }

    @Bean
    static MetricProducer functionUsageMetrics() {
        return FunctionUsageProducer.declarations();
    }

    @Bean
    FunctionUsageProducer functionUsageProducer(MeterRegistry registry, FunctionCatalogView functions,
                                                ObjectProvider<ManagedDeploymentProvider> providers) {
        var sources = new HashMap<String, FunctionUsageSource>();
        providers.forEach(provider -> {
            if (provider instanceof FunctionUsageSource source) {
                sources.put(provider.backendId(), source);
            }
        });
        return new FunctionUsageProducer(registry, functions, sources);
    }

    /** Always there, because a native executable fixes its beans when it is built; idle when nobody reads. */
    @Bean
    MetricSampler metricSampler(MetricHistory history, MetricHistoryProperties settings, MeterReadings metrics,
                                MetricSelection selection, FunctionUsageProducer usage,
                                ObjectProvider<ManagedDeploymentProvider> providers,
                                ObjectProvider<PrometheusScrapeEndpoint> prometheus, ObjectProvider<MetricsEndpoint> meters,
                                FunctionCatalogView functions, FunctionCapacityRegistry generations) {
        var kept = new HashSet<>(settings.keep());
        kept.removeAll(FunctionUsageProducer.NAMES);
        boolean exposed = prometheus.stream().findAny().isPresent() || meters.stream().findAny().isPresent();
        boolean readUsage = providers.stream().findAny().isPresent()
                && usageHasReaders(selection, exposed, settings.keep());
        var timer = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("metrics-history").factory());
        var sampler = new MetricSampler(InstantSource.system(), timer, history,
                () -> kept.isEmpty() ? Map.of() : metrics.read(kept),
                () -> readUsage ? keptUsage(usage, settings.keep()) : Map.of(),
                () -> configurations(functions, generations));
        if (!kept.isEmpty() || readUsage) {
            sampler.start();
        }
        return sampler;
    }

    /**
     * Each reading costs a call to the backend for every function.
     *
     * @param exposed whether an endpoint gives what the profile shows
     */
    static boolean usageHasReaders(MetricSelection selection, boolean exposed, Set<String> keep) {
        return FunctionUsageProducer.NAMES.stream()
                .anyMatch(name -> keep.contains(name) || exposed && selection.shown(name, true));
    }

    private static Map<Series, Sample> keptUsage(FunctionUsageProducer usage, Set<String> keep) {
        var samples = usage.read();
        samples.keySet().removeIf(series -> !keep.contains(series.name()));
        return samples;
    }

    /** Takes no function lock: one is held for as long as a deployment takes. */
    static Map<String, Configuration> configurations(FunctionCatalogView functions,
                                                             FunctionCapacityRegistry generations) {
        var found = new HashMap<String, Configuration>();
        for (RegisteredFunction function : functions.listRegistered()) {
            var generation = generations.activeGeneration(function.name());
            if (generation != null) {
                var spec = function.effectiveSpec();
                var limits = spec.resources() == null ? null : spec.resources().limits();
                var scaling = spec.scalingConfig();
                var settings = Arrays.asList(spec.image(), spec.env(), spec.concurrency(),
                        scaling == null ? null : scaling.concurrencyControl());
                found.put(function.name(), new Configuration(generation.id(),
                        limits == null ? null : limits.cpu(), limits == null ? null : limits.memoryMiB(), settings));
            }
        }
        return found;
    }
}
