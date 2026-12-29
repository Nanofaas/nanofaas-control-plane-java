package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Podman 4.9 on cgroup v2: {@code context inspect} prints nothing, and exits with 0. */
class CgroupUsageTest {
    private static final List<String> CONTEXT =
            List.of("podman", "context", "inspect", "--format",
                    "{{.Endpoints.docker.Host}}{{if or .TLSMaterial .Endpoints.docker.SkipTLSVerify}} TLS{{end}}");

    @TempDir
    private Path cgroups;
    private final Map<String, String> inspected = new HashMap<>();
    private final List<List<String>> commands = new ArrayList<>();
    private CliContainerRuntimeAdapter podman;

    @BeforeEach
    void startPodman() {
        podman = new CliContainerRuntimeAdapter("podman", command -> {
            commands.add(command);
            if (command.equals(CONTEXT)) {
                return new ExecutionResult(0, "");
            }
            String answer = inspected.get(command.getLast());
            return answer == null ? ExecutionResult.failure(125, "no such container") : new ExecutionResult(0, answer);
        }, null, "127.0.0.1", () -> 18080);
        podman.cgroups = cgroups.toString();
    }

    @Test
    void theKernelSaysCpuAndMemoryWithoutTheFileCache() throws IOException {
        Path cgroup = running("nanofaas-echo-r1", "8c1f", 270_801, 120_909_824, 64_839_680);
        Instant before = Instant.now();
        var usage = CgroupUsage.read(cgroup, "8c1f");

        assertThat(usage.replicaId()).isEqualTo("8c1f");
        assertThat(usage.cpuSeconds()).isEqualTo(0.270801);
        assertThat(usage.memoryBytes()).isEqualTo(120_909_824 - 64_839_680);
        assertThat(usage.at()).isBetween(before, Instant.now());
    }

    @ParameterizedTest
    @CsvSource({"cpu.stat, user_usec 5", "memory.stat, anon 5", "memory.current, max", "cpu.stat,", "memory.stat,", "memory.current,"})
    void whatTheKernelDoesNotSayIsAnErrorAndNeverZero(String file, String content) throws IOException {
        Path cgroup = running("nanofaas-echo-r1", "8c1f", 1, 1, 1);
        Files.delete(cgroup.resolve(file));
        if (content != null) {
            Files.writeString(cgroup.resolve(file), content + "\n");
        }
        assertThatThrownBy(() -> CgroupUsage.read(cgroup, "8c1f")).isInstanceOf(IOException.class).hasMessageContaining(file);
    }

    @Test
    void podmanIsAskedOnceForEachContainer() throws IOException {
        running("a", "1", 1_000_000, 100, 0);
        running("b", "2", 2_000_000, 100, 0);
        for (int reading = 0; reading < 3; reading++) {
            assertThat(podman.usage("a").cpuSeconds()).isEqualTo(1);
            assertThat(podman.usage("b").cpuSeconds()).isEqualTo(2);
        }
        assertThat(commands).containsExactly(CONTEXT, inspect("a"), inspect("b"));
    }

    @Test
    void anotherContainerWithTheSameNameIsAnotherReplica() throws IOException {
        Path gone = running("a", "1", 1_000_000, 100, 0);
        assertThat(podman.usage("a").replicaId()).isEqualTo("1");
        for (String file : List.of("cpu.stat", "memory.current", "memory.stat")) {
            Files.delete(gone.resolve(file));
        }
        running("a", "2", 3_000_000, 100, 0);
        assertThat(podman.usage("a").replicaId()).isEqualTo("2");
        assertThat(commands).containsExactly(CONTEXT, inspect("a"), inspect("a"));
    }

    @Test
    void aRemovedContainerIsForgotten() throws IOException {
        running("a", "1", 1_000_000, 100, 0);
        podman.usage("a");
        inspected.put("a", "2 /machine.slice/libpod-2.scope");
        podman.removeContainer("a");
        assertThatThrownBy(() -> podman.usage("a")).isInstanceOf(IllegalStateException.class);
    }

    /** Rootless Podman without systemd names the cgroup of the session, which holds everything. */
    @ParameterizedTest
    @ValueSource(strings = {"", "/user.slice/user-1000.slice/user@1000.service/user.slice/libpod-session.scope"})
    void aContainerWithoutACgroupOfItsOwnIsAnError(String path) throws IOException {
        running("another", "session", 1, 1, 1);
        inspected.put("a", "a1b2 " + path + "\n");
        assertThatThrownBy(() -> podman.usage("a")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'a'").hasMessageContaining("no cgroup of its own");
    }

    @Test
    void podmanOnAnotherMachineSaysSo() {
        inspected.put("a", "1 /user.slice/libpod-1.scope");
        assertThatThrownBy(() -> podman.usage("a")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("'a'").hasMessageContaining("another machine or uses version 1 of cgroups");
    }

    private Path running(String name, String id, long cpuMicros, long memory, long inactiveFile) throws IOException {
        String path = "/user.slice/user-1000.slice/user@1000.service/user.slice/libpod-" + id + ".scope";
        Path cgroup = Files.createDirectories(cgroups.resolve(path.substring(1)));
        Files.writeString(cgroup.resolve("cpu.stat"), """
                usage_usec %d
                user_usec 201483
                system_usec 69318
                nr_periods 0
                """.formatted(cpuMicros));
        Files.writeString(cgroup.resolve("memory.current"), memory + "\n");
        Files.writeString(cgroup.resolve("memory.stat"), """
                anon 53436416
                file 65032192
                workingset_refault_file 0
                inactive_anon 53415936
                inactive_file %d
                active_file 192512
                """.formatted(inactiveFile));
        inspected.put(name, id + " " + path + "\n");
        return cgroup;
    }

    private static List<String> inspect(String container) {
        return List.of("podman", "container", "inspect", "--format", "{{.Id}} {{.State.CgroupPath}}", container);
    }
}
