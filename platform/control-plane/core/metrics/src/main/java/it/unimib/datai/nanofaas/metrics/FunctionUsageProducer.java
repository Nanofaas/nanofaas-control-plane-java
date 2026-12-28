package it.unimib.datai.nanofaas.metrics;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import it.unimib.datai.nanofaas.common.logging.LogSanitizer;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionCatalogView;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsageSource;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import it.unimib.datai.nanofaas.metricsapi.Sample;
import it.unimib.datai.nanofaas.metricsapi.Series;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The CPU and memory of every managed function, whichever backend runs it: it asks the backend for
 * its replicas and adds them up. When one replica is missing the sum is unknown, not lower.
 */
public final class FunctionUsageProducer implements AutoCloseable {
    private static final String CPU = "function_cpu_seconds_total";
    private static final String MEMORY = "function_memory_working_set_bytes";
    private static final String MEMORY_MAX = "function_memory_working_set_max_bytes";
    private static final String MEASURED = "function_replicas_measured";
    private static final String CPU_LIMIT = "function_cpu_limit_cores";
    private static final String MEMORY_LIMIT = "function_memory_limit_bytes";

    /** What this producer publishes, under the names Prometheus gets too. */
    public static final Set<String> NAMES = Set.of(CPU, MEMORY, MEMORY_MAX, MEASURED, CPU_LIMIT, MEMORY_LIMIT);

    /** What is measured, so only known at a tick once the measurements around it are there. */
    private static final Set<String> AT_A_TICK = Set.of(CPU, MEMORY, MEMORY_MAX, MEASURED);
    private static final int WAIT_TICKS = MetricHistory.ticks(UsageTimeline.WAIT);

    private static final Logger log = LoggerFactory.getLogger(FunctionUsageProducer.class);
    private static final String FUNCTION = "function";
    private static final Duration ANSWER_WITHIN = Duration.ofSeconds(4);
    private static final int AT_A_TIME = 4;
    private static final double MEBIBYTE = 1024.0 * 1024.0;

    /** The last reading of a function. The registry reads it from other threads. */
    private static final class Usage {
        private final Map<String, Meter> meters = new HashMap<>();
        private final UsageTimeline timeline = new UsageTimeline();
        /** The ticks whose total is not known yet, from the oldest. */
        private final Map<Long, UsageTimeline.Moment> awaited = new LinkedHashMap<>();
        private Future<FunctionUsage> running;
        private boolean failing;
        private volatile double cpuSeconds = Double.NaN;
        private volatile double memory = Double.NaN;
        private volatile double memoryMax = Double.NaN;
        private volatile double measured;
        private volatile double cpuLimit = Double.NaN;
        private volatile double memoryLimit = Double.NaN;
    }

    /**
     * What a reading adds to the history.
     *
     * @param known   the values that became known, by the tick they are of
     * @param awaited the oldest tick each series is still unknown at
     */
    public record Reading(Map<Long, Map<Series, Sample>> known, Map<Series, Long> awaited) {
        public Reading {
            known = Map.copyOf(known);
            awaited = Map.copyOf(awaited);
        }

        public Reading only(Set<String> names) {
            var some = new HashMap<Long, Map<Series, Sample>>();
            known.forEach((tick, samples) -> some.put(tick, only(samples, names)));
            return new Reading(some, only(awaited, names));
        }

        private static <T> Map<Series, T> only(Map<Series, T> all, Set<String> names) {
            var some = new HashMap<>(all);
            some.keySet().removeIf(series -> !names.contains(series.name()));
            return some;
        }
    }

    private final MeterRegistry registry;
    private final FunctionCatalogView functions;
    private final Map<String, FunctionUsageSource> sources;
    private final Duration timeout;
    private final Map<String, Usage> usages = new HashMap<>();
    private final Set<String> unmeasured = new HashSet<>();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(AT_A_TIME, AT_A_TIME, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("function-usage-", 0).factory());

    /** Reads through {@code sources}, which are listed by the id of their backend. */
    public FunctionUsageProducer(MeterRegistry registry, FunctionCatalogView functions,
                                 Map<String, FunctionUsageSource> sources) {
        this(registry, functions, sources, ANSWER_WITHIN);
    }

