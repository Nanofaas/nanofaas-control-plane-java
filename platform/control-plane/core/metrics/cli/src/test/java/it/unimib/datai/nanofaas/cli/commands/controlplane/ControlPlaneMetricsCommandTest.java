package it.unimib.datai.nanofaas.cli.commands.controlplane;

import it.unimib.datai.nanofaas.cli.NanofaasCli;
import it.unimib.datai.nanofaas.cli.testsupport.CliTestSupport;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ControlPlaneMetricsCommandTest {
    private MockWebServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void metricsAsksForTheNamesAndLabelsAndPrintsTheAnswer() throws Exception {
        String rows = "{\"labels\":{\"function\":\"a b\"},\"names\":[\"x_total\",\"y\"],\"rows\":[]}";
        server.enqueue(new MockResponse().setResponseCode(200).setBody(rows));

        CliTestSupport.CommandResult result = CliTestSupport.executeAndCaptureStdout(NanofaasCli.commandLine(),
                "--endpoint", server.url("/").toString(), "control-plane", "metrics",
                "--name", "x_total", "--name", "y", "--label", "function=a b", "--period", "5m", "--step", "30s");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo(rows + System.lineSeparator());
        assertThat(server.takeRequest().getPath())
                .isEqualTo("/v1/metrics?name=x_total&name=y&function=a%20b&period=5m&step=30s");
    }

    @Test
    void metricsLeavesThePeriodAndTheStepToTheControlPlane() throws Exception {
        server.enqueue(new MockResponse().setResponseCode(200).setBody("{}"));

        CliTestSupport.executeAndCaptureStdout(NanofaasCli.commandLine(),
                "--endpoint", server.url("/").toString(), "control-plane", "metrics", "--name", "x_total");

        assertThat(server.takeRequest().getPath()).isEqualTo("/v1/metrics?name=x_total");
    }

    @Test
    void metricsNeedsAName() {
        assertThat(CliTestSupport.executeAndCaptureStdout(NanofaasCli.commandLine(),
                "--endpoint", server.url("/").toString(), "control-plane", "metrics").exitCode()).isEqualTo(2);
        assertThat(server.getRequestCount()).isZero();
    }
}
