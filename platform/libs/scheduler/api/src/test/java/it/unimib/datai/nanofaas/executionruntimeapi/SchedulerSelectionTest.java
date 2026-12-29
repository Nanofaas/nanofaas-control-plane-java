package it.unimib.datai.nanofaas.executionruntimeapi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SchedulerSelectionTest {
    @Test
    void capturesAvailableStrategiesAtSelectionTime() {
        var options = new java.util.ArrayList<>(java.util.List.of("fifo"));
        var selection = new SchedulerSelection("fifo", options);
        options.clear();
        assertEquals(java.util.List.of("fifo"), selection.available());
    }
}
