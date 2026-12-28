package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class ImageInventoryCommandTest {
    private final ImageInventoryCommand command = new ImageInventoryCommand();
    @Test void drainsPipesAndRejectsOverflowWithoutHanging() {
        var endless = List.of("/bin/sh", "-c", "yes image");
        var second = Duration.ofSeconds(1);
        assertThatThrownBy(() -> command.run(endless, second, 1024))
                .isInstanceOf(IllegalStateException.class);
        assertThat(command.run(List.of("/bin/sh", "-c", "printf '[]'; printf 'diagnostic' >&2"), Duration.ofSeconds(1), 1024))
                .isEqualTo("[]");
    }
    @Test void enforcesDeadlineAndNonzeroExit() {
        long start = System.nanoTime();
        var sleeping = List.of("/bin/sh", "-c", "sleep 20");
        var moment = Duration.ofMillis(100);
        assertThatThrownBy(() -> command.run(sleeping, moment, 1024))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
        var failing = List.of("/bin/sh", "-c", "printf '[]'; exit 2");
        var second = Duration.ofSeconds(1);
        assertThatThrownBy(() -> command.run(failing, second, 1024))
                .isInstanceOf(IllegalStateException.class);
    }
}
