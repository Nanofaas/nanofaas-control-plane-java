package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.LocalManagedDeploymentProvider;
import it.unimib.datai.nanofaas.containerdeployment.ContainerRuntimeAdapter;
import it.unimib.datai.nanofaas.containerdeployment.ContainerInstanceSpec;
import it.unimib.datai.nanofaas.containerdeployment.ManagedContainer;

import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.zerodep.ZerodepDockerHttpClient;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class CliContainerRuntimeAdapter implements ContainerRuntimeAdapter, AutoCloseable {

    private record PodmanContainer(String id, Path cgroup) { }

    /** The address, and TLS after it when the command uses it: then a plain connection gets no answer. */
    private static final String DOCKER_ADDRESS =
            "{{.Endpoints.docker.Host}}{{if or .TLSMaterial .Endpoints.docker.SkipTLSVerify}} TLS{{end}}";
    private static final Pattern MEMORY_USAGE = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*([kKMGT]?i?B)");

    private final String runtimeAdapter;
    private final CliCommandExecutor executor;
    private DockerHttpClient docker;
    private String dockerAddress;
    private volatile String withoutDocker;
    private boolean dockerElsewhere;
    private volatile boolean askAgain = true;
    private Long askedAt;
    /** Shorter than the time between two readings: the containers of one reading share the question. */
    Duration askAgainAfter = Duration.ofSeconds(10);
    private final Map<String, PodmanContainer> podmanContainers = new ConcurrentHashMap<>();
    String cgroups = "/sys/fs/cgroup";
    private final String cpuset;
    private final String bindHost;

    /**
     * The host address to publish a function port on: {@code bindHost} is where the control plane
     * connects, and also where the port is bound when it is an IP literal ({@code localhost} binds
     * loopback). A name such as {@code host.docker.internal} cannot be bound, so the runtime's
     * default applies to it, as it did to every value before (#309).
     */
    static String publishAddress(String bindHost) {
        if (bindHost == null || bindHost.isBlank()) return null;
        String host = bindHost.strip();
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.equalsIgnoreCase("localhost")) return "127.0.0.1";
        try {
            java.net.InetAddress.ofLiteral(host); // validates; the configured form is kept
            return host;
        } catch (IllegalArgumentException _) {
            return null;
        }
    }
    private final PortAllocator portAllocator;
    private final boolean strictMemory;

    CliContainerRuntimeAdapter(String runtimeAdapter, CliCommandExecutor executor, String cpuset,
                               String bindHost, PortAllocator portAllocator) {
        this(runtimeAdapter, executor, cpuset, bindHost, portAllocator, false);
    }

    CliContainerRuntimeAdapter(String runtimeAdapter, CliCommandExecutor executor, String cpuset,
                               String bindHost, PortAllocator portAllocator, boolean strictMemory) {
        this.bindHost = bindHost;
        this.portAllocator = portAllocator;
        this.runtimeAdapter = runtimeAdapter == null || runtimeAdapter.isBlank() ? "docker" : runtimeAdapter.trim();
        this.executor = executor;
        this.cpuset = cpuset == null || cpuset.isBlank() ? null : cpuset.trim();
        this.strictMemory = strictMemory;
    }

    @Override
    public boolean isAvailable() {
        return executor.run(List.of(runtimeAdapter, "version")).isSuccess();
    }

    @Override
    public void pullImage(String image) {
        if(image.matches("sha256:[0-9a-f]{64}")) {
            var inspect=executor.run(List.of(runtimeAdapter,"image","inspect","--format","{{.Id}}",image));
            String id=inspect.isSuccess()?inspect.output().trim():"";
            // Docker prints the sha256: prefix; Podman prints the same 64 digits without it.
            if(!image.equals(id) && !image.equals("sha256:"+id)) throw new IllegalStateException("local immutable image ID unavailable or mismatched");
            return;
        }
        ExecutionResult result = executor.run(List.of(runtimeAdapter, "pull", image));
        if (!result.isSuccess()) {
            throw new IllegalStateException("Failed to pull image '" + image + "': " + result.output());
        }
    }

    @Override
    public ManagedContainer runContainer(ContainerInstanceSpec spec) {
        if (strictMemory && (spec.resources() == null || spec.resources().limits() == null
                || spec.resources().limits().memoryMiB() == null
                || spec.resources().limits().memoryMiB() <= 0)) {
            throw new IllegalArgumentException("strict memory requires a positive memory limit");
        }
        int hostPort = portAllocator.nextPort();

        List<String> command = new ArrayList<>();
        command.add(runtimeAdapter);
        command.add("run");
        command.add("-d");
        command.add("--name");
        command.add(spec.containerName());
        command.add("-p");
        String address = publishAddress(bindHost);
        if (address == null) {
            command.add(hostPort + ":8080");
        } else {
            command.add((address.contains(":") ? "[" + address + "]" : address) + ":" + hostPort + ":8080");
        }
        addResourceFlags(command, spec.resources());
        if (cpuset != null) {
            // Every function on the same cores, so the platform's capacity is something they
            // have to divide rather than something each is capped against independently.
            command.add("--cpuset-cpus");
            command.add(cpuset);
        }
        spec.env().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    command.add("-e");
                    command.add(entry.getKey() + "=" + entry.getValue());
                });
        spec.labels().entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .forEach(entry -> {
                    command.add("--label");
                    command.add(entry.getKey() + "=" + entry.getValue());
                });
        command.add(spec.image());
        if (spec.command() != null && !spec.command().isEmpty()) {
            command.addAll(spec.command());
        }

        ExecutionResult result = executor.run(command);
        if (!result.isSuccess()) {
            if (result.output().contains("already in use") || result.output().contains("already exists")) {
                throw new it.unimib.datai.nanofaas.containerdeployment.ContainerNameConflictException(spec.containerName(), null);
            }
            throw new IllegalStateException("Failed to start container '" + spec.containerName() + "': " + result.output());
        }
        return new ManagedContainer(spec.containerName(),
                LocalManagedDeploymentProvider.replicaIndex(spec.containerName()), baseUrl(hostPort), true);
    }

    @Override
    public boolean supportsResourceUpdate() {
        return true;
    }

    @Override
    public OptionalInt cpuCeiling() {
        // Podman has no such field, and no such range either.
        ExecutionResult info = executor.run(List.of(runtimeAdapter, "info", "--format", "{{.NCPU}}"));
        String cpus = info.isSuccess() ? info.output().strip() : "";
        return cpus.matches("[1-9]\\d{0,5}") ? OptionalInt.of(Integer.parseInt(cpus)) : OptionalInt.empty();
    }

    @Override
    public long memoryLimitBytes(String containerName) {
        ExecutionResult answer = executor.run(List.of(runtimeAdapter, "container", "inspect", "--format",
                "{{.HostConfig.Memory}} {{.HostConfig.Runtime}}", containerName));
        // "oci" is Podman: up to version 4 it goes on showing the limit the container was created with.
        // Docker has no such field in its statistics, which take it a second.
        if (answer.isSuccess() && answer.output().strip().endsWith(" oci")) {
            answer = executor.run(List.of(
                    runtimeAdapter, "stats", "--no-stream", "--format", "{{.MemLimit}}", containerName));
        }
        String limit = answer.output() == null ? "" : answer.output().strip().split(" ")[0];
        if (!answer.isSuccess() || !limit.matches("[1-9]\\d{0,17}")) {
            throw new IllegalStateException("Cannot read the memory limit of container '" + containerName + "': " + answer.output());
        }
        return Long.parseLong(limit);
    }

    /**
     * What {@code stats} prints: rounded, and in Docker without the file cache the kernel can drop
     * at once.
     */
    @Override
    public long memoryUsageBytes(String containerName) {
        ExecutionResult stats = executor.run(List.of(
                runtimeAdapter, "stats", "--no-stream", "--format", "{{.MemUsage}}", containerName));
        Matcher usage = MEMORY_USAGE.matcher(stats.output() == null ? "" : stats.output().strip());
        long bytes = stats.isSuccess() && usage.lookingAt() ? bytes(usage) : 0;
        // A container that runs holds some memory: zero is what a stopped one prints.
        if (bytes <= 0) {
            throw new IllegalStateException("Cannot read the memory of container '" + containerName + "': " + stats.output());
        }
        return bytes;
    }

    /** {@code docker stats} rounds and has no total of the CPU time: the API of the same Docker does. */
    @Override
    public ReplicaUsage usage(String containerName) {
        DockerHttpClient client = podmanContainers.containsKey(containerName) ? null : docker();
        if (client == null) {
            return podmanUsage(containerName);
        }
        try {
            return DockerStats.usage(client, containerName);
        } catch (IllegalStateException failure) {
            askAgain = true;
            throw failure;
        }
    }

    /** The memory {@code podman stats} prints is only a part of what other runtimes count: the kernel has it all. */
    private ReplicaUsage podmanUsage(String containerName) {
        PodmanContainer known = podmanContainers.get(containerName);
        if (known != null) {
            try {
                return CgroupUsage.read(known.cgroup(), known.id());
            } catch (IOException _) {
                // It stopped, and another one may have its name.
                podmanContainers.remove(containerName);
            }
        }
        ExecutionResult inspect = executor.run(List.of(
                runtimeAdapter, "container", "inspect", "--format", "{{.Id}} {{.State.CgroupPath}}", containerName));
        String[] answer = inspect.output() == null ? new String[0] : inspect.output().strip().split(" ");
        if (!inspect.isSuccess() || answer[0].isEmpty()) {
            throw new UnsupportedOperationException(withoutDocker + "; 'container inspect' answered: " + inspect.output());
        }
        if (answer.length != 2 || !answer[1].contains(answer[0])) {
            throw new IllegalStateException("container '" + containerName + "' has no cgroup of its own, but '"
                    + (answer.length == 2 ? answer[1] : "") + "': it is not running, or Podman runs without root and"
                    + " without systemd");
        }
        var found = new PodmanContainer(answer[0], Path.of(cgroups, answer[1]));
        try {
            ReplicaUsage usage = CgroupUsage.read(found.cgroup(), found.id());
            podmanContainers.put(containerName, found);
            return usage;
        } catch (IOException failure) {
            throw new IllegalStateException("cannot read the usage of container '" + containerName
                    + "': Podman runs on another machine or uses version 1 of cgroups (" + failure.getMessage() + ")", failure);
        }
    }

    /**
     * The Docker this command acts on, asked again after a failure: its context may have changed.
     * Null when the command has no Docker at all, as Podman.
     */
    private synchronized DockerHttpClient docker() {
        if (askAgain && (askedAt == null || System.nanoTime() - askedAt >= askAgainAfter.toNanos())) {
            askedAt = System.nanoTime();
            ExecutionResult context = executor.run(List.of(
                    runtimeAdapter, "context", "inspect", "--format", DOCKER_ADDRESS));
            String address = context.output() == null ? "" : context.output().strip().lines()
                    .reduce("", (_, line) -> line.strip());
            askAgain = !context.isSuccess() || !address.matches("unix:///\\S+|tcp://\\S+");
            withoutDocker = askAgain ? "the usage of containers needs the API of Docker without TLS, and '"
                    + runtimeAdapter + " context inspect' answered: " + context.output() : null;
            dockerElsewhere = askAgain && address.contains("://");
            if (!askAgain && (docker == null || !address.equals(dockerAddress))) {
                close();
                docker = new ZerodepDockerHttpClient.Builder().dockerHost(URI.create(address))
                        .connectionTimeout(Duration.ofSeconds(2)).responseTimeout(Duration.ofSeconds(4)).build();
                dockerAddress = address;
            }
        }
        if (dockerElsewhere) {
            throw new UnsupportedOperationException(withoutDocker);
        }
        return withoutDocker == null ? docker : null;
    }

    @Override
    public synchronized void close() {
        if (docker != null) {
            try {
                docker.close();
            } catch (IOException _) {
                // Nothing else uses it.
            }
            docker = null;
        }
    }

    /** Docker prints 1.5MiB, Podman 1.573MB. */
    private static long bytes(Matcher quantity) {
        int power = "BKMGT".indexOf(Character.toUpperCase(quantity.group(2).charAt(0)));
        return new BigDecimal(quantity.group(1))
                .multiply(BigDecimal.valueOf(quantity.group(2).contains("i") ? 1024 : 1000).pow(power))
                .setScale(0, RoundingMode.CEILING).longValueExact();
    }

    @Override
    public void updateResources(String containerName, ResourceSpec resources) {
        List<String> command = new ArrayList<>(List.of(runtimeAdapter, "update"));
        addResourceFlags(command, resources);
        if (resources.limits().memoryMiB() != null && !strictMemory) {
            // Docker refuses a memory limit above the swap limit, so both move. Twice the memory is
            // what the runtime gives a container created without one.
            command.add("--memory-swap");
            command.add(2L * resources.limits().memoryMiB() + "m");
        }
        command.add(containerName);
        ExecutionResult result = executor.run(command);
        if (!result.isSuccess()) {
            throw new IllegalStateException("Failed to update the limits of container '" + containerName + "': " + result.output());
        }
    }

    private void addResourceFlags(List<String> command, ResourceSpec resources) {
        if (resources == null) {
            return;
        }
        ResourceQuantity requests = resources.requests();
        ResourceQuantity limits = resources.limits();
        if (requests != null && requests.cpu() != null) {
            int shares = Math.max(2, requests.cpu().multiply(BigDecimal.valueOf(1024))
                    .setScale(0, RoundingMode.HALF_UP).intValueExact());
            command.add("--cpu-shares");
            command.add(Integer.toString(shares));
        }
        if (limits != null && limits.cpu() != null) {
            command.add("--cpus");
            command.add(limits.cpu().stripTrailingZeros().toPlainString());
        }
        if (requests != null && requests.memoryMiB() != null
                && (limits == null || !requests.memoryMiB().equals(limits.memoryMiB()))) {
            command.add("--memory-reservation");
            command.add(requests.memoryMiB() + "m");
        }
        if (limits != null && limits.memoryMiB() != null) {
            command.add("--memory");
            command.add(limits.memoryMiB() + "m");
            if (strictMemory) {
                command.add("--memory-swap");
                command.add(limits.memoryMiB() + "m");
            }
        }
    }

    @Override
    public void removeContainer(String containerName) {
        podmanContainers.remove(containerName);
        ExecutionResult removal = executor.run(List.of(runtimeAdapter, "rm", "-f", containerName));
        if (removal.isSuccess()) {
            return;
        }
        // An unsuccessful removal is idempotent only when a successful inventory proves absence.
        // Do not infer absence from daemon errors, timeouts or localized error text.
        ExecutionResult inventory = executor.run(List.of(runtimeAdapter, "ps", "-a", "--format", "{{.Names}}"));
        if (inventory.isSuccess() && inventory.output().lines().map(String::strip).noneMatch(containerName::equals)) {
            return;
        }
        IllegalStateException failure = new IllegalStateException("Failed to remove container '" + containerName + "': " + removal.output());
        if (!inventory.isSuccess()) {
            failure.addSuppressed(new IllegalStateException("Could not confirm container absence: " + inventory.output()));
        }
        throw failure;
    }

    @Override
    public List<ManagedContainer> listManagedContainers(String functionName) {
        ExecutionResult listing = executor.run(List.of(
                runtimeAdapter, "ps", "-a",
                "--filter", "label=" + LocalManagedDeploymentProvider.MANAGED_LABEL + "=true",
                "--filter", "label=" + LocalManagedDeploymentProvider.FUNCTION_LABEL + "=" + functionName,
                "--format", "{{.Names}}\t{{.State}}"));
        if (!listing.isSuccess()) {
            throw new IllegalStateException("Failed to list managed containers of '" + functionName + "': " + listing.output());
        }

        List<ManagedContainer> containers = new ArrayList<>();
        for (String line : listing.output().lines().toList()) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            String name = fields[0].strip();
            boolean running = fields.length >= 2 && running(fields[1].strip());
            containers.add(new ManagedContainer(
                    name,
                    LocalManagedDeploymentProvider.replicaIndex(name),
                    running ? baseUrl(publishedPort(name)) : null,
                    running,
                    running ? template(name) : null));
        }
        return containers;
    }

    /**
     * The revision a container was started from, or null when it carries none. Inspected, because
     * {@code podman ps} 4.9 has no {{.Label}} and renders {{.Labels}} differently from Docker. A
     * lookup that fails is an error: read as an absence, it makes reconcile replace a good replica.
     */
    private String template(String containerName) {
        ExecutionResult label = executor.run(List.of(runtimeAdapter, "container", "inspect",
                "--format", "{{index .Config.Labels \"" + LocalManagedDeploymentProvider.TEMPLATE_LABEL + "\"}}",
                containerName));
        if (!label.isSuccess()) {
            throw new IllegalStateException("cannot read the labels of " + containerName + ": " + label.output());
        }
        return label.output().isBlank() ? null : label.output().strip();
    }

    /**
     * Docker's {{.State}} says {@code running}; Podman 4.3 renders a running container as
     * {@code Up <duration> ago} and a paused or stopped one differently, so neither form is adopted.
     */
    private static boolean running(String state) {
        return "running".equalsIgnoreCase(state) || state.startsWith("Up ") && state.endsWith(" ago");
    }

    private String baseUrl(Integer hostPort) {
        return hostPort == null ? null : "http://" + bindHost + ":" + hostPort;
    }

    /**
     * The host port the container's 8080 is published on, or null when the runtime reports that it
     * is not published. A lookup that keeps failing for another reason is an error (#312): read as
     * an absence, it makes reconcile remove a running replica it merely could not observe.
     */
    private Integer publishedPort(String containerName) {
        ExecutionResult port;
        int attempts = 0;
        // A transient `docker port` miss (CLI hiccup) is retried briefly.
        do {
            port = executor.run(List.of(runtimeAdapter, "port", containerName, "8080/tcp"));
            if (port.isSuccess()) {
                String output = port.output().strip();
                if (output.isEmpty()) return null;
                // Docker lists one line per address family; any of them names the port.
                String first = output.lines().findFirst().orElseThrow().strip();
                try {
                    return Integer.parseInt(first.substring(first.lastIndexOf(':') + 1));
                } catch (NumberFormatException _) {
                    throw new IllegalStateException("cannot read the published port of " + containerName + ": " + first);
                }
            }
            if (notPublished(port.output())) return null;
            attempts++;
        } while (attempts < 3);
        throw new IllegalStateException("cannot observe the published port of " + containerName + ": " + port.output());
    }

    /** Docker: "No public port '8080/tcp' published for x"; Podman: "failed to find published port". */
    private static boolean notPublished(String output) {
        String text = output == null ? "" : output.toLowerCase(java.util.Locale.ROOT);
        return text.contains("no public port") || text.contains("failed to find published port");
    }
}
