package it.unimib.datai.nanofaas.modules.runtimeconfig;

import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.runtimeconfigapi.RuntimeConfigExtension;
import it.unimib.datai.nanofaas.controlplaneapi.capacity.AdmissionLimitsControl;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.AutoConfiguration;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;

@AutoConfiguration
public class RuntimeConfigConfiguration {

    @Bean
    RuntimeConfigExtension controlPlaneRuntimeConfigExtension(AdmissionLimitsControl limits) {
        return new ControlPlaneRuntimeConfigExtension(limits);
    }

    @Bean
    RuntimeConfigRegistry runtimeConfigRegistry(java.util.List<RuntimeConfigExtension> extensions) {
        return new RuntimeConfigRegistry(extensions);
    }

    @Bean
    static MetricProducer runtimeConfigLevels() {
        return MetricProducer.of(ADVANCED, "controlplane_runtime_config_revision",
                "controlplane_runtime_config_updates_total", "controlplane_runtime_config_apply_duration_seconds");
    }

    @Bean
    RuntimeConfigService runtimeConfigService(RuntimeConfigRegistry registry,
                                               MeterRegistry meterRegistry) {
        return new RuntimeConfigService(registry, meterRegistry);
    }

    /**
     * One worker, one queued request, reject anything past that. The admin PATCH path may block
     * until a namespace's change commits (the scheduler switch's linearization point), so this
     * bounds how much of that blocking work can pile up instead of opening an unbounded queue on
     * {@code boundedElastic} or blocking a Netty event-loop thread. Shut down by Spring on
     * context close; never a target for function-scheduling work.
     */
    @Bean(name = "adminRuntimeConfigExecutor", destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "nanofaas.admin.runtime-config.enabled", havingValue = "true")
    ThreadPoolExecutor adminRuntimeConfigExecutor() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                Thread.ofPlatform().name("nanofaas-admin-config-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean
    @ConditionalOnProperty(name = "nanofaas.admin.runtime-config.enabled", havingValue = "true")
    AdminRuntimeConfigController adminRuntimeConfigController(RuntimeConfigService configService,
                                                               @Qualifier("adminRuntimeConfigExecutor") ThreadPoolExecutor adminRuntimeConfigExecutor) {
        return new AdminRuntimeConfigController(configService, adminRuntimeConfigExecutor);
    }
}
