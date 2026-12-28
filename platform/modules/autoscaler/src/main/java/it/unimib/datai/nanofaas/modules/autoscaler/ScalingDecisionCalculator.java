package it.unimib.datai.nanofaas.modules.autoscaler;

import it.unimib.datai.nanofaas.autoscalerapi.ScalingDecision;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;

public final class ScalingDecisionCalculator {
    private static final double DEFAULT_TARGET = 50.0;

    private final ScalingMetricsReader metricsReader;

    public ScalingDecisionCalculator(ScalingMetricsReader metricsReader) {
        this.metricsReader = metricsReader;
    }

    public ScalingDecision calculate(FunctionSpec spec, int currentReplicas) {
        ScalingConfig scaling = spec.scalingConfig();
        int normalizedCurrentReplicas = currentReplicas <= 0
                ? Math.max(1, scaling.minReplicas())
                : currentReplicas;

        double maxRatio = 0.0;
        boolean incomplete = false;
        if (scaling.metrics() != null) {
            for (ScalingMetric metric : scaling.metrics()) {
                var currentValue = metricsReader.readMetric(spec.name(), metric);
                incomplete |= currentValue.isEmpty();
                double targetValue = parseTarget(metric.target());
                if (targetValue > 0) {
                    maxRatio = Math.max(maxRatio, currentValue.orElse(0) / targetValue);
                }
            }
        }

        // Kept apart on purpose: the clamp used to overwrite the recommendation in
        // place, so a decision pinned at maxReplicas was indistinguishable from a
        // metric that had stopped rising.
        int recommendedReplicas = (int) Math.ceil(maxRatio * normalizedCurrentReplicas);
        int desiredReplicas =
                Math.clamp(recommendedReplicas, scaling.minReplicas(), scaling.maxReplicas());

        int effectiveReplicas = currentReplicas <= 0
                ? Math.max(1, scaling.minReplicas())
                : normalizedCurrentReplicas;

        return new ScalingDecision(
                normalizedCurrentReplicas,
                recommendedReplicas,
                desiredReplicas,
                effectiveReplicas,
                maxRatio,
                desiredReplicas < normalizedCurrentReplicas,
                incomplete
        );
    }

    private double parseTarget(String target) {
        try {
            if (target == null || target.isBlank()) {
                return DEFAULT_TARGET;
            }
            return Double.parseDouble(target);
        } catch (RuntimeException _) {
            return DEFAULT_TARGET;
        }
    }
}
