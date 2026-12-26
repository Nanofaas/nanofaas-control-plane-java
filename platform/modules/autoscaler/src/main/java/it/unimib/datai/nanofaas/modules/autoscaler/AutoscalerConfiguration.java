package it.unimib.datai.nanofaas.modules.autoscaler;

import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.controlplaneapi.deployment.DeploymentWakeUpControl;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl;
import it.unimib.datai.nanofaas.controlplaneapi.service.InvocationObservations;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.Set;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;

@AutoConfiguration
@AutoConfigureAfter(name = {
        "it.unimib.datai.nanofaas.modules.asyncqueue.AsyncQueueConfiguration",
        "it.unimib.datai.nanofaas.modules.syncqueue.SyncQueueConfiguration"
})
// MeterRegistry is deliberately not in this list. It is created by Spring Boot's own
// metrics auto-configuration, and @AutoConfigureAfter orders this class only against the
// two queue providers named above - so the condition was evaluated before the registry's
// bean definition existed, failed, and took the whole module with it. Silently: no bean,
// no InternalScaler, no line in the log, and a campaign that ran 340 requests a second
// against a threshold of 100 while sitting on one replica. The registry is injected into
// the beans below, so if it really were missing the context would say so out loud.
@ConditionalOnBean({WorkloadMetricsSource.class, FunctionCatalogView.class})
@EnableConfigurationProperties(ScalingProperties.class)
public class AutoscalerConfiguration {

    @Bean
    ScalingMetricsReader scalingMetricsReader(WorkloadMetricsSource scalingMetricsSource, InvocationObservations observations) {
        return new ScalingMetricsReader(scalingMetricsSource, observations);
    }

    @Bean
    ColdStartTracker coldStartTracker() {
        return new ColdStartTracker();
    }

    @Bean
    static MetricProducer scalingDecisionLevels() {
        return MetricProducer.of(BASIC, "function_scaling_recommended_replicas", "function_scaling_desired_replicas",
                "function_scaling_limited", "function_scaling_ratio_milli");
    }

    @Bean
    static MetricProducer targetLoadLevel() {
        return MetricProducer.of(ADVANCED, "gateway_service_target_load");
    }

    /** The request rate is the growth of this counter. */
    @Bean
    static MetricReader scalingReads() {
        return () -> Set.of("function_dispatch_total");
    }

    @Bean
    ScalingDecisionMetrics scalingDecisionMetrics(MeterRegistry meterRegistry) {
        return new ScalingDecisionMetrics(meterRegistry);
    }

    @Bean
    TargetLoadMetrics targetLoadMetrics(MeterRegistry meterRegistry) {
        return new TargetLoadMetrics(meterRegistry);
    }

    @Bean
    InternalScaler internalScaler(FunctionCatalogView registry,
                                  ScalingMetricsReader metricsReader,
                                  ObjectProvider<ManagedReplicaControl> deploymentCoordinatorProvider,
                                  ScalingProperties properties,
                                  ColdStartTracker coldStartTracker,
                                  DeploymentWakeUpControl wakeUpCoordinator,
                                  ScalingDecisionMetrics scalingDecisionMetrics) {
        return new InternalScaler(
                registry,
                metricsReader,
                deploymentCoordinatorProvider.getIfAvailable(),
                properties,
                coldStartTracker,
                wakeUpCoordinator,
                scalingDecisionMetrics
        );
    }

    @Bean
    FunctionRegistrationListener autoscalerLifecycleListener(TargetLoadMetrics targetLoadMetrics,
                                                             ScalingMetricsReader scalingMetricsReader,
                                                             ScalingDecisionMetrics scalingDecisionMetrics,
                                                             InternalScaler internalScaler) {
        return new FunctionRegistrationListener() {
            @Override
            public void onRegister(FunctionSpec spec) {
                targetLoadMetrics.update(spec);
                scalingDecisionMetrics.register(spec.name());
            }

            @Override
            public void onRemove(String functionName) {
                targetLoadMetrics.remove(functionName);
                scalingMetricsReader.removeFunctionState(functionName);
                scalingDecisionMetrics.remove(functionName);
                internalScaler.removeFunctionState(functionName);
            }
        };
    }
}
