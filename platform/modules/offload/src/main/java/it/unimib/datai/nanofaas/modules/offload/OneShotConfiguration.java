package it.unimib.datai.nanofaas.modules.offload;

import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;

@AutoConfiguration
@org.springframework.context.annotation.ImportRuntimeHints(
        it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.AuctionRuntimeHints.class)
public class OneShotConfiguration {
    @Bean
    public static MetricProducer oneShotLevels() {
        return MetricProducer.of(
                BASIC,
                "nanofaas_oneshot_epochs_total",
                "nanofaas_oneshot_operational_seconds",
                "nanofaas_oneshot_solver_seconds",
                "nanofaas_oneshot_auction_seconds");
    }

    /**
     * One-shot injects a forecast source and a peer transport. Checked on the bean definitions, before any bean
     * is created, so a build or configuration without them is rejected by name instead of by an unsatisfied
     * dependency deep in the one-shot beans. Ordinary offload needs neither.
     */
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor oneShotRequirements() {
        return beans -> {
            if (beans.getBeanNamesForType(
                                    it.unimib.datai.nanofaas.forecastingapi.ForecastSource.class,
                                    true,
                                    false)
                            .length
                    == 0) {
                throw new IllegalStateException(
                        "nanofaas.offload.one-shot.enabled=true needs a forecast source: build with"
                            + " the forecasting module and set nanofaas.forecasting.enabled=true");
            }
            if (beans.getBeanNamesForType(
                                    it.unimib.datai.nanofaas.p2papi.PeerTransport.class,
                                    true,
                                    false)
                            .length
                    == 0) {
                throw new IllegalStateException(
                        "nanofaas.offload.one-shot.enabled=true needs a peer transport: "
                                + "build with the p2p-discovery module");
            }
        };
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth oneShotClockHealth(
            @org.springframework.beans.factory.annotation.Value(
                            "${nanofaas.offload.one-shot.clock-threshold}")
                    java.time.Duration threshold,
            @org.springframework.beans.factory.annotation.Value(
                            "${nanofaas.offload.one-shot.clock-max-age}")
                    java.time.Duration maxAge) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth(
                threshold, maxAge, java.time.Instant::now);
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochClock oneShotClock(
            it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth health) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochClock(
                java.time.Instant::now, health::healthy);
    }

    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings
            oneShotEpochSettings(
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.auction-budget}")
                            java.time.Duration budget,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.peer-timeout}")
                            java.time.Duration peerTimeout,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.solver-budget}")
                            java.time.Duration solverBudget,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.max-rounds:100}")
                            int rounds,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.parallelism:4}")
                            int parallelism,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.queue-capacity:64}")
                            int queue,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.max-peers:16}")
                            int peers,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.max-auction-fraction:0.1}")
                            double fraction) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings(
                budget, peerTimeout, solverBudget, rounds, parallelism, queue, peers, fraction);
    }

    @Bean(destroyMethod = "close")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator
            oneShotEpochCoordinator(
                    it.unimib.datai.nanofaas.p2papi.PeerTransport peers,
                    it.unimib.datai.nanofaas.forecastingapi.ForecastSource forecasts,
                    ObjectProvider<
                                    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination
                                            .EpochInput.Factory>
                            inputs,
                    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings
                            settings,
                    it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochClock clock,
                    @org.springframework.beans.factory.annotation.Value(
                                    "${nanofaas.offload.one-shot.enabled:false}")
                            boolean enabled) {
        return new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator(
                peers,
                (epoch, from, until) -> inputs.getObject().freeze(epoch, from, until),
                settings,
                clock,
                it.unimib.datai.nanofaas.modules.offload.oneshot.auction.OneShotAuctionEngine
                        .Options.base(),
                enabled);
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "nanofaas.offload.one-shot",
            name = "enabled",
            havingValue = "true")
    static class OneShotAdministration {
        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore
                oneShotConfigs() {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api
                    .OneShotConfigurationStore();
        }

        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore oneShotProfiles() {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore();
        }

        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore oneShotEvents() {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore(10000);
        }

        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.ProfileEpochInputFactory oneShotInputs(
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore
                        configs,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
                it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView catalog,
                it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl control,
                it.unimib.datai.nanofaas.p2papi.PeerTransport peers,
                it.unimib.datai.nanofaas.forecastingapi.ForecastSource forecasts) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api
                    .ProfileEpochInputFactory(
                    configs, profiles, catalog, control, peers, forecasts);
        }

        @Bean(destroyMethod = "close")
        it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator
                oneShotActuator(
                        it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl
                                control,
                        it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView
                                catalog,
                        it.unimib.datai.nanofaas.p2papi.PeerTransport peers,
                        it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochClock
                                clock,
                        @org.springframework.beans.factory.annotation.Value(
                                        "${nanofaas.offload.one-shot.preparation-budget}")
                                java.time.Duration budget,
                        @org.springframework.beans.factory.annotation.Value(
                                        "${nanofaas.offload.one-shot.drain-grace:30s}")
                                java.time.Duration grace,
                        @org.springframework.beans.factory.annotation.Value(
                                        "${nanofaas.offload.one-shot.enabled:false}")
                                boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.actuation
                    .ReplicaPlanActuator(
                    control,
                    catalog,
                    peers,
                    clock,
                    budget,
                    grace,
                    enabled);
        }

        @Bean(destroyMethod = "close")
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations oneShotOperations(
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore
                        configs,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.ProfileEpochInputFactory
                        inputs,
                it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochCoordinator
                        coordinator,
                it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator
                        actuator,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore events,
                it.unimib.datai.nanofaas.p2papi.PeerTransport peers,
                io.micrometer.core.instrument.MeterRegistry meters,
                it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochClock clock,
                @org.springframework.beans.factory.annotation.Value(
                                "${nanofaas.offload.one-shot.enabled:false}")
                        boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations(
                    configs,
                    profiles,
                    inputs,
                    coordinator,
                    actuator,
                    events,
                    peers,
                    meters,
                    clock,
                    enabled);
        }

        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.routing.PlanRouter oneShotRouter(
                it.unimib.datai.nanofaas.modules.offload.oneshot.actuation.ReplicaPlanActuator
                        actuator,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotConfigurationStore
                        configs,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations operations,
                it.unimib.datai.nanofaas.p2papi.PeerTransport peers) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.routing.PlanRouter(
                    actuator::activePlan,
                    () ->
                            configs.snapshot()
                                    .map(
                                            it.unimib.datai.nanofaas.modules.offload.oneshot.api
                                                            .OneShotConfigurationStore.Snapshot
                                                    ::settings),
                    operations::settingsFor,
                    peers,
                    () -> java.util.concurrent.ThreadLocalRandom.current().nextDouble(),
                    actuator::transitionQueueNode);
        }

        @Bean
        it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotController oneShotController(
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotOperations operations,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.ServiceProfileStore profiles,
                it.unimib.datai.nanofaas.modules.offload.oneshot.api.EpochEventStore events,
                it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.ClockHealth health,
                @org.springframework.beans.factory.annotation.Value(
                                "${nanofaas.offload.one-shot.enabled:false}")
                        boolean enabled) {
            return new it.unimib.datai.nanofaas.modules.offload.oneshot.api.OneShotController(
                    operations, profiles, events, health, enabled);
        }
    }
}
