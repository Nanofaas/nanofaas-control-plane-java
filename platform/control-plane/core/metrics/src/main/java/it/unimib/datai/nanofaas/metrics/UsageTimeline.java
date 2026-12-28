package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a function had used at a given moment, from measurements taken around it. A backend measures
 * when it wants, the kubelet every 11 to 20 seconds, while a row says exactly from when to when.
 */
final class UsageTimeline {
    /** How long a moment waits for the measurement after it. */
    static final Duration WAIT = Duration.ofSeconds(30);

    /** Of the whole function. The CPU counts from the first reading, whatever replicas came and went. */
    record Total(double cpuSeconds, double memoryBytes, double memoryMaxBytes, int replicas) { }

    private record Measurement(Instant at, double cpuSeconds, double memoryBytes) { }

    private static final class Replica {
        private final List<Measurement> measurements = new ArrayList<>();
        /** What the backend last said, which goes back to zero at a restart. */
        private double counted;
        private boolean gone;

        private Replica(double countedBefore) {
            counted = countedBefore;
        }

        private double cpuSeconds() {
            return measurements.isEmpty() ? 0 : measurements.getLast().cpuSeconds();
        }

        private void add(ReplicaUsage usage) {
            double more = usage.cpuSeconds() >= counted ? usage.cpuSeconds() - counted : usage.cpuSeconds();
            double cpuSeconds = cpuSeconds() + more;
            counted = usage.cpuSeconds();
            // The same measurement again, or a clock set back: what it said to be later is at no known moment.
            measurements.removeIf(measurement -> !measurement.at().isBefore(usage.at()));
            measurements.add(new Measurement(usage.at(), cpuSeconds, usage.memoryBytes()));
        }

        private void forgetBefore(Instant moment) {
            while (measurements.size() > 1 && measurements.get(1).at().isBefore(moment)) {
                measurements.removeFirst();
            }
        }

        /** Null while it is not known. */
        private Measurement at(Instant moment) {
            Measurement before = null;
            for (Measurement measurement : measurements) {
                if (Duration.between(moment, measurement.at()).abs().compareTo(MetricHistory.LATE) <= 0) {
                    return measurement;
                }
                if (measurement.at().isAfter(moment)) {
                    return before == null ? null : between(before, measurement, moment);
                }
                before = measurement;
            }
            // Nobody will measure it again: its last measurement is the best there is.
            return gone ? before : null;
        }

        /** As if it had used the CPU evenly in between. */
        private static Measurement between(Measurement before, Measurement after, Instant moment) {
            double part = (double) Duration.between(before.at(), moment).toNanos()
                    / Duration.between(before.at(), after.at()).toNanos();
            return new Measurement(moment,
                    before.cpuSeconds() + part * (after.cpuSeconds() - before.cpuSeconds()),
                    before.memoryBytes() + part * (after.memoryBytes() - before.memoryBytes()));
        }
    }

    /** A moment at which every replica was listed, and what the function had used by then. */
    static final class Moment {
        private final Instant at;
        private final List<Replica> replicas;
        private final double cpuSecondsOfTheGone;

        private Moment(Instant at, List<Replica> replicas, double cpuSecondsOfTheGone) {
            this.at = at;
            this.replicas = replicas;
            this.cpuSecondsOfTheGone = cpuSecondsOfTheGone;
        }

        /** Empty while a replica has no measurement on both sides of the moment. */
        Optional<Total> total() {
            double cpuSeconds = cpuSecondsOfTheGone;
            double memory = 0;
            double memoryMax = 0;
            for (Replica replica : replicas) {
                Measurement then = replica.at(at);
                if (then == null) {
                    return Optional.empty();
                }
                cpuSeconds += then.cpuSeconds();
                memory += then.memoryBytes();
                memoryMax = Math.max(memoryMax, then.memoryBytes());
            }
            return Optional.of(new Total(cpuSeconds, memory, memoryMax, replicas.size()));
        }
    }

    private Map<String, Replica> replicas = Map.of();
    private double cpuSecondsOfTheGone;
    private boolean started;

    /** Adds a complete reading: one replica missing from it is gone. */
    Moment add(Instant at, List<ReplicaUsage> usages) {
        var present = new HashMap<String, Replica>();
        for (ReplicaUsage usage : usages) {
            Replica known = replicas.get(usage.replicaId());
            // The first reading is where counting starts. Adding what running replicas had used before
            // would make Prometheus see it all again after every restart of the control plane.
            Replica replica = known != null ? known : new Replica(started ? 0 : usage.cpuSeconds());
            replica.add(usage);
            replica.forgetBefore(at.minus(WAIT));
            present.put(usage.replicaId(), replica);
        }
        replicas.forEach((id, replica) -> {
            if (!present.containsKey(id)) {
                replica.gone = true;
                cpuSecondsOfTheGone += replica.cpuSeconds();
            }
        });
        replicas = present;
        started = true;
        return new Moment(at, new ArrayList<>(present.values()), cpuSecondsOfTheGone);
    }

    /** By the last measurement of each replica. It never goes down; not a number before the first reading. */
    double cpuSeconds() {
        return started ? cpuSecondsOfTheGone + replicas.values().stream().mapToDouble(Replica::cpuSeconds).sum()
                : Double.NaN;
    }

    int measurements() {
        return replicas.values().stream().mapToInt(replica -> replica.measurements.size()).sum();
    }
}
