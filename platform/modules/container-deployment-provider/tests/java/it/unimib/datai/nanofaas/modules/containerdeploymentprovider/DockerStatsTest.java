package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import com.sun.net.httpserver.HttpServer;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** The usage of a container, over a socket, from both ways of driving Docker. */
class DockerStatsTest {
    /** Tried with Docker 29: it adds TLS for a context with certificates or that skips their verification. */
    private static final String CONTEXT_FORMAT =
            "{{.Endpoints.docker.Host}}{{if or .TLSMaterial .Endpoints.docker.SkipTLSVerify}} TLS{{end}}";

    private final List<String> requests = new ArrayList<>();
    private final List<List<String>> commands = new ArrayList<>();
    private String answer;
    private HttpServer daemon;
    private String context;

    @BeforeEach
    void startDaemon() throws IOException {
        answer = new String(getClass().getResourceAsStream("/docker-stats.json").readAllBytes(), StandardCharsets.UTF_8);
        daemon = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        daemon.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(answer.contains("\"message\"") ? 404 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        daemon.start();
        context = "tcp://127.0.0.1:" + daemon.getAddress().getPort();
    }

    @AfterEach
    void stopDaemon() {
        daemon.stop(0);
    }

    @Test
    void aRealAnswerGivesCpuAndMemoryWithoutTheFileCache() {
        Instant before = Instant.now();
        var usage = cli("docker").usage("nanofaas-echo-r1");
        // The clock of Docker can be far from this one, as in a virtual machine after a sleep.
        assertThat(usage.at()).isBetween(before, Instant.now());
        assertThat(usage).isEqualTo(new ReplicaUsage("f2d4bd6b143a2cf8440a070e14b6070174fbd3715fd3fdbb2c8b208d9bacd7c7",
                usage.at(), 0.039058, 34598912 - 503808));
        assertThat(requests).containsExactly("/containers/nanofaas-echo-r1/stats?stream=false&one-shot=true");
    }

    @Test
    void theSecondVersionOfCgroupsIsNotTheOnlyOne() {
        answer = """
                {"id": "a", "read": "2026-12-27T08:28:00Z", "cpu_stats": {"cpu_usage": {"total_usage": 5000000000}},
                 "memory_stats": {"usage": 1000, "stats": {"cache": 700, "total_inactive_file": 300, "inactive_file": 0}}}""";
        var usage = cli("docker").usage("x");
        assertThat(usage).isEqualTo(new ReplicaUsage("a", usage.at(), 5, 700));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"message\": \"No such container: nanofaas-echo-r1\"}",
            // A container that stopped while it was read.
            "{\"id\":\"a\",\"read\":\"0001-01-01T00:00:00Z\",\"cpu_stats\":{\"cpu_usage\":{\"total_usage\":0}},\"memory_stats\":{}}",
            "{\"id\":\"a\",\"read\":\"2026-12-27T08:28:00Z\",\"cpu_stats\":{\"cpu_usage\":{\"total_usage\":7}},\"memory_stats\":{\"usage\":5}}",
            "{\"id\":\"a\",\"read\":\"2026-12-27T08:28:00Z\",\"memory_stats\":{\"usage\":5,\"stats\":{\"inactive_file\":1}}}",
            "not json"})
    void whatDockerDoesNotSayIsAnErrorAndNeverZero(String incomplete) {
        answer = incomplete;
        var docker = cli("docker");
        assertThatThrownBy(() -> docker.usage("nanofaas-echo-r1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("nanofaas-echo-r1");
    }

    @Test
    void theCommandLineSaysWhichDockerToAsk() {
        var adapter = cli("docker");
        adapter.usage("x");
        adapter.usage("x");
        assertThat(commands).containsExactly(List.of("docker", "context", "inspect", "--format", CONTEXT_FORMAT));
    }

    /** With Docker down every replica fails, and one question for each would take most of the reading. */
    @ParameterizedTest
    @ValueSource(strings = {"tcp://127.0.0.1:1", "ssh://me@far"})
    void theContainersOfOneReadingShareTheQuestion(String address) {
        context = address;
        var adapter = cli("docker");
        var first = catchThrowable(() -> adapter.usage("a"));
        var second = catchThrowable(() -> adapter.usage("b"));
        assertThat(first).isNotNull().hasSameClassAs(second);
        assertThat(commands).hasSize(1);
    }

    /** The same command would now act on another Docker. */
    @Test
    void afterAFailureTheAddressIsAskedAgain() {
        var adapter = cli("docker");
        adapter.askAgainAfter = Duration.ZERO;
        String here = context;
        context = "tcp://127.0.0.1:1";
        assertThatThrownBy(() -> adapter.usage("x")).isInstanceOf(IllegalStateException.class);
        context = here;
        assertThat(adapter.usage("x").cpuSeconds()).isPositive();
        assertThat(commands).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ssh://me@far", "npipe:////./pipe/docker_engine", "", "unix://", "tcp://far:2376 TLS"})
    void anAddressItCannotReadIsNotSupported(String address) {
        context = address;
        var docker = cli("docker");
        assertThatThrownBy(() -> docker.usage("x"))
                .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining(address);
    }

    @Test
    void aCommandWithoutContextsIsNotSupported() {
        context = null;
        var podman = cli("podman");
        assertThatThrownBy(() -> podman.usage("x"))
                .isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("podman");
    }

    @Test
    void warningsBeforeTheAddressAreSkipped() {
        context = "Warning: DOCKER_HOST environment variable overrides the active context.\n" + context + "\n";
        assertThat(cli("docker").usage("x").cpuSeconds()).isPositive();
    }

    private CliContainerRuntimeAdapter cli(String command) {
        return new CliContainerRuntimeAdapter(command, arguments -> {
            commands.add(arguments);
            return context == null ? ExecutionResult.failure(125, "unknown command") : new ExecutionResult(0, context);
        }, null, "127.0.0.1", () -> 18080);
    }
}
