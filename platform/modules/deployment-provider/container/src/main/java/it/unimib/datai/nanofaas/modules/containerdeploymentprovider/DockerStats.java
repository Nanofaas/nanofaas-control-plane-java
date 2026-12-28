package it.unimib.datai.nanofaas.modules.containerdeploymentprovider;

import com.github.dockerjava.transport.DockerHttpClient;
import it.unimib.datai.nanofaas.deploymentproviderapi.ReplicaUsage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

/** What Docker's API measures of a running container. */
final class DockerStats {
    private static final JsonMapper JSON = new JsonMapper();
    private static final double NANOS = 1e9;

    private DockerStats() { }

    /** Not statsCmd: docker-java cannot ask for one-shot, and without it Docker takes a second to compare two samples. */
    static JsonNode read(DockerHttpClient docker, String containerName) {
        var request = DockerHttpClient.Request.builder().method(DockerHttpClient.Request.Method.GET)
                .path("/containers/" + containerName + "/stats?stream=false&one-shot=true").build();
        try (var response = docker.execute(request)) {
            return JSON.readTree(response.getBody());
        }
    }

    static ReplicaUsage usage(DockerHttpClient docker, String containerName) {
        try {
            JsonNode body = read(docker, containerName);
            JsonNode cpu = body.path("cpu_stats").path("cpu_usage").path("total_usage");
            JsonNode memory = body.path("memory_stats").path("usage");
            JsonNode detail = body.path("memory_stats").path("stats");
            // Version 1 of cgroups also has an inactive_file, without the children of the container.
            JsonNode cache = detail.path(detail.has("total_inactive_file") ? "total_inactive_file" : "inactive_file");
            if (!cpu.canConvertToLong() || !memory.canConvertToLong() || !cache.canConvertToLong()) {
                throw new IllegalStateException(body.path("message").asString("it is not running, or its API gives no memory statistics"));
            }
            return new ReplicaUsage(body.path("id").asString(containerName), Instant.parse(body.path("read").asString("")),
                    cpu.asLong() / NANOS, Math.max(0, memory.asLong() - cache.asLong()));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Docker does not report the usage of container '" + containerName + "': "
                    + failure.getMessage(), failure);
        }
    }
}
