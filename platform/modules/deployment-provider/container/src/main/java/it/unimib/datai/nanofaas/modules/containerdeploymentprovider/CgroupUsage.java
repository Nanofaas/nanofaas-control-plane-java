package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** What the kernel has counted for a container, in version 2 of cgroups. */
final class CgroupUsage {
    private static final double MICROS = 1e6;

    private CgroupUsage() { }

    static ReplicaUsage read(Path cgroup, String replicaId) throws IOException {
        double cpuSeconds = entry(cgroup.resolve("cpu.stat"), "usage_usec ") / MICROS;
        long memory = entry(cgroup.resolve("memory.current"), "");
        long cache = entry(cgroup.resolve("memory.stat"), "inactive_file ");
        return new ReplicaUsage(replicaId, Instant.now(), cpuSeconds, Math.max(0, memory - cache));
    }

    private static long entry(Path file, String name) throws IOException {
        for (String line : Files.readAllLines(file)) {
            if (line.startsWith(name) && line.substring(name.length()).matches("\\d{1,18}")) {
                return Long.parseLong(line.substring(name.length()));
            }
        }
        throw new IOException("no " + name.strip() + " in " + file);
    }
}
