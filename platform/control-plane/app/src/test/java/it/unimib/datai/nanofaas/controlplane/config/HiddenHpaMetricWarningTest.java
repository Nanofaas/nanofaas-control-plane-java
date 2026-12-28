package it.unimib.datai.nanofaas.controlplane.config;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ScalingConfig;
import it.unimib.datai.nanofaas.common.model.ScalingMetric;
import it.unimib.datai.nanofaas.common.model.ScalingStrategy;
import it.unimib.datai.nanofaas.metrics.MetricSelection;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(OutputCaptureExtension.class)
class HiddenHpaMetricWarningTest {

    @Test
    void namesTheFunctionTheMetricAndTheSettingThatShowsItAgain(CapturedOutput output) {
        register(ScalingStrategy.HPA, Map.of("function_inFlight", false), "cpu", "in_flight");

        assertThat(output).contains("echo", "in_flight", "management.metrics.enable.function_inFlight=true");
    }

    @Test
    void coversEveryMetricTheHpaReadsFromPrometheus(CapturedOutput output) {
        register(ScalingStrategy.HPA, Map.of("all", false), "queue_depth", "in_flight", "rps");

        assertThat(output).contains("enable.function_queue_depth=", "enable.function_inFlight=",
                "enable.function_dispatch_total=");
    }

    @Test
    void saysWhenTheBuildDoesNotRecordTheMetricAtAll(CapturedOutput output) {
        var withoutQueue = new HiddenHpaMetricWarning(new MetricSelection(MetricLevel.ADVANCED, Map.of(),
                List.of(MetricProducer.of(MetricLevel.BASIC, "function_dispatch_total")), List.of()));

        withoutQueue.onRegister(spec(new ScalingConfig(ScalingStrategy.HPA, 1, 2,
                List.of(new ScalingMetric("queue_depth", "5", null), new ScalingMetric("rps", "5", null)))));

        assertThat(output).contains("echo", "queue_depth", "does not record function_queue_depth")
                .doesNotContain("management.metrics.enable", "function_dispatch_total");
    }

    @Test
    void staysSilentWhenTheHpaCanReadTheMetricOrDoesNotNeedIt(CapturedOutput output) {
        register(ScalingStrategy.HPA, Map.of(), "queue_depth", "in_flight", "rps");
        register(ScalingStrategy.HPA, Map.of("function_inFlight", false), "cpu", null);
        register(ScalingStrategy.INTERNAL, Map.of("function_inFlight", false), "in_flight");
        warning(Map.of("all", false)).onRegister(spec(null));
        warning(Map.of("all", false)).onRegister(spec(new ScalingConfig(ScalingStrategy.HPA, 1, 2, null)));

        assertThat(output).isEmpty();
    }

    @Test
    void aFunctionNameCannotStartALineOfTheLog(CapturedOutput output) {
        warning(Map.of("all", false)).onRegister(new FunctionSpec("echo\nERROR forged", "image", null, Map.of(), null,
                1000, 1, 10, 0, null, ExecutionMode.DEPLOYMENT, null, null,
                new ScalingConfig(ScalingStrategy.HPA, 1, 2, List.of(new ScalingMetric("rps", "5", null)))));

        assertThat(output).contains("echo\\nERROR forged").doesNotContain("\nERROR forged");
    }

    private static void register(ScalingStrategy strategy, Map<String, Boolean> enable, String... types) {
        List<ScalingMetric> metrics = Stream.of(types).map(type -> new ScalingMetric(type, "5", null)).toList();
        warning(enable).onRegister(spec(new ScalingConfig(strategy, 1, 2, metrics)));
    }

    private static HiddenHpaMetricWarning warning(Map<String, Boolean> enable) {
        return new HiddenHpaMetricWarning(new MetricSelection(MetricLevel.BASIC, enable,
                List.of(MetricProducer.of(MetricLevel.BASIC, "function_queue_depth", "function_inFlight",
                        "function_dispatch_total")), List.of()));
    }

    private static FunctionSpec spec(ScalingConfig scaling) {
        return new FunctionSpec("echo", "image", null, Map.of(), null, 1000, 1, 10, 0, null,
                ExecutionMode.DEPLOYMENT, null, null, scaling);
    }
}
