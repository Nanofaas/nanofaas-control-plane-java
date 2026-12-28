package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.persistence.ModuleRecordStore;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;
import it.unimib.datai.nanofaas.metricsapi.MetricReading;
import it.unimib.datai.nanofaas.metricsapi.MetricReadings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.AutoConfiguration;


import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;

@AutoConfiguration
@EnableConfigurationProperties(P2pProperties.class)
public class P2pConfiguration {

    @Bean
    P2pSettings p2pSettings(P2pProperties props) {
        return new P2pSettings(props.maxNeighbors(), props.maxLatencyMs(),
                new P2pSettings.Sharing(props.shareFunctions(), props.shareImages(), props.shareResources()));
    }

    @Bean
    PeerTable peerTable(P2pSettings settings) {
        return new PeerTable(settings::effective);
    }

    @Bean
    static MetricProducer p2pMetrics() {
        return MetricProducer.of(BASIC, "p2p_peers", "p2p_peers_active", "p2p_peer_rtt_ms");
    }

    /** What a node tells its peers about its own load. */
    @Bean
    static MetricReader nodeInformationReads() {
        return () -> NodeInformationCollector.READS;
    }

    @Bean
    P2pService p2pService(P2pProperties props, PeerTable table, P2pSettings settings,
                          @Value("${nanofaas.p2p.state-record:}") String key,
                          ObjectProvider<ModuleRecordStore> records,
                          ObjectProvider<MeterRegistry> meters,
                          ObjectProvider<MetricReadings> readings,
                          ObjectProvider<it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView> catalog,
                          ObjectProvider<it.unimib.datai.nanofaas.controlplaneapi.capacity.WorkloadMetricsSource> workloads,
                          ObjectProvider<it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventorySource> images) {
        MeterRegistry registry = meters.getIfAvailable(io.micrometer.core.instrument.simple.SimpleMeterRegistry::new);
        var collector = new NodeInformationCollector(catalog.getIfAvailable(), workloads.getIfAvailable(),
                images.getIfAvailable(), readings.getIfAvailable(() -> names -> MetricReading.NONE),
                java.time.Clock.systemUTC(), NodeInformationCollector::visibleMemory);
        if (props.enabled() && !key.isBlank()) {
            if (props.stateFile() != null && !props.stateFile().isBlank()) {
                throw new IllegalArgumentException("Choose either nanofaas.p2p.state-file or nanofaas.p2p.state-record");
            }
            return new P2pService(props, table, settings, registry, collector,
                    new P2pStateRecord(records.getObject(), key));
        }
        return new P2pService(props, table, settings, registry, collector);
    }

    @Bean
    DefaultPeerTransport peerTransport(PeerTable table, P2pService service,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.p2p.invocation-uri:}") String uri,
            @org.springframework.beans.factory.annotation.Value("${nanofaas.p2p.max-concurrent-requests:4}") int concurrency) {
        return new DefaultPeerTransport(table, service::transportSession,
                uri.isBlank() ? null : java.net.URI.create(uri), concurrency);
    }

    @Bean
    P2pAdminGate p2pAdminGate(P2pProperties props) {
        return new P2pAdminGate(props);
    }

    @Bean
    P2pAdminController p2pAdminController(PeerTable table, P2pSettings settings, P2pService service) {
        return new P2pAdminController(table, settings, service);
    }
}
