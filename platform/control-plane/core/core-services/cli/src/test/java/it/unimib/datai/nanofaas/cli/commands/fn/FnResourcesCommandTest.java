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

class FnResourcesCommandTest {
    private static final String WITH_RESOURCES = """
            openapi: 3.0.0
            paths:
              /v1/functions/{name}/resources:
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
        enqueue("application/yaml", WITH_RESOURCES);
        enqueue("application/json", "{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512},\"replicas\":3,\"appliedReplicas\":2}");

        var result = CliTestSupport.executeAndCaptureStdout(new CommandLine(new RootCommand()),
                "--endpoint", server.url("/").toString(), "fn", "resources", "get", "echo");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}").contains("\"replicas\":3").contains("\"appliedReplicas\":2");
        server.takeRequest(); // capability probe
        RecordedRequest get = server.takeRequest();
        assertThat(get.getMethod() + " " + get.getPath()).isEqualTo("GET /v1/functions/echo/resources");
    }

    @Test
    void setPutsBothLimits() throws Exception {
        enqueue("application/yaml", WITH_RESOURCES);
        enqueue("application/json", "{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");

        var result = CliTestSupport.executeAndCaptureStdout(new CommandLine(new RootCommand()),
                "--endpoint", server.url("/").toString(), "fn", "resources", "set", "echo", "--cpu", "1.5", "--memory", "512");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).contains("\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}");
        server.takeRequest(); // capability probe
        RecordedRequest put = server.takeRequest();
        assertThat(put.getMethod() + " " + put.getPath()).isEqualTo("PUT /v1/functions/echo/resources");
        assertThat(put.getBody().readUtf8()).isEqualTo("{\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");
    }

    @Test
    void aBuildWithoutResourceControlIsReportedWithoutCallingIt() {
        enqueue("application/yaml", "openapi: 3.0.0\npaths: {}\n");
        var err = new ByteArrayOutputStream();
        var cli = new CommandLine(new RootCommand()).setErr(new PrintWriter(err, true));

        int exit = cli.execute("--endpoint", server.url("/").toString(), "fn", "resources", "set", "echo", "--cpu", "1.5", "--memory", "512");

        assertThat(exit).isNotZero();
        assertThat(err.toString()).contains("resource control is not supported by this control-plane build");
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void setPutsOnlyTheLimitThatWasGiven() throws Exception {
        for (String[] option : new String[][]{{"--cpu", "1.5", "{\"limits\":{\"cpu\":1.5}}"},
                {"--memory", "512", "{\"limits\":{\"memoryMiB\":512}}"}}) {
            enqueue("application/yaml", WITH_RESOURCES);
            enqueue("application/json", "{\"function\":\"echo\",\"limits\":{\"cpu\":1.5,\"memoryMiB\":512}}");

            var result = CliTestSupport.executeAndCaptureStdout(new CommandLine(new RootCommand()),
                    "--endpoint", server.url("/").toString(), "fn", "resources", "set", "echo", option[0], option[1]);

            assertThat(result.exitCode()).isZero();
            server.takeRequest(); // capability probe
            assertThat(server.takeRequest().getBody().readUtf8()).isEqualTo(option[2]);
        }
    }

    @Test
    void setWithoutALimitIsAUsageError() {
        var err = new ByteArrayOutputStream();
        var cli = new CommandLine(new RootCommand()).setErr(new PrintWriter(err, true));

        int exit = cli.execute("--endpoint", server.url("/").toString(), "fn", "resources", "set", "echo");

        assertThat(exit).isEqualTo(CommandLine.ExitCode.USAGE);
        assertThat(err.toString()).contains("--cpu").contains("--memory");
        assertThat(server.getRequestCount()).isZero();
    }

    private void enqueue(String contentType, String body) {
        server.enqueue(new MockResponse().setResponseCode(200).addHeader("Content-Type", contentType).setBody(body));
    }
}
