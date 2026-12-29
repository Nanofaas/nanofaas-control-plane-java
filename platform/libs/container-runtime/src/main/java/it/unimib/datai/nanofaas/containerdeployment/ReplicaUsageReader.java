package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage;
import it.unimib.datai.nanofaas.deploymentproviderapi.FunctionUsage.Status;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Reads the usage of containers without waiting for a runtime that hangs. Its threads are platform
 * ones: a blocked native socket would hold the carrier of a virtual thread, and with it every other
 * virtual thread of the control plane. They end when nobody reads.
 */
final class ReplicaUsageReader implements AutoCloseable {
    private static final int THREADS = 16;

    private final ContainerRuntimeAdapter adapter;
    private final Set<String> reading = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), Thread.ofPlatform().daemon().name("container-usage-", 0).factory());

    ReplicaUsageReader(ContainerRuntimeAdapter adapter) {
        this.adapter = adapter;
        executor.allowCoreThreadTimeOut(true);
    }

    /** A late reading is interrupted, and its container is not read again before it has ended. */
    FunctionUsage read(List<String> containers, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        String reason = null;
        var pending = new ArrayList<Future<ReplicaUsage>>();
        for (String container : containers) {
            if (reading.add(container)) {
                var usage = new FutureTask<>(() -> adapter.usage(container));
                pending.add(usage);
                executor.execute(() -> {
                    try {
                        usage.run();
                    } finally {
                        // Out here because a reading cancelled in the queue does not run at all.
                        reading.remove(container);
                    }
                });
            } else {
                reason = "the previous reading of container " + container + " has not ended";
            }
        }
        var read = new ArrayList<ReplicaUsage>();
        for (Future<ReplicaUsage> usage : pending) {
            try {
                read.add(usage.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
            } catch (TimeoutException _) {
                usage.cancel(true);
                reason = "the container runtime did not answer in " + timeout.toMillis() + " ms";
            } catch (ExecutionException failure) {
                reason = String.valueOf(failure.getCause().getMessage());
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
                return FunctionUsage.unavailable("the control plane is stopping");
            }
        }
        if (reason == null) {
            return new FunctionUsage(Status.AVAILABLE, null, read);
        }
        return read.isEmpty() ? FunctionUsage.unavailable(reason) : new FunctionUsage(Status.PARTIAL, reason, read);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
