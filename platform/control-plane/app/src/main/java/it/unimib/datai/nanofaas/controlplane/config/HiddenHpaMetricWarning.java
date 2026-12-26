package it.unimib.datai.nanofaas.controlplane.config;

import static it.unimib.datai.nanofaas.common.logging.LogSanitizer.singleLine;

import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

/** Kubernetes reads these metrics from Prometheus: when one is hidden, the HPA stops scaling and nothing fails. */
@Component
class HiddenHpaMetricWarning implements FunctionRegistrationListener {
    private static final Logger log = LoggerFactory.getLogger(HiddenHpaMetricWarning.class);
    private static final Map<String, String> READ_BY_THE_HPA = Map.of(
            "queue_depth", "function_queue_depth",
            "in_flight", "function_inFlight",
            "rps", "function_dispatch_total");

    private final MetricSelection selection;

    HiddenHpaMetricWarning(MetricSelection selection) {
        this.selection = selection;
    }

    @Override
    public void onRegister(FunctionSpec spec) {
        ScalingConfig scaling = spec.scalingConfig();
        if (scaling == null || scaling.strategy() != ScalingStrategy.HPA || scaling.metrics() == null) {
            return;
        }
        READ_BY_THE_HPA.forEach((type, metric) -> {
            if (scaling.metrics().stream().noneMatch(wanted -> type.equals(wanted.type()))) {
                return;
            }
            if (!selection.declared(metric, true)) {
                log.warn("Function {} scales on {} through the HPA, but this control plane has no queue module "
                        + "and does not record {}", singleLine(spec.name()), type, metric);
            } else if (!selection.shown(metric, true)) {
                log.warn("Function {} scales on {} through the HPA, which cannot see {}: "
                        + "set management.metrics.enable.{}=true", singleLine(spec.name()), type, metric, metric);
            }
        });
    }

    @Override
    public void onRemove(String functionName) {
        // nothing was kept
    }
}
