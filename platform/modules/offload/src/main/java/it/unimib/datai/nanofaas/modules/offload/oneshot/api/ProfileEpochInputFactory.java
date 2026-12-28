package it.unimib.datai.nanofaas.modules.offload.oneshot.api;

import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.ManagedReplicaControl;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.forecastingapi.*;
import it.unimib.datai.nanofaas.p2papi.*;
import it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.*;
import it.unimib.datai.nanofaas.modules.offload.oneshot.auction.*;
import it.unimib.datai.nanofaas.modules.offload.oneshot.solver.*;
import java.time.*;
import java.util.*;

/** Freezes one profile revision, one configuration and compatible generation-scoped forecasts. */
public final class ProfileEpochInputFactory implements EpochInput.Factory {
    private record Frozen(long epoch, Instant from, Instant until, EpochInput input) {}

    private final java.util.concurrent.atomic.AtomicReference<Frozen> pinned =
            new java.util.concurrent.atomic.AtomicReference<>();

    public EpochInput pin(
            long epoch, Instant from, Instant until, OneShotConfigurationStore.Snapshot snapshot) {
        if (!Duration.between(from, until).equals(snapshot.settings().period()))
            throw new IllegalArgumentException("epoch period mismatch");
        var input = freeze(snapshot.settings(), snapshot.revision(), from, until, true);
        if (!pinned.compareAndSet(null, new Frozen(epoch, from, until, input)))
            throw new IllegalStateException("input already pinned");
        return input;
    }

    public void unpin(long epoch) {
        var f = pinned.get();
        if (f != null && f.epoch() == epoch) pinned.compareAndSet(f, null);
    }

    private final OneShotConfigurationStore configs;
    private final ServiceProfileStore profiles;
    private final FunctionCatalogView catalog;
    private final ManagedReplicaControl control;
    private final PeerTransport peers;
    private final ForecastSource forecasts;

    public ProfileEpochInputFactory(
            OneShotConfigurationStore configs,
            ServiceProfileStore profiles,
            FunctionCatalogView catalog,
            ManagedReplicaControl control,
            PeerTransport peers,
            ForecastSource forecasts) {
        this.configs = configs;
        this.profiles = profiles;
        this.catalog = catalog;
        this.control = control;
        this.peers = peers;
        this.forecasts = forecasts;
    }

    public Map<String, Long> catalogGenerations() {
        var result = new TreeMap<String, Long>();
        for (var f : catalog.listRegistered()) {
            var g = control.generationOf(f);
            if (g != null) result.put(f.name(), g.id());
        }
        return Map.copyOf(result);
    }

    public void validate(OneShotSettings settings) {
        freeze(settings, 1, Instant.EPOCH, Instant.EPOCH.plus(settings.period()), false);
    }

    @Override
    public EpochInput freeze(long epoch, Instant from, Instant until) {
        var pin = pinned.get();
        if (pin != null) {
            if (pin.epoch() != epoch || !pin.from().equals(from) || !pin.until().equals(until))
                throw new IllegalStateException("pinned window mismatch");
            return pin.input();
        }
        var frozen =
                configs.snapshot()
                        .orElseThrow(
                                () -> new IllegalStateException("one-shot configuration missing"));
        if (!Duration.between(from, until).equals(frozen.settings().period()))
            throw new IllegalArgumentException("epoch period differs from configuration");
        return freeze(frozen.settings(), frozen.revision(), from, until, true);
    }

    private static boolean fromOracle(ForecastSnapshot forecast) {
        return "oracle".equals(forecast.provider());
    }

    private ForecastSnapshot forecast(ForecastQuery query) {
        var forecast = forecasts.forecast(query);
        if (forecast == null
                || !query.equals(forecast.query())
                || (fromOracle(forecast) && forecast.status() != ForecastSnapshot.Status.AVAILABLE))
            throw new IllegalArgumentException(
                    "forecast missing/stale or incompatible: " + query.function());
        return forecast;
    }