    FunctionUsageProducer(MeterRegistry registry, FunctionCatalogView functions,
                          Map<String, FunctionUsageSource> sources, Duration timeout) {
        this.registry = registry;
        this.functions = functions;
        this.sources = Map.copyOf(sources);
        this.timeout = timeout;
        executor.allowCoreThreadTimeOut(true);
    }

    /** They cost a call to the backend, so the basic profile leaves them out. */
    public static MetricProducer declarations() {
        return MetricProducer.of(MetricLevel.ADVANCED, NAMES.toArray(String[]::new));
    }

    /**
     * Reads every function at a tick of the {@link MetricHistory}, publishes the result and returns what
     * belongs in the history. One thread calls it, and it answers within the timeout whatever the
     * backends do.
     */
    public Reading read(long tick) {
        long deadline = System.nanoTime() + timeout.toNanos();
        var managed = new LinkedHashMap<String, RegisteredFunction>();
        for (RegisteredFunction function : functions.listRegistered()) {
            function.managedDeploymentTarget().ifPresent(target -> {
                managed.put(function.name(), function);
                start(usages.computeIfAbsent(function.name(), name -> new Usage()), function.name(),
                        target.backendId(), deadline);
            });
        }
        usages.entrySet().removeIf(entry -> {
            boolean removed = !managed.containsKey(entry.getKey());
            if (removed) {
                entry.getValue().meters.values().forEach(registry::remove);
            }
            return removed;
        });
        var known = new HashMap<Long, Map<Series, Sample>>();
        var awaited = new HashMap<Series, Long>();
        known.put(tick, new HashMap<>());
        managed.forEach((name, function) -> {
            Usage usage = usages.get(name);
            update(usage, name, tick, answer(usage, deadline));
            readLimits(usage, function);
            publish(usage, name);
            sampleLimits(usage, name, known.get(tick));
            sampleTotals(usage, name, tick, known, awaited);
        });
        return new Reading(known, awaited);
    }

    /** From the oldest, so that a tick never becomes known before the ones it is compared with. */
    private static void sampleTotals(Usage usage, String function, long tick,
                                     Map<Long, Map<Series, Sample>> known, Map<Series, Long> awaited) {
        var labels = Map.of(FUNCTION, function);
        for (var moments = usage.awaited.entrySet().iterator(); moments.hasNext();) {
            var moment = moments.next();
            var total = moment.getValue().total();
            if (total.isEmpty() && tick - moment.getKey() < WAIT_TICKS) {
                AT_A_TICK.forEach(name -> awaited.put(new Series(name, labels), moment.getKey()));
                return;
            }
            moments.remove();
            total.ifPresentOrElse(used -> {
                usage.failing = false;
                known.computeIfAbsent(moment.getKey(), _ -> new HashMap<>()).putAll(Map.of(
                        new Series(CPU, labels), new Sample(used.cpuSeconds(), true),
                        new Series(MEMORY, labels), new Sample(used.memoryBytes(), false),
                        new Series(MEMORY_MAX, labels), new Sample(used.memoryMaxBytes(), false),
                        new Series(MEASURED, labels), new Sample(used.replicas(), false)));
            }, () -> unknown(usage, function, "no measurement in " + UsageTimeline.WAIT.toSeconds() + " seconds"));
        }
    }

    private static void unknown(Usage usage, String function, String reason) {
        if (!usage.failing) {
            usage.failing = true;
            log.warn("The CPU and memory of function {} are unknown: {}", LogSanitizer.singleLine(function),
                    LogSanitizer.singleLine(reason));
        }
    }

    private static void readLimits(Usage usage, RegisteredFunction function) {
        var resources = function.effectiveSpec().resources();
        ResourceQuantity limits = resources == null ? null : resources.limits();
        usage.cpuLimit = limits == null || limits.cpu() == null ? Double.NaN : limits.cpu().doubleValue();
        usage.memoryLimit = limits == null || limits.memoryMiB() == null
                ? Double.NaN : limits.memoryMiB() * MEBIBYTE;
    }

