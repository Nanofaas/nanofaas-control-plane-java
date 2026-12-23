package it.unimib.datai.nanofaas.controlplane.persistence;

import it.unimib.datai.nanofaas.controlplane.registry.FunctionCatalogProperties;
import it.unimib.datai.nanofaas.controlplaneapi.persistence.ModuleRecordStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FileModuleRecordStoreTest {
    @TempDir Path directory;

    private FunctionCatalogProperties properties() {
        return new FunctionCatalogProperties(directory.resolve("functions.json"), Duration.ofSeconds(30));
    }

    private ModuleRecordStore store() {
        return new FileModuleRecordStore(properties());
    }

    @Test
    void modulesCanInjectTheContractAndRecordsSurviveRestart() throws IOException {
        byte[] value = {0, 1, -1};
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(FunctionCatalogProperties.class, this::properties);
            context.scan(FileModuleRecordStore.class.getPackageName());
            context.refresh();
            var records = context.getBean(ModuleRecordStore.class);
            assertTrue(records.list("chain").isEmpty());
            assertTrue(records.get("chain", "first").isEmpty());
            assertFalse(records.delete("chain", "first"));
            assertFalse(Files.exists(directory.resolve("functions.json.records")));
            records.put("chain", "second", new byte[0]);
            records.put("chain", "first", new byte[0]);
            records.put("other", "first", new byte[0]);
            records.put("chain", "first", value);
        }
        var records = store();
        assertArrayEquals(value, records.get("chain", "first").orElseThrow());
        assertEquals(List.of("first", "second"), records.list("chain"));
        assertTrue(records.delete("chain", "first"));
        assertFalse(records.delete("chain", "first"));
        assertTrue(store().get("chain", "first").isEmpty());
        assertEquals(0, records.get("other", "first").orElseThrow().length);
        assertFalse(Files.exists(properties().path()));
    }

    @Test
    void rejectsPathsAndLinksAndDoesNotListTemporaryFiles() throws IOException {
        var records = store();
        for (String invalid : List.of("", ".", "..", "a/b", "/absolute", "a\\b", "x".repeat(256))) {
            assertThrows(IllegalArgumentException.class, () -> records.list(invalid));
            assertThrows(IllegalArgumentException.class, () -> records.put("chain", invalid, new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> records.get("chain", invalid));
            assertThrows(IllegalArgumentException.class, () -> records.delete("chain", invalid));
        }
        Path root = Files.createDirectory(directory.resolve("functions.json.records"));
        Path outside = Files.createDirectory(directory.resolve("outside"));
        Files.createSymbolicLink(root.resolve("escape"), outside);
        assertThrows(IOException.class, () -> records.put("escape", "key", new byte[0]));
        Path space = Files.createDirectory(root.resolve("chain"));
        Files.createFile(space.resolve("value.record.~42.tmp"));
        assertTrue(records.list("chain").isEmpty());
        Path target = Files.writeString(outside.resolve("file"), "safe");
        Files.createSymbolicLink(space.resolve("link.record"), target);
        assertThrows(IOException.class, () -> records.get("chain", "link"));
        assertThrows(IOException.class, () -> records.put("chain", "link", new byte[0]));
        assertThrows(IOException.class, () -> records.delete("chain", "link"));
        assertEquals("safe", Files.readString(target));
    }

    @Test
    void enforcesLimitsAcrossRestartsAndAllowsReplacementAtCapacity() throws IOException {
        var records = store();
        byte[] large = new byte[ModuleRecordStore.MAX_RECORD_BYTES + 1];
        records.put("chain", "first", new byte[ModuleRecordStore.MAX_RECORD_BYTES]);
        assertThrows(IllegalArgumentException.class, () -> records.put("chain", "first", large));
        assertEquals(ModuleRecordStore.MAX_RECORD_BYTES, records.get("chain", "first").orElseThrow().length);
        Path space = directory.resolve("functions.json.records/chain");
        for (int i = 1; i < ModuleRecordStore.MAX_RECORDS; i++) {
            Files.createFile(space.resolve(i + ".record"));
        }
        assertThrows(IOException.class, () -> store().put("chain", "extra", new byte[0]));
        records.put("chain", "first", new byte[0]);
        records.put("other", "extra", new byte[0]);
        assertTrue(records.delete("chain", "first"));
        records.put("chain", "extra", new byte[0]);
        Files.write(space.resolve("extra.record"), large);
        assertThrows(IOException.class, () -> records.get("chain", "extra"));
    }
}
