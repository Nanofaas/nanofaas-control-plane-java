package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.containerdeployment.LocalManagedDeploymentProvider;
import it.unimib.datai.nanofaas.containerdeployment.ContainerRuntimeAdapter;
import it.unimib.datai.nanofaas.containerdeployment.ContainerInstanceSpec;
import it.unimib.datai.nanofaas.containerdeployment.ManagedContainer;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerPort;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.core.command.PullImageResultCallback;
import com.github.dockerjava.transport.DockerHttpClient;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

final class DockerJavaContainerRuntimeAdapter implements ContainerRuntimeAdapter, AutoCloseable {

    private final DockerClient client;

    it.unimib.datai.nanofaas.deploymentproviderapi.ImageInventorySource imageInventorySource() {
        return new DockerImageInventorySource(client);
    }
    private final String networkName;
    private final String cpuset;
    private final String bindHost;
    private final PortAllocator portAllocator;
    private final boolean strictMemory;

    DockerJavaContainerRuntimeAdapter(DockerClient client) {
        this(client, null);
    }

    DockerJavaContainerRuntimeAdapter(DockerClient client, String networkName) {
        this(client, networkName, null);
    }

    DockerJavaContainerRuntimeAdapter(DockerClient client, String networkName, String cpuset) {
        this(client, networkName, cpuset, "127.0.0.1", new EphemeralPortAllocator("127.0.0.1"));
    }

    DockerJavaContainerRuntimeAdapter(DockerClient client, String networkName, String cpuset,
                                      String bindHost, PortAllocator portAllocator) {
        this(client, networkName, cpuset, bindHost, portAllocator, false);
    }

    DockerJavaContainerRuntimeAdapter(DockerClient client, String networkName, String cpuset,
                                      String bindHost, PortAllocator portAllocator, boolean strictMemory) {
        this.bindHost = bindHost;
        this.portAllocator = portAllocator;
        this.client = client;
        this.networkName = networkName;
        this.cpuset = cpuset;
        this.strictMemory = strictMemory;
    }

    @Override
    public boolean isAvailable() {
        try {
            client.pingCmd().exec();
            return true;
        } catch (RuntimeException _) {
            return false;
        }
    }

    @Override
    public void pullImage(String image) {
        if(image.matches("sha256:[0-9a-f]{64}")) {
            if(!image.equals(client.inspectImageCmd(image).exec().getId())) throw new IllegalStateException("local immutable image ID mismatch");
            return;
        }
        try {
            client.pullImageCmd(image).exec(new PullImageResultCallback()).awaitCompletion();
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while pulling image '" + image + "'");
        }
    }

    @Override
    public ManagedContainer runContainer(ContainerInstanceSpec spec) {
        if (strictMemory && (spec.resources() == null || spec.resources().limits() == null
                || spec.resources().limits().memoryMiB() == null
                || spec.resources().limits().memoryMiB() <= 0)) {
            throw new IllegalArgumentException("strict memory requires a positive memory limit");
        }
        Integer hostPort = networkName == null ? portAllocator.nextPort() : null;
        ExposedPort functionPort = ExposedPort.tcp(8080);
        HostConfig hostConfig = HostConfig.newHostConfig();
        if (networkName == null) {
            hostConfig.withPortBindings(new PortBinding(
                    CliContainerRuntimeAdapter.publishAddress(bindHost) == null ? Ports.Binding.bindPort(hostPort)
                            : Ports.Binding.bindIpAndPort(CliContainerRuntimeAdapter.publishAddress(bindHost), hostPort),
                    functionPort
            ));
        } else {
            hostConfig.withNetworkMode(networkName);
        }
        addResourceLimits(hostConfig, spec.resources());
        if (cpuset != null && !cpuset.isBlank()) {
            // Every function on the same cores, so the platform's capacity is something they
            // have to divide rather than something each is capped against independently.
            hostConfig.withCpusetCpus(cpuset);
        }

        try (CreateContainerCmd create = client.createContainerCmd(spec.image())
                .withName(spec.containerName())
                .withExposedPorts(functionPort)
                .withHostConfig(hostConfig)
                .withLabels(spec.labels())
                .withEnv(environment(spec.env()))) {
            if (spec.command() != null && !spec.command().isEmpty()) {
                create.withCmd(spec.command());
            }

            CreateContainerResponse created;
            try {
                created = create(create, spec.image());
            } catch (com.github.dockerjava.api.exception.ConflictException conflict) {
                throw new it.unimib.datai.nanofaas.containerdeployment.ContainerNameConflictException(spec.containerName(), conflict);
            }
            client.startContainerCmd(created.getId()).exec();
        }
        return new ManagedContainer(spec.containerName(),
                LocalManagedDeploymentProvider.replicaIndex(spec.containerName()),
                baseUrl(spec.containerName(), hostPort), true);
    }

    /** An image that somebody deleted since the registration is downloaded again, like the CLI does by itself. */
    private CreateContainerResponse create(CreateContainerCmd create, String image) {
        try {
            return create.exec();
        } catch (NotFoundException _) {
            pullImage(image);
            return create.exec();
        }
    }

    @Override
    public void removeContainer(String containerName) {
        try {
            client.removeContainerCmd(containerName).withForce(true).exec();
        } catch (NotFoundException _) {
            // Removal is idempotent.
        }
    }

    @Override
    public boolean supportsResourceUpdate() {
        return true;
    }

