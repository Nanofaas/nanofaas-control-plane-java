package it.unimib.datai.nanofaas.metrics;

import it.unimib.datai.nanofaas.metricsapi.MetricDeclaration;
import it.unimib.datai.nanofaas.metricsapi.MetricLevel;
import it.unimib.datai.nanofaas.metricsapi.MetricProducer;
import it.unimib.datai.nanofaas.metricsapi.MetricReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.ADVANCED;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.BASIC;
import static it.unimib.datai.nanofaas.metricsapi.MetricLevel.SOAK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class MetricSelectionTest {
    private static final MetricProducer PRODUCER = () -> List.of(
            MetricDeclaration.of("calls_total", BASIC),
            MetricDeclaration.timer("latency", BASIC, ADVANCED),
            MetricDeclaration.of("target", ADVANCED),
            MetricDeclaration.of("waiters", SOAK),
            MetricDeclaration.of("sync_queue_depth", BASIC),
            MetricDeclaration.perFunction("sync_queue_depth", ADVANCED),
            MetricDeclaration.of("jvm", BASIC));

    @ParameterizedTest
    @CsvSource({
            "calls_total, true,  true,  true",
            "target,      false, true,  true",
            "waiters,     false, false, true",
            "unknown,     false, true,  true"})
    void aProfileShowsItsOwnLevelAndTheOnesBelow(String name, boolean basic, boolean advanced, boolean soak) {
        assertThat(selection(BASIC, Map.of()).shown(name, false)).isEqualTo(basic);
        assertThat(selection(ADVANCED, Map.of()).shown(name, false)).isEqualTo(advanced);
        assertThat(selection(SOAK, Map.of()).shown(name, false)).isEqualTo(soak);
    }

    @ParameterizedTest
    @EnumSource(MetricLevel.class)
    void anExplicitSettingWinsOverEveryProfile(MetricLevel profile) {
        MetricSelection selection = selection(profile, Map.of("calls_total", false, "waiters", true));

        assertThat(selection.shown("calls_total", true)).isFalse();
        assertThat(selection.shown("waiters", false)).isTrue();
    }

    @Test
    void aGroupCoversItsDottedNamesOnly() {
        MetricSelection selection = selection(BASIC, Map.of("jvm.gc", false, "jvm.gc.pause", true));

        assertThat(selection.shown("jvm.memory.used", false)).isTrue();
        assertThat(selection.shown("jvm.gc.overhead", false)).isFalse();
        assertThat(selection.shown("jvm.gc.pause", false)).isTrue();
        assertThat(selection.declared("jvm.gc.pause", false)).isTrue();
        assertThat(selection.declared("jvm_gc_time_fraction", false)).isFalse();
    }

    @Test
    void theSeriesOfOneFunctionMayHaveTheirOwnLevel() {
        assertThat(selection(BASIC, Map.of()).shown("sync_queue_depth", false)).isTrue();
        assertThat(selection(BASIC, Map.of()).shown("sync_queue_depth", true)).isFalse();
        assertThat(selection(ADVANCED, Map.of()).shown("sync_queue_depth", true)).isTrue();
        // Without a level of their own, they follow the metric.
        assertThat(selection(BASIC, Map.of()).shown("calls_total", true)).isTrue();
    }

    @Test
    void allIsNotAChoiceAboutOneMetric() {
        assertThat(selection(BASIC, Map.of("all", true)).shown("target", false)).isFalse();

        MetricSelection none = selection(ADVANCED, Map.of("all", false, "target", true));
        assertThat(none.shown("calls_total", false)).isFalse();
        assertThat(none.shown("target", false)).isTrue();
    }

    @Test
    void histogramsFollowTheProfileAndNotTheSwitch() {
        assertThat(selection(BASIC, Map.of("latency", true)).histogram("latency")).isFalse();
        assertThat(selection(ADVANCED, Map.of()).histogram("latency")).isTrue();
        assertThat(selection(SOAK, Map.of()).histogram("latency")).isTrue();
        assertThat(selection(SOAK, Map.of()).histogram("calls_total")).isFalse();
        assertThat(selection(SOAK, Map.of()).histogram("unknown")).isFalse();
    }

    @Test
    void aReaderAsksByName() {
        MetricReader reader = () -> Set.of("target");
        MetricSelection selection = new MetricSelection(BASIC, Map.of(), List.of(PRODUCER), List.of(reader));

        assertThat(selection.asked("target")).isTrue();
        assertThat(selection.asked("calls_total")).isFalse();
    }

    @Test
    void twoProducersMayAgreeOnTheSameMetric() {
        MetricProducer other = () -> List.of(MetricDeclaration.of("calls_total", BASIC));

        assertThat(new MetricSelection(BASIC, Map.of(), List.of(PRODUCER, other), List.of())
                .shown("calls_total", false)).isTrue();
    }

    @Test
    void twoProducersMustNotDisagreeOnAMetric() {
        MetricProducer other = () -> List.of(MetricDeclaration.of("calls_total", ADVANCED));

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MetricSelection(BASIC, Map.of(), List.of(PRODUCER, other), List.of()))
                .withMessageContainingAll("calls_total", "BASIC", "ADVANCED");
    }

    private static MetricSelection selection(MetricLevel profile, Map<String, Boolean> enable) {
        return new MetricSelection(profile, enable, List.of(PRODUCER), List.of());
    }
}