    private static void sampleLimits(Usage usage, String function, Map<Series, Sample> samples) {
        var labels = Map.of(FUNCTION, function);
        if (!Double.isNaN(usage.cpuLimit)) {
            samples.put(new Series(CPU_LIMIT, labels), new Sample(usage.cpuLimit, false));
        }
        if (!Double.isNaN(usage.memoryLimit)) {
            samples.put(new Series(MEMORY_LIMIT, labels), new Sample(usage.memoryLimit, false));
        }
    }

    /** Leaves a call that never came back alone: one thread is enough for it. */
    private void start(Usage usage, String function, String backend, long deadline) {
        FunctionUsageSource source = sources.get(backend);
        if (source == null) {
            if (unmeasured.add(backend)) {
                log.warn("The backend {} does not report the CPU and memory of its functions", backend);
            }
        } else if (usage.running == null || usage.running.isDone()) {
            usage.running = executor.submit(() -> {
                var left = Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
                return source.usage(function, left);
            });
        }
    }

    /** Null when the backend does not measure. */
    private FunctionUsage answer(Usage usage, long deadline) {
        if (usage.running == null) {
            return null;
        }
        try {
            return usage.running.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            return FunctionUsage.unavailable("no answer in " + timeout.toMillis() + " ms");
        } catch (ExecutionException failure) {
            return FunctionUsage.unavailable(String.valueOf(failure.getCause()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return FunctionUsage.unavailable("the control plane is stopping");
        }
    }

    private static void update(Usage usage, String function, long tick, FunctionUsage answer) {
        // A clock set back must not leave a tick waiting for a moment still to come.
        usage.awaited.keySet().removeIf(awaited -> awaited >= tick);
        if (answer == null || answer.status() != Status.AVAILABLE) {
            if (answer != null) {
                unknown(usage, function, answer.reason());
            }
            usage.memory = Double.NaN;
            usage.memoryMax = Double.NaN;
            usage.measured = answer == null ? 0 : answer.replicas().size();
            return;
        }
        usage.awaited.put(tick, usage.timeline.add(MetricHistory.at(tick), answer.replicas()));
        usage.cpuSeconds = usage.timeline.cpuSeconds();
        usage.memory = answer.replicas().stream().mapToLong(ReplicaUsage::memoryBytes).sum();
        usage.memoryMax = answer.replicas().stream().mapToLong(ReplicaUsage::memoryBytes).max().orElse(0);
        usage.measured = answer.replicas().size();
    }

    /**
     * A total never read and a limit not declared have no series. The names are written out because
     * NanoLab looks for them in the sources.
     */
    private void publish(Usage usage, String function) {
        var meters = usage.meters;
        if (!Double.isNaN(usage.cpuSeconds)) {
            meters.computeIfAbsent(CPU, _ -> FunctionCounter.builder("function_cpu_seconds_total", usage, u -> u.cpuSeconds)
                    .tag(FUNCTION, function).register(registry));
        }
        meters.computeIfAbsent(MEMORY, _ -> Gauge.builder("function_memory_working_set_bytes", usage, u -> u.memory)
                .tag(FUNCTION, function).register(registry));
        meters.computeIfAbsent(MEMORY_MAX, _ -> Gauge.builder("function_memory_working_set_max_bytes", usage, u -> u.memoryMax)
                .tag(FUNCTION, function).register(registry));
        meters.computeIfAbsent(MEASURED, _ -> Gauge.builder("function_replicas_measured", usage, u -> u.measured)
                .tag(FUNCTION, function).register(registry));
        if (Double.isNaN(usage.cpuLimit)) {
            remove(meters, CPU_LIMIT);
        } else {
            meters.computeIfAbsent(CPU_LIMIT, _ -> Gauge.builder("function_cpu_limit_cores", usage, u -> u.cpuLimit)
                    .tag(FUNCTION, function).register(registry));
        }
        if (Double.isNaN(usage.memoryLimit)) {
            remove(meters, MEMORY_LIMIT);
        } else {
            meters.computeIfAbsent(MEMORY_LIMIT, _ -> Gauge.builder("function_memory_limit_bytes", usage, u -> u.memoryLimit)
                    .tag(FUNCTION, function).register(registry));
        }
    }

    private void remove(Map<String, Meter> meters, String name) {
        Meter meter = meters.remove(name);
        if (meter != null) {
            registry.remove(meter);
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
