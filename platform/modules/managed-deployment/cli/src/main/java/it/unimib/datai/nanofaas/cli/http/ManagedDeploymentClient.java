package it.unimib.datai.nanofaas.cli.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ManagedDeploymentClient {
    private final ControlPlaneClient client;

    public ManagedDeploymentClient(ControlPlaneClient client) {
        this.client = client;
    }

    public ControlPlaneCapabilities capabilities() {
        return client.capabilities();
    }

    public ReplicaStatus getReplicas(String name) {
        return client.exchange("GET", path(name, "replicas"), null, Map.of(), 200, ReplicaStatus.class);
    }

    public JsonNode setReplicas(String name, int replicas) {
        return put(name, "replicas", Map.of("replicas", replicas));
    }

    public JsonNode getResources(String name) {
        return client.getJson(path(name, "resources"));
    }

    public JsonNode setResources(String name, BigDecimal cpu, Integer memoryMiB) {
        var limits = new LinkedHashMap<String, Object>();
        if (cpu != null) limits.put("cpu", cpu);
        if (memoryMiB != null) limits.put("memoryMiB", memoryMiB);
        return put(name, "resources", Map.of("limits", limits));
    }

    private JsonNode put(String name, String resource, Object body) {
        return client.exchange("PUT", path(name, resource), body, Map.of(), 200, JsonNode.class);
    }

    private static String path(String name, String resource) {
        return "v1/functions/" + ControlPlaneClient.encodePathSegment(name) + "/" + resource;
    }
}
