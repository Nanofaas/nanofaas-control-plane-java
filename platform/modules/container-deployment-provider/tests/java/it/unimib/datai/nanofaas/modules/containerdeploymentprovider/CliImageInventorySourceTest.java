package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;

class CliImageInventorySourceTest {
    @TempDir Path directory;

    @Test void anInventoryOverTheByteBudgetIsALimitAndNotABackendFailure() throws Exception {
        assertThat(reasonFrom("yes '{\"Repository\":\"example\",\"Tag\":\"one\"}' | head -n 20000"))
                .isEqualTo("LIMIT_EXCEEDED");
    }

    @Test void aFailingCommandIsABackendFailure() throws Exception {
        assertThat(reasonFrom("exit 2")).isEqualTo("BACKEND_ERROR");
    }

    private String reasonFrom(String script) throws Exception {
        Path cli = Files.writeString(directory.resolve("cli"), "#!/bin/sh\n" + script + "\n");
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
        return new CliImageInventorySource(cli.toString(), new ImageInventoryCommand())
                .snapshot(Duration.ofSeconds(10), 50_000).reasonCode();
    }
}
