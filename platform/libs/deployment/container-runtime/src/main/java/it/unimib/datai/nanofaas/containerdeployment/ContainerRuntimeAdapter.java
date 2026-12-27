package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import java.util.List;
import java.util.OptionalInt;

public interface ContainerRuntimeAdapter {
    boolean isAvailable();

    void pullImage(String image);

    /**
     * Starts the requested container and returns its nonblank base URL, reachable from the control plane.
     * Ownership must remain discoverable if startup fails after creating a resource.
     */
    ManagedContainer runContainer(ContainerInstanceSpec spec);

    void removeContainer(String containerName);

    /** True when {@link #updateResources} works on a running container. */
    default boolean supportsResourceUpdate() {
        return false;
    }

    /**
     * The highest CPU limit, in cores, the runtime accepts for a container: Docker refuses one above
     * the host's CPU count. Empty when the runtime has no ceiling or did not say.
     */
    default OptionalInt cpuCeiling() {
        return OptionalInt.empty();
    }

    /**
     * The memory limit a running container has now, in bytes.
     *
     * @throws RuntimeException when the runtime does not say: zero would make any limit look higher
     */
    default long memoryLimitBytes(String containerName) {
        throw new UnsupportedOperationException("This container runtime does not report the limits of a container");
    }

    /**
     * The memory a running container holds now, in bytes.
     *
     * @throws RuntimeException when the runtime does not say: zero would make any limit look safe
     */
    default long memoryUsageBytes(String containerName) {
        throw new UnsupportedOperationException("This container runtime does not report the memory of a container");
    }

    /**
     * What a running container has used so far. Its memory does not count the file cache the kernel
     * can drop at once, unlike {@link #memoryUsageBytes}, which decides whether a limit is safe.
     *
     * @throws UnsupportedOperationException when the runtime can never say
     * @throws RuntimeException when it does not say now
     */
    default ReplicaUsage usage(String containerName) {
        throw new UnsupportedOperationException("this container runtime does not report the usage of a container");
    }

    /**
     * Gives a running container the limits, and the requests if any, of {@code resources}, in place:
     * the process keeps running and nothing else about the container changes. A null limit is left
     * alone. A memory limit below {@link #memoryUsageBytes} may kill the process: the caller checks.
     */
    default void updateResources(String containerName, ResourceSpec resources) {
        throw new UnsupportedOperationException("This container runtime cannot change a running container");
    }

    /**
     * Lists resources owned by the function, including stopped or partially removed containers.
     * A container awaiting cleanup must not be reported as running and adoptable.
     */
    List<ManagedContainer> listManagedContainers(String functionName);
}