    /** Whether the function runs as its profile was measured, on any number of replicas that fits. */
    private boolean asMeasured(
            OneShotSettings settings,
            ServiceProfileStore.Function measured,
            RegisteredFunction function) {
        var configured = settings.functions().get(measured.function());
        var spec = function.spec();
        var target =
                function.managedDeploymentTarget()
                        .orElseThrow(
                                () -> new IllegalArgumentException("managed backend required"));
        // The CPU the replicas run with, which may no longer be the declared one.
        var resources = function.effectiveSpec().resources();
        var limits = resources == null ? null : resources.limits();
        var cc = spec.scalingConfig() == null ? null : spec.scalingConfig().concurrencyControl();
        long max = settings.memoryCapacityMiB() / measured.memoryMiB();
        var colocated = new HashSet<>(settings.functions().keySet());
        colocated.remove(measured.function());
        return measured.imageDigest().equals(configured.imageDigest())
                && ServiceProfileStore.imageMatches(spec.image(), configured.imageDigest())
                && measured.inputHash().equals(configured.inputHash())
                && measured.backend().equals(target.backendId())
                && spec.runtimeMode() != null
                && measured.runtime().equalsIgnoreCase(spec.runtimeMode().name())
                && limits != null
                && limits.memoryMiB() != null
                && limits.memoryMiB().longValue() == measured.memoryMiB()
                && limits.cpu() != null
                && Double.compare(limits.cpu().doubleValue(), measured.cpuQuota()) == 0
                && new HashSet<>(measured.coLocation()).equals(colocated)
                && measured.validity().minReplicas() <= 1
                && measured.validity().maxReplicas() >= max
                && max >= 1
                && spec.concurrency() != null
                && spec.concurrency() >= max
                && cc != null
                && cc.mode()
                        == it.unimib.datai.nanofaas.common.model.ConcurrencyControlMode
                                .STATIC_PER_POD
                && Integer.valueOf(1).equals(cc.targetInFlightPerPod())
                && spec.env() != null
                && "1".equals(spec.env().get("NANOFAAS_MAX_CONCURRENT_HANDLERS"))
                && "true".equals(spec.env().get("NANOFAAS_ONE_SHOT_PROFILE"))
                && control.supportsPhysicalReplicaControl(target);
    }

    /** The generation of the registered function, when it is still the one that was measured. */
    private long measuredGeneration(
            OneShotSettings settings, ServiceProfileStore.Function measured, RegisteredFunction f) {
        var name = measured.function();
        if (f == null) throw new IllegalArgumentException("function missing: " + name);
        var generation = control.generationOf(f);
        if (!asMeasured(settings, measured, f)
                || generation == null
                || generation.id() != settings.functions().get(name).generation())
            throw new IllegalArgumentException(
                    "calibration, resources or replica range incompatible: " + name);
        return generation.id();
    }

    private EpochInput freeze(
            OneShotSettings settings,
            long revision,
            Instant from,
            Instant until,
            boolean getForecasts) {
        var evidence = profiles.compatible(settings);
        var profile = evidence.profile();
        var registered = new HashMap<String, RegisteredFunction>();
        catalog.listRegistered().forEach(f -> registered.put(f.name(), f));
        var functions = new ArrayList<LocalProblem.Function>();
        var ids = new LinkedHashMap<String, AuctionSnapshot.FunctionIdentity>();
        var snapshots = new LinkedHashMap<String, ForecastSnapshot>();
        var node =
                getForecasts
                        ? peers.localEndpoint()
                                .orElseThrow(() ->
                                        new IllegalStateException("local P2P endpoint missing"))
                                .peerId()
                        : "validation";
        var oracleRevisions = new HashSet<Long>();
        var units = new FlowUnits(settings.flowQuantum());
        for (var measured :
                profile.functions().stream()
                        .sorted(Comparator.comparing(ServiceProfileStore.Function::function))
                        .toList()) {
            var name = measured.function();
            var configured = settings.functions().get(name);
            long generation = measuredGeneration(settings, measured, registered.get(name));
            ForecastSnapshot forecast = null;
            double rate = 0;
            if (getForecasts) {
                forecast = forecast(new ForecastQuery(node, name, generation, from, until));
                if (forecast.status() == ForecastSnapshot.Status.AVAILABLE) rate = forecast.rate();
                if (fromOracle(forecast)
                        && oracleRevisions.add(forecast.revision())
                        && oracleRevisions.size() > 1)
                    throw new IllegalArgumentException("oracle revision changed during freeze");
                snapshots.put(name, forecast);
            }
            var quantity =
                    units.convert(
                            rate,
                            measured.serviceSeconds(),
                            forecast != null && fromOracle(forecast));
            functions.add(
                    new LocalProblem.Function(
                            name,
                            quantity.units(),
                            quantity.solverDemandSeconds(),
                            configured.utilization(),
                            measured.memoryMiB(),
                            configured.alpha(),
                            configured.delta(),
                            configured.gamma(),
                            0,
                            0,
                            0,
                            0));
            ids.put(
                    name,
                    new AuctionSnapshot.FunctionIdentity(configured.imageDigest(), generation));
        }
        return new EpochInput(
                new LocalProblem(LocalProblem.Model.LSP, settings.memoryCapacityMiB(), functions),
                ids,
                snapshots,
                revision,
                settings.flowQuantum(),
                settings.negotiation(),
                settings.maxSolverStates(),
                settings.maxSolverBytes(),
                evidence.contentHash());
    }
}
