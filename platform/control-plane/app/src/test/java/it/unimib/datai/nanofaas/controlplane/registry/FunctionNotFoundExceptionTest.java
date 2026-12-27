package it.unimib.datai.nanofaas.controlplane.registry;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FunctionNotFoundExceptionTest {

    @Test
    void defaultConstructorHasNoMessage() {
        FunctionNotFoundException ex = new FunctionNotFoundException();
        assertThat(ex.getMessage()).isNull();
    }

    @Test
    void functionNameConstructorIncludesFunctionNameInMessage() {
        FunctionNotFoundException ex = new FunctionNotFoundException("echo");
        assertThat(ex.getMessage()).isEqualTo("Function not found: echo");
    }
}
