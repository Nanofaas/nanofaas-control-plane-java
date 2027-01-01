package it.unimib.datai.nanofaas.cli.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ManagedDeploymentClient {
    private ManagedDeploymentClient() {}

    public static ReplicaStatus getReplicas(ControlPlaneClient client, String name) {
        return client.exchange("GET", path(name, "replicas"), null, Map.of(), 200, ReplicaStatus.class);
    }

    public static JsonNode setReplicas(ControlPlaneClient client, String name, int replicas) {
        return put(client, name, "replicas", Map.of("replicas", replicas));
    }

    public static JsonNode getResources(ControlPlaneClient client, String name) {
        return client.getJson(path(name, "resources"));
    }

    public static JsonNode setResources(ControlPlaneClient client, String name, BigDecimal cpu, Integer memoryMiB) {
        var limits = new LinkedHashMap<String, Object>();
        if (cpu != null) limits.put("cpu", cpu);
        if (memoryMiB != null) limits.put("memoryMiB", memoryMiB);
        return put(client, name, "resources", Map.of("limits", limits));
    }

    private static JsonNode put(ControlPlaneClient client, String name, String resource, Object body) {
        return client.exchange("PUT", path(name, resource), body, Map.of(), 200, JsonNode.class);
    }

    private static String path(String name, String resource) {
        return "v1/functions/" + ControlPlaneClient.encodePathSegment(name) + "/" + resource;
    }
}
