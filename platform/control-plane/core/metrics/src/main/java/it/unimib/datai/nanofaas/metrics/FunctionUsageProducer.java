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
import it.unimib.datai.nanofaas.metrics.MetricHistory.Sample;
import it.unimib.datai.nanofaas.metrics.MetricHistory.Series;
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

    private static final Logger log = LoggerFactory.getLogger(FunctionUsageProducer.class);
    private static final String FUNCTION = "function";
    private static final Duration ANSWER_WITHIN = Duration.ofSeconds(4);
    private static final int AT_A_TIME = 4;
    private static final double MEBIBYTE = 1024.0 * 1024.0;

    /** The last reading of a function. The registry reads it from other threads. */
    private static final class Usage {
        private final Map<String, Meter> meters = new HashMap<>();
        private Map<String, Double> cpuByReplica = Map.of();
        private Future<Answer> running;
        private boolean failing;
        private volatile double cpuSeconds = Double.NaN;
        private volatile double memory = Double.NaN;
        private volatile double memoryMax = Double.NaN;
        private volatile double measured;
        private volatile double cpuLimit = Double.NaN;
        private volatile double memoryLimit = Double.NaN;
    }

    private record Answer(FunctionUsage usage, long endedAt) { }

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
     * Reads every function, publishes the result and returns what belongs in the history: complete
     * readings that ended soon enough to be of this moment. One thread calls it, and it answers
     * within the timeout whatever the backends do.
     */
    public Map<Series, Sample> read() {
        long started = System.nanoTime();
        long deadline = started + timeout.toNanos();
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
        var samples = new HashMap<Series, Sample>();
        managed.forEach((name, function) -> {
            Usage usage = usages.get(name);
            Answer answer = answer(usage, deadline);
            boolean known = update(usage, name, answer == null ? null : answer.usage())
                    && inTime(name, answer.endedAt() - started);
            readLimits(usage, function);
            publish(usage, name);
            sample(usage, name, known, samples);
        });
        return samples;
    }

    /** Whether a reading that took so long is still of this moment. */
    private static boolean inTime(String function, long nanos) {
        if (nanos <= MetricHistory.LATE.toNanos()) {
            return true;
        }
        if (log.isDebugEnabled()) {
            log.debug("The CPU and memory of function {} came after {} ms: too late for the history",
                    LogSanitizer.singleLine(function), nanos / 1_000_000);
        }
        return false;
    }

    private static void readLimits(Usage usage, RegisteredFunction function) {
        var resources = function.effectiveSpec().resources();
        ResourceQuantity limits = resources == null ? null : resources.limits();
        usage.cpuLimit = limits == null || limits.cpu() == null ? Double.NaN : limits.cpu().doubleValue();
        usage.memoryLimit = limits == null || limits.memoryMiB() == null
                ? Double.NaN : limits.memoryMiB() * MEBIBYTE;
    }

    private static void sample(Usage usage, String function, boolean known, Map<Series, Sample> samples) {
        var labels = Map.of(FUNCTION, function);
        if (known) {
            samples.put(new Series(CPU, labels), new Sample(usage.cpuSeconds, true));
            samples.put(new Series(MEMORY, labels), new Sample(usage.memory, false));
            samples.put(new Series(MEMORY_MAX, labels), new Sample(usage.memoryMax, false));
            samples.put(new Series(MEASURED, labels), new Sample(usage.measured, false));
        }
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
                return new Answer(source.usage(function, left), System.nanoTime());
            });
        }
    }

    private Answer answer(Usage usage, long deadline) {
        if (usage.running == null) {
            return null;
        }
        try {
            return usage.running.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException _) {
            return failed("no answer in " + timeout.toMillis() + " ms");
        } catch (ExecutionException failure) {
            return failed(String.valueOf(failure.getCause()));
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            return failed("the control plane is stopping");
        }
    }

    private static Answer failed(String reason) {
        return new Answer(FunctionUsage.unavailable(reason), 0);
    }

    /** Whether the whole function was measured. */
    private static boolean update(Usage usage, String function, FunctionUsage answer) {
        if (answer == null || answer.status() != Status.AVAILABLE) {
            if (answer != null && !usage.failing) {
                usage.failing = true;
                log.warn("The CPU and memory of function {} are unknown: {}", LogSanitizer.singleLine(function),
                        LogSanitizer.singleLine(answer.reason()));
            }
            usage.memory = Double.NaN;
            usage.memoryMax = Double.NaN;
            usage.measured = answer == null ? 0 : answer.replicas().size();
            return false;
        }
        usage.failing = false;
        // The first reading is where counting starts. Adding what running replicas had used before
        // would make Prometheus see it all again after every restart of the control plane.
        boolean first = Double.isNaN(usage.cpuSeconds);
        double total = first ? 0 : usage.cpuSeconds;
        var cpuByReplica = new HashMap<String, Double>();
        long memory = 0;
        long memoryMax = 0;
        for (ReplicaUsage replica : answer.replicas()) {
            double before = usage.cpuByReplica.getOrDefault(replica.replicaId(), first ? replica.cpuSeconds() : 0.0);
            // A replica that restarted counts from zero again.
            total += replica.cpuSeconds() >= before ? replica.cpuSeconds() - before : replica.cpuSeconds();
            cpuByReplica.put(replica.replicaId(), replica.cpuSeconds());
            memory += replica.memoryBytes();
            memoryMax = Math.max(memoryMax, replica.memoryBytes());
        }
        usage.cpuByReplica = cpuByReplica;
        usage.cpuSeconds = total;
        usage.memory = memory;
        usage.memoryMax = memoryMax;
        usage.measured = answer.replicas().size();
        return true;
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
