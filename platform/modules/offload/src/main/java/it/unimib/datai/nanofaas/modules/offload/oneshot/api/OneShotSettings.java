package it.unimib.datai.nanofaas.modules.offload.oneshot.api;

import java.net.URI;
import java.time.*;
import java.util.*;

/** Immutable next-epoch configuration; physical resource and measurement identity remain explicit. */
public record OneShotSettings(
        int schemaVersion,
        String profileId,
        String environmentFingerprint,
        String purpose,
        boolean allowSynthetic,
        URI cloudUri,
        long memoryCapacityMiB,
        double flowQuantum,
        Duration period,
        Duration leadTime,
        boolean scheduled,
        Instant anchor,
        Duration preparationBudget,
        double maxOperationalFraction,
        int burst,
        Map<String, Function> functions,
        it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings negotiation,
        long maxSolverStates,
        long maxSolverBytes,
        String sessionId) {
    public OneShotSettings(
            int version,
            String profile,
            String environment,
            String purpose,
            boolean synthetic,
            URI cloud,
            long memory,
            double q,
            Duration period,
            Duration lead,
            boolean scheduled,
            Instant anchor,
            Duration preparation,
            double fraction,
            int burst,
            Map<String, Function> functions,
            it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings negotiation,
            long states,
            long bytes) {
        this(
                version,
                profile,
                environment,
                purpose,
                synthetic,
                cloud,
                memory,
                q,
                period,
                lead,
                scheduled,
                anchor,
                preparation,
                fraction,
                burst,
                functions,
                negotiation,
                states,
                bytes,
                null);
    }

    public OneShotSettings(
            int version,
            String profile,
            String environment,
            String purpose,
            boolean synthetic,
            URI cloud,
            long memory,
            double q,
            Duration period,
            Duration lead,
            boolean scheduled,
            Instant anchor,
            Duration preparation,
            double fraction,
            int burst,
            Map<String, Function> functions) {
        this(
                version,
                profile,
                environment,
                purpose,
                synthetic,
                cloud,
                memory,
                q,
                period,
                lead,
                scheduled,
                anchor,
                preparation,
                fraction,
                burst,
                functions,
                new it.unimib.datai.nanofaas.modules.offload.oneshot.coordination.EpochSettings(
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(1),
                        Duration.ofSeconds(1),
                        100,
                        4,
                        64,
                        16,
                        .1),
                2000000,
                64L * 1024 * 1024);
    }

    public record Function(
            long generation,
            String imageDigest,
            String inputHash,
            double utilization,
            double alpha,
            double delta,
            double gamma) {
        public Function {
            if (generation < 1
                    || !digest(imageDigest)
                    || !digest(inputHash)
                    || !Double.isFinite(utilization)
                    || utilization <= 0
                    || utilization > 1)
                throw new IllegalArgumentException("invalid function identity or utilization");
            for (double x : new double[] {alpha, delta, gamma})
                if (!Double.isFinite(x) || x < 0)
                    throw new IllegalArgumentException("invalid utility");
        }
    }

    public static boolean digest(String s) {
        return s != null && s.matches("sha256:[0-9a-f]{64}");
    }

    public OneShotSettings {
        if (!validSession(schemaVersion, sessionId)
                || !validId(profileId)
                || !digest(environmentFingerprint)
                || !("workflow-validation".equals(purpose) || "scientific-experiment".equals(purpose))
                || !validCloudUri(cloudUri)
                || !validLimits(memoryCapacityMiB, flowQuantum, maxSolverStates, maxSolverBytes, burst)
                || negotiation == null
                || anchor == null
                || !validTimings(period, leadTime, preparationBudget, maxOperationalFraction)) {
            throw new IllegalArgumentException("invalid one-shot configuration");
        }
        validateFunctions(functions);
        functions = Map.copyOf(functions);
    }

    private static boolean validId(String value) {
        return value != null && !value.isBlank() && value.length() <= 256;
    }

    private static boolean validSession(int version, String sessionId) {
        return switch (version) {
            case 1 -> sessionId == null;
            case 2 -> validId(sessionId);
            default -> false;
        };
    }

    private static boolean validCloudUri(URI uri) {
        return uri != null && ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null
                && uri.getQuery() == null && uri.getFragment() == null;
    }

    private static boolean validLimits(long memory, double quantum, long states, long bytes, int burst) {
        return memory >= 1 && memory <= Integer.MAX_VALUE
                && Double.isFinite(quantum) && quantum > 0
                && states >= 1 && states <= 10_000_000
                && bytes >= 1 && bytes <= 256L * 1024 * 1024
                && burst >= 1 && burst <= 1000;
    }

    private static boolean validTimings(Duration period, Duration lead, Duration preparation, double fraction) {
        return period != null && lead != null && preparation != null
                && preparation.isPositive() && preparation.compareTo(lead) < 0
                && lead.compareTo(period) < 0 && period.compareTo(Duration.ofHours(24)) <= 0
                && fraction > 0 && fraction <= 1;
    }

    private static void validateFunctions(Map<String, Function> functions) {
        if (functions == null || functions.isEmpty() || functions.size() > 128) {
            throw new IllegalArgumentException("invalid one-shot configuration");
        }
        functions.forEach((id, function) -> {
            if (!validId(id) || function == null) {
                throw new IllegalArgumentException("invalid function");
            }
        });
    }
}
