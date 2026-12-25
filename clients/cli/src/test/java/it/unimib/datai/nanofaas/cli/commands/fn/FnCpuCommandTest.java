package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.testsupport.CliTestSupport;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;

import static org.assertj.core.api.Assertions.assertThat;

class FnCpuCommandTest {
    private static final String WITH_CPU = """
            openapi: 3.0.0
            paths:
              /v1/functions/{name}/cpu:
                get: {}
                put: {}
            """;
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
    void getPrintsTheStatus() throws Exception {
        enqueue("application/yaml", WITH_CPU);
        enqueue("application/json", "{\"function\":\"echo\",\"limit\":1.5,\"replicas\":3,\"appliedReplicas\":2}");

        var result = CliTestSupport.executeAndCaptureStdout(new CommandLine(new RootCommand()),
                "--endpoint", server.url("/").toString(), "fn", "cpu", "get", "echo");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("\"limit\":1.5").contains("\"replicas\":3").contains("\"appliedReplicas\":2");
        server.takeRequest(); // capability probe
        RecordedRequest get = server.takeRequest();
        assertThat(get.getMethod() + " " + get.getPath()).isEqualTo("GET /v1/functions/echo/cpu");
    }

    @Test
    void setPutsTheLimit() throws Exception {
        enqueue("application/yaml", WITH_CPU);
        enqueue("application/json", "{\"function\":\"echo\",\"limit\":1.5}");

        var result = CliTestSupport.executeAndCaptureStdout(new CommandLine(new RootCommand()),
                "--endpoint", server.url("/").toString(), "fn", "cpu", "set", "echo", "1.5");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("\"limit\":1.5");
        server.takeRequest(); // capability probe
        RecordedRequest put = server.takeRequest();
        assertThat(put.getMethod() + " " + put.getPath()).isEqualTo("PUT /v1/functions/echo/cpu");
        assertThat(put.getBody().readUtf8()).isEqualTo("{\"limit\":1.5}");
    }

    @Test
    void aBuildWithoutCpuControlIsReportedWithoutCallingIt() {
        enqueue("application/yaml", "openapi: 3.0.0\npaths: {}\n");
        var err = new ByteArrayOutputStream();
        var cli = new CommandLine(new RootCommand()).setErr(new PrintWriter(err, true));

        int exit = cli.execute("--endpoint", server.url("/").toString(), "fn", "cpu", "set", "echo", "1.5");

        assertThat(exit).isNotZero();
        assertThat(err.toString()).contains("CPU control is not supported by this control-plane build");
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    private void enqueue(String contentType, String body) {
        server.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", contentType).setBody(body));
    }
}
