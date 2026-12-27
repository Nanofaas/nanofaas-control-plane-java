package it.unimib.datai.nanofaas.cli.io;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Parses repeatable CLI metadata options into the request metadata map. */
public final class MetadataOptions {
    private MetadataOptions() {}

    /** Returns null when no options were supplied, preserving the existing request shape. */
    public static Map<String, String> parse(List<String> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }

        Map<String, String> metadata = new LinkedHashMap<>();
        for (String entry : entries) {
            String[] pair = entry == null ? new String[0] : entry.split("=", 2);
            if (pair.length < 2 || pair[0].isBlank()) {
                throw new IllegalArgumentException("Metadata must use KEY=VALUE with a non-empty key: " + entry);
            }
            if (metadata.putIfAbsent(pair[0], pair[1]) != null) {
                throw new IllegalArgumentException("Metadata key is repeated: " + pair[0]);
            }
        }
        return metadata;
    }
}
