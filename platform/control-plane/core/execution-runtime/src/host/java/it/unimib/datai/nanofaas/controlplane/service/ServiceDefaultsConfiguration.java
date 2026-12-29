package it.unimib.datai.nanofaas.controlplane.service;

import it.unimib.datai.nanofaas.controlplane.capacity.InvocationCapacity;
import it.unimib.datai.nanofaas.controlplane.capacity.WaiterCapacity;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;


@Configuration
class ServiceDefaultsConfiguration {

    /**
     * The hot-limit port the optional runtime-config module drives. It is declared here, beside
     * the rate limiter it needs, so that a minimal capacity slice does not acquire a dependency
     * on the service layer.
     */
    @Bean
    HotAdmissionLimits hotAdmissionLimits(RateLimiter rateLimiter,
                                         InvocationCapacity invocationCapacity,
                                         WaiterCapacity waiterCapacity) {
        return new HotAdmissionLimits(rateLimiter, invocationCapacity, waiterCapacity);
    }

    @Bean
    static MetricProducer functionCounters() {
        return MetricProducer.of(BASIC,
                "function_enqueue_total", "function_dispatch_total", "function_success_total",
                "function_error_total", "function_retry_total", "function_timeout_total",
                "function_queue_rejected_total", "function_cold_start_total", "function_warm_start_total",
                "function_admitted_total", "function_refused_total", "function_replayed_total",
                "nanofaas.offload");
    }

    /**
     * A histogram is one series per bucket and function, which only a detailed profile can afford.
     * Count and sum are nearly free and give the mean, so the two service levels are always there.
     * Queue wait only breaks down the end-to-end time, and cold starts are already counted.
     */
    @Bean
    static MetricProducer functionTimers() {
        return () -> List.of(
                MetricDeclaration.timer("function_latency_ms", BASIC, ADVANCED),
                MetricDeclaration.timer("function_e2e_latency_ms", BASIC, ADVANCED),
                MetricDeclaration.timer("function_init_duration_ms", ADVANCED, ADVANCED),
                MetricDeclaration.timer("function_queue_wait_ms", ADVANCED, ADVANCED),
                MetricDeclaration.timer("function_completion_latency_ms", ADVANCED, ADVANCED));
    }

    @Bean
    FunctionRegistrationListener metricsLifecycleListener(Metrics metrics) {
        return new FunctionRegistrationListener() {
            @Override
            public void onRegister(it.unimib.datai.nanofaas.common.model.FunctionSpec spec) {
                metrics.registerFunction(spec.name());
            }

            @Override
            public void onRemove(String functionName) {
                metrics.removeFunction(functionName);
            }
        };
    }
}
