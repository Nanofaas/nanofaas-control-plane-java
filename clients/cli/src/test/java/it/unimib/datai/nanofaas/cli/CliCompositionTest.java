package it.unimib.datai.nanofaas.cli;

import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CliCompositionTest {
    @Test
    void helpAndClasspathMatchTheSelectedModulesOffline() throws Exception {
        var commands = Map.of(
                "enqueue", Boolean.getBoolean("cli.async-queue"),
                "forecast", Boolean.getBoolean("cli.forecasting"),
                "p2p", Boolean.getBoolean("cli.p2p-discovery"),
                "build-metadata", Boolean.getBoolean("cli.build-metadata"),
                "offload", Boolean.getBoolean("cli.offload"));
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            var cli = NanofaasCli.commandLine();
            var output = new StringWriter();
            cli.setOut(new PrintWriter(output, true));
            cli.setErr(new PrintWriter(new StringWriter()));
            String endpoint = server.url("/").toString();
            assertThat(cli.execute("--endpoint", endpoint, "--help")).isZero();
            assertThat(output.toString()).contains("invoke", "fn");
            for (var entry : commands.entrySet()) {
                String name = entry.getKey();
                assertThat(cli.getSubcommands().containsKey(name)).as(name).isEqualTo(entry.getValue());
                assertThat(output.toString().contains(name)).as(name).isEqualTo(entry.getValue());
                if (!entry.getValue()) {
                    assertThat(cli.execute("--endpoint", endpoint, name)).as(name).isEqualTo(2);
                }
            }
            boolean managed = Boolean.getBoolean("cli.managed-deployment");
            var fn = cli.getSubcommands().get("fn");
            for (String command : java.util.List.of("replicas", "resources")) {
                assertThat(fn.getSubcommands().containsKey(command)).as(command).isEqualTo(managed);
                assertThat(fn.getUsageMessage().contains(command)).as(command).isEqualTo(managed);
                assertThat(cli.execute("--endpoint", endpoint, "fn", command, "get", "--help"))
                        .isEqualTo(managed ? 0 : 2);
            }
            assertThat(getClass().getResource("http/ManagedDeploymentClient.class") != null).isEqualTo(managed);
            boolean config = Boolean.getBoolean("cli.runtime-config");
            assertThat(cli.getSubcommands().get("control-plane").getSubcommands().containsKey("config"))
                    .isEqualTo(config);
            if (config) {
                assertThat(cli.execute("--endpoint", endpoint, "control-plane", "config", "patch", "--help")).isZero();
                assertThat(output.toString()).contains("Usage: nanofaas control-plane config patch");
            } else {
                assertThat(cli.execute("--endpoint", endpoint, "control-plane", "config", "get")).isEqualTo(2);
            }
            assertThat(getClass().getResource("commands/offload/OffloadCommand.class") != null)
                    .isEqualTo(Boolean.getBoolean("cli.offload"));
            if (!Boolean.getBoolean("cli.offload")) {
                assertThat(cli.execute("--endpoint", endpoint, "offload", "status")).isEqualTo(2);
            }
            assertThat(server.getRequestCount()).isZero();
        }
    }
}
