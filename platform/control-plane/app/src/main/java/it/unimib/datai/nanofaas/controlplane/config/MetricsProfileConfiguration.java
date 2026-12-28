package it.unimib.datai.nanofaas.controlplane.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metrics.PrometheusExport;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import java.util.HashSet;
import java.util.Locale;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;

/** Each metric declares its level next to the code that records it; the profile picks the levels. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MetricHistoryProperties.class)
class MetricsProfileConfiguration {

    @Bean
    MetricLevel metricsProfile(@Value("${nanofaas.metrics.profile:basic}") String configuredProfile) {
        try {
            return MetricLevel.valueOf(configuredProfile.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException(
                    "nanofaas.metrics.profile must be 'basic', 'advanced', or 'soak'", exception);
        }
    }

    /** Spring's filter is left no setting to apply: it would stop recording what a module reads. */
    @Bean
    MetricSelection metricSelection(MetricLevel profile, MetricsProperties properties,
                                    ObjectProvider<MetricProducer> producers) {
        var selection = new MetricSelection(profile, properties.getEnable(), producers.stream().toList());
        properties.getEnable().clear();
        return selection;
    }

    /** Takes the place of Spring's registry, and answers before Spring's own filters, which are at 0. */
    @Bean
    @Order(-1)
    PrometheusExport prometheusExport(MetricSelection selection, MetricHistoryProperties history,
                                      ObjectProvider<MetricReader> readers) {
        var read = new HashSet<>(history.keep());
        readers.forEach(reader -> read.addAll(reader.current()));
        return new PrometheusExport(selection, read);
    }

    /** Names and groups the libraries publish on their own. */
    @Bean
    static MetricProducer libraryMetrics() {
        return MetricProducer.of(BASIC, "nanofaas_metrics_profile_info", "application", "disk", "executor",
                "http.server", "jvm", "logback", "process", "reactor.netty", "system");
    }

    /** The requests {@code http.server} already times, and their bytes, as Netty sees them. */
    @Bean
    static MetricProducer nettyRequestMetrics() {
        return MetricProducer.of(ADVANCED, "reactor.netty.http.server.data", "reactor.netty.http.server.response");
    }

    @Bean
    Gauge metricsProfileInfo(MeterRegistry registry, MetricLevel profile) {
        return Gauge.builder("nanofaas_metrics_profile_info", () -> 1)
                .tag("profile", profile.name().toLowerCase(Locale.ROOT))
                .register(registry);
    }
}
