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
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final int AT_A_TIME = 4;
    private static final double MEBIBYTE = 1024 * 1024;

    /** The last reading of a function. The registry reads it from other threads. */
    private static final class Usage {
        private final Map<String, Meter> meters = new HashMap<>();
        private Map<String, Double> cpuByReplica = Map.of();
        private Future<FunctionUsage> running;
        private boolean failing;
        private volatile double cpuSeconds = Double.NaN;
        private volatile double memory = Double.NaN;
        private volatile double memoryMax = Double.NaN;
        private volatile double measured;
        private volatile double cpuLimit = Double.NaN;
        private volatile double memoryLimit = Double.NaN;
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
        this(registry, functions, sources, TIMEOUT);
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
     * Reads every function, publishes the result and returns the readings that can be trusted. One
     * thread calls it, and it answers within the timeout whatever the backends do.
     */
    public Map<Series, Sample> read() {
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
        var samples = new HashMap<Series, Sample>();
        managed.forEach((name, function) -> {
            Usage usage = usages.get(name);
            boolean known = update(usage, name, answer(usage, deadline));
            var resources = function.effectiveSpec().resources();
            ResourceQuantity limits = resources == null ? null : resources.limits();
            usage.cpuLimit = limits == null || limits.cpu() == null ? Double.NaN : limits.cpu().doubleValue();
            usage.memoryLimit = limits == null || limits.memoryMiB() == null
                    ? Double.NaN : limits.memoryMiB() * MEBIBYTE;
            publish(usage, name);
            var labels = Map.of("function", name);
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
        });
        return samples;
    }

    /** Leaves a call that never came back alone: one thread is enough for it. */
    private void start(Usage usage, String function, String backend, long deadline) {
        FunctionUsageSource source = sources.get(backend);
        if (source == null) {
            if (unmeasured.add(backend)) {
                log.warn("The backend {} does not report the CPU and memory of its functions", backend);
            }
        } else if (usage.running == null || usage.running.isDone()) {
            usage.running = executor.submit(() ->
                    source.usage(function, Duration.ofNanos(Math.max(0, deadline - System.nanoTime()))));
        }
    }

    private FunctionUsage answer(Usage usage, long deadline) {
        if (usage.running == null) {
            return null;
        }
        try {
            return usage.running.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException late) {
            return FunctionUsage.unavailable("no answer in " + timeout.toMillis() + " ms");
        } catch (ExecutionException failure) {
            return FunctionUsage.unavailable(String.valueOf(failure.getCause()));
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return FunctionUsage.unavailable("the control plane is stopping");
        }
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
        double total = Double.isNaN(usage.cpuSeconds) ? 0 : usage.cpuSeconds;
        var cpuByReplica = new HashMap<String, Double>();
        long memory = 0;
        long memoryMax = 0;
        for (ReplicaUsage replica : answer.replicas()) {
            double before = usage.cpuByReplica.getOrDefault(replica.replicaId(), 0.0);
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
                    .tag("function", function).register(registry));
        }
        meters.computeIfAbsent(MEMORY, _ -> Gauge.builder("function_memory_working_set_bytes", usage, u -> u.memory)
                .tag("function", function).register(registry));
        meters.computeIfAbsent(MEMORY_MAX, _ -> Gauge.builder("function_memory_working_set_max_bytes", usage, u -> u.memoryMax)
                .tag("function", function).register(registry));
        meters.computeIfAbsent(MEASURED, _ -> Gauge.builder("function_replicas_measured", usage, u -> u.measured)
                .tag("function", function).register(registry));
        if (Double.isNaN(usage.cpuLimit)) {
            remove(meters, CPU_LIMIT);
        } else {
            meters.computeIfAbsent(CPU_LIMIT, _ -> Gauge.builder("function_cpu_limit_cores", usage, u -> u.cpuLimit)
                    .tag("function", function).register(registry));
        }
        if (Double.isNaN(usage.memoryLimit)) {
            remove(meters, MEMORY_LIMIT);
        } else {
            meters.computeIfAbsent(MEMORY_LIMIT, _ -> Gauge.builder("function_memory_limit_bytes", usage, u -> u.memoryLimit)
                    .tag("function", function).register(registry));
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
