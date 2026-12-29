package it.unimib.datai.nanofaas.modules.autoscaler;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ColdStartTrackerTest {

    @Test
    void isPotentialColdStartReturnsFalseWhenNoScaleUpRecorded() {
        ColdStartTracker tracker = new ColdStartTracker();
        assertThat(tracker.isPotentialColdStart("myFunc")).isFalse();
    }

    @Test
    void isPotentialColdStartReturnsTrueAfterScaleUpFromZero() {
        ColdStartTracker tracker = new ColdStartTracker();
        tracker.recordScaleUp("myFunc", 0, 1);
        assertThat(tracker.isPotentialColdStart("myFunc")).isTrue();
    }

    @Test
    void isPotentialColdStartReturnsFalseAfterScaleUpFromNonZero() {
        ColdStartTracker tracker = new ColdStartTracker();
        tracker.recordScaleUp("myFunc", 1, 3);
        assertThat(tracker.isPotentialColdStart("myFunc")).isFalse();
    }

    @Test
    void isPotentialColdStartDifferentFunctionsAreIndependent() {
        ColdStartTracker tracker = new ColdStartTracker();
        tracker.recordScaleUp("funcA", 0, 1);
        assertThat(tracker.isPotentialColdStart("funcA")).isTrue();
        assertThat(tracker.isPotentialColdStart("funcB")).isFalse();
    }
}
