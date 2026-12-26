package it.unimib.datai.nanofaas.modules.syncqueue;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulingStrategy;
import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.modules.syncqueue.admission.SyncQueueAdmissionConfiguration;
import it.unimib.datai.nanofaas.modules.syncqueue.config.SyncQueueProperties;
import it.unimib.datai.nanofaas.modules.syncqueue.sync.SyncQueueMetrics;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueDepth;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueEngineSettings;
import it.unimib.datai.nanofaas.syncqueueapi.SyncQueueRuntimeDefaults;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

import java.util.List;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;

/** Publishes sync queue policy, configuration and module metrics. */
@AutoConfiguration
@EnableConfigurationProperties(SyncQueueProperties.class)
@Import(SyncQueueAdmissionConfiguration.class)
public class SyncQueueConfiguration {

    @Bean
    SchedulingStrategy sharedQueueStrategy() {
        return new SharedQueueSchedulingStrategy();
    }

    @Bean("mutableSyncQueueConfigSource")
    @Primary
    MutableSyncQueueConfigSource syncQueueConfigSource(SyncQueueProperties props) {
        return new MutableSyncQueueConfigSource(props);
    }

    @Bean
    @Primary
    SyncQueueRuntimeDefaults moduleSyncQueueRuntimeDefaults(SyncQueueProperties props) {
        return props.runtimeDefaults();
    }

    @Bean
    SyncQueueEngineSettings syncQueueEngineSettings(SyncQueueProperties props) {
        return new SyncQueueEngineSettings(props.maxDepth(), props.throughputWindow(), props.perFunctionMinSamples());
    }

    /** The whole queue is in every profile; one series per function only in the detailed ones. */
    @Bean
    static MetricProducer syncQueueMetricLevels() {
        return () -> List.of(
                MetricDeclaration.of("sync_queue_depth", BASIC),
                MetricDeclaration.of("sync_queue_capacity", BASIC),
                MetricDeclaration.perFunction("sync_queue_depth", ADVANCED),
                MetricDeclaration.perFunction("sync_queue_capacity", ADVANCED),
                MetricDeclaration.of("sync_queue_admitted_total", ADVANCED),
                MetricDeclaration.of("sync_queue_rejected_total", ADVANCED),
                MetricDeclaration.of("sync_queue_rejected_by_reason_total", ADVANCED));
    }

    @Bean
    SyncQueueMetrics syncQueueMetrics(MeterRegistry registry, SyncQueueDepth depth, SyncQueueProperties props) {
        Gauge.builder("sync_queue_capacity", props, SyncQueueProperties::maxDepth)
                .tag("function", "").register(registry);
        return new SyncQueueMetrics(registry, depth::total, depth::forFunction);
    }

    /** Registers/retires this module's own admission counters alongside every other per-function
     * resource; independent of {@code SchedulerConfiguration}'s own
     * {@code FunctionRegistrationListener} — {@code FunctionService} notifies every listener
     * bean, so both run on every register/remove without needing to know about each other. */
    @Bean
    FunctionRegistrationListener syncQueueMetricsLifecycleListener(SyncQueueMetrics metrics) {
        return new FunctionRegistrationListener() {
            @Override
            public void onRegister(FunctionSpec spec) {
                metrics.registerFunction(spec.name(), spec.queueSize() == null ? Integer.MAX_VALUE : spec.queueSize());
            }

            @Override
            public void onRemove(String functionName) {
                metrics.removeFunctionState(functionName);
            }
        };
    }
}