    @Override
    public OptionalInt cpuCeiling() {
        try {
            Integer cpus = client.infoCmd().exec().getNCPU();
            return cpus == null || cpus < 1 ? OptionalInt.empty() : OptionalInt.of(cpus);
        } catch (RuntimeException _) {
            return OptionalInt.empty();   // the update itself reports what is wrong with the daemon
        }
    }

    /** Not from inspect: Podman answers this API too, there with the limit the container was created with. */
    @Override
    public long memoryLimitBytes(String containerName) {
        return memoryStatistic(containerName, "limit");
    }

    @Override
    public long memoryUsageBytes(String containerName) {
        return memoryStatistic(containerName, "usage");
    }

    private long memoryStatistic(String containerName, String name) {
        JsonNode body = DockerStats.read(http(), containerName);
        JsonNode bytes = body.path("memory_stats").path(name);
        if (!bytes.canConvertToLong()) {
            throw new IllegalStateException("Docker does not report the memory of container '" + containerName
                    + "': " + body.path("message").asString("it is not running"));
        }
        return bytes.asLong();
    }

    @Override
    public ReplicaUsage usage(String containerName) {
        return DockerStats.usage(http(), containerName);
    }

    private DockerHttpClient http() {
        return ((DockerClientImpl) client).getHttpClient();
    }

    @Override
    public void updateResources(String containerName, ResourceSpec resources) {
        ResourceQuantity limits = resources.limits();
        try (var update = client.updateContainerCmd(containerName)) {
            if (resources.requests() != null && resources.requests().cpu() != null) {
                update.withCpuShares(cpuShares(resources.requests().cpu()));
            }
            if (limits.cpu() != null) {
                update.withNanoCPUs(nanoCpus(limits.cpu()));
            }
            if (limits.memoryMiB() != null) {
                // The reservation never changes: a request that is not the limit stays as declared.
                long memory = mebibytes(limits.memoryMiB());
                // Docker refuses a memory limit above the swap limit, so both move. Twice the memory
                // is what it gives a container created without one.
                update.withMemory(memory).withMemorySwap(strictMemory ? memory : 2 * memory);
            }
            update.exec();
        }
    }

    @Override
    public List<ManagedContainer> listManagedContainers(String functionName) {
        return client.listContainersCmd()
                .withShowAll(true)
                .withLabelFilter(Map.of(
                        LocalManagedDeploymentProvider.MANAGED_LABEL, "true",
                        LocalManagedDeploymentProvider.FUNCTION_LABEL, functionName))
                .exec().stream()
                .map(this::toManagedContainer)
                .toList();
    }

    private ManagedContainer toManagedContainer(Container container) {
        String name = containerName(container);
        return new ManagedContainer(
                name,
                LocalManagedDeploymentProvider.replicaIndex(name),
                baseUrl(name, publishedHostPort(container)),
                "running".equalsIgnoreCase(container.getState()),
                container.getLabels() == null ? null : container.getLabels().get(LocalManagedDeploymentProvider.TEMPLATE_LABEL));
    }

    private String baseUrl(String name, Integer hostPort) {
        if (networkName != null) {
            return "http://" + name + ":8080";
        }
        return hostPort == null ? null : "http://" + bindHost + ":" + hostPort;
    }

    private static String containerName(Container container) {
        String[] names = container.getNames();
        if (names == null || names.length == 0) {
            return "";
        }
        String name = names[0];
        return name.startsWith("/") ? name.substring(1) : name;
    }

    private static Integer publishedHostPort(Container container) {
        ContainerPort[] ports = container.getPorts();
        if (ports == null) {
            return null;
        }
        for (ContainerPort port : ports) {
            if ("tcp".equalsIgnoreCase(port.getType()) && Integer.valueOf(8080).equals(port.getPrivatePort())) {
                return port.getPublicPort();
            }
        }
        return null;
    }

    @Override
    public void close() throws Exception {
        client.close();
    }

    private static List<String> environment(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return List.of();
        }
        return env.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(Comparator.naturalOrder()))
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .toList();
    }

    private void addResourceLimits(HostConfig hostConfig, ResourceSpec resources) {
        if (resources == null) {
            return;
        }
        ResourceQuantity requests = resources.requests();
        ResourceQuantity limits = resources.limits();
        if (requests != null && requests.cpu() != null) {
            hostConfig.withCpuShares(cpuShares(requests.cpu()));
        }
        if (limits != null && limits.cpu() != null) {
            hostConfig.withNanoCPUs(nanoCpus(limits.cpu()));
        }
        if (requests != null && requests.memoryMiB() != null
                && (limits == null || !requests.memoryMiB().equals(limits.memoryMiB()))) {
            hostConfig.withMemoryReservation(mebibytes(requests.memoryMiB()));
        }
        if (limits != null && limits.memoryMiB() != null) {
            hostConfig.withMemory(mebibytes(limits.memoryMiB()));
            if (strictMemory) {
                hostConfig.withMemorySwap(mebibytes(limits.memoryMiB()));
            }
        }
    }

    private static int cpuShares(BigDecimal cores) {
        return Math.max(2, cores.multiply(BigDecimal.valueOf(1024)).setScale(0, RoundingMode.HALF_UP).intValueExact());
    }

    private static long nanoCpus(BigDecimal cores) {
        return cores.multiply(BigDecimal.valueOf(1_000_000_000L)).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static long mebibytes(int value) {
        return Math.multiplyExact(value, 1024L * 1024L);
    }
}
