package it.unimib.datai.nanofaas.containerdeployment;

import it.unimib.datai.nanofaas.common.model.ResourceSpec;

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

    /** True when {@link #updateCpu} works on a running container. */
    default boolean supportsCpuUpdate() {
        return false;
    }

    /**
     * The highest CPU limit, in cores, the runtime accepts for a container: Docker refuses one above
     * the host's CPU count, or below 0.01. Empty when the runtime has no such range or did not say.
     */
    default OptionalInt cpuCeiling() {
        return OptionalInt.empty();
    }

    /**
     * Gives a running container the CPU limit, and the CPU request if any, of {@code resources}, in
     * place: the process keeps running and nothing else about the container changes.
     */
    default void updateCpu(String containerName, ResourceSpec resources) {
        throw new UnsupportedOperationException("This container runtime cannot change the CPU of a running container");
    }

    /**
     * Lists resources owned by the function, including stopped or partially removed containers.
     * A container awaiting cleanup must not be reported as running and adoptable.
     */
    List<ManagedContainer> listManagedContainers(String functionName);
}
