package it.unimib.datai.nanofaas.executionruntimeapi;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

class TicketIdTest {
    @Test
    void rejectsInvalidAttemptIdentity() {
        assertThrows(IllegalArgumentException.class, () -> new TicketId("", 1));
        assertThrows(IllegalArgumentException.class, () -> new TicketId("id", 0));
    }
}
