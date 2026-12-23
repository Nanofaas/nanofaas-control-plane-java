package it.unimib.datai.nanofaas.cli.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Collections;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigStoreTest {

    @TempDir
    Path tmp;

    @Test
    void roundTripYamlConfig() {
        Path p = tmp.resolve("config.yaml");
        ConfigStore store = new ConfigStore(p);

        Config cfg = new Config();
        cfg.setCurrentContext("dev");
        Context ctx = new Context();
        ctx.setEndpoint("http://localhost:8080");
        cfg.setContexts(Map.of("dev", ctx));

        store.save(cfg);
        Config loaded = store.load();

        assertThat(loaded.getCurrentContext()).isEqualTo("dev");
        assertThat(loaded.getContexts()).containsKey("dev");
        assertThat(loaded.getContexts().get("dev").getEndpoint()).isEqualTo("http://localhost:8080");
    }

    @Test
    void endpointEnvOverrideWins() {
        Path p = tmp.resolve("config.yaml");
        ConfigStore store = new ConfigStore(p, k -> k.equals("NANOFAAS_ENDPOINT") ? "http://override:8080" : null);

        Config cfg = new Config();
        cfg.setCurrentContext("dev");
        Context ctx = new Context();
        ctx.setEndpoint("http://localhost:8080");
        cfg.setContexts(Map.of("dev", ctx));
        store.save(cfg);

        ResolvedContext resolved = store.loadResolvedContext();

        assertThat(resolved.endpoint()).isEqualTo("http://override:8080");
    }

    @Test
    void contextEnvOverrideSelectsDifferentContext() {
        Path p = tmp.resolve("config.yaml");
        ConfigStore store = new ConfigStore(p, k -> k.equals("NANOFAAS_CONTEXT") ? "prod" : null);

        Config cfg = new Config();
        cfg.setCurrentContext("dev");

        Context devCtx = new Context();
        devCtx.setEndpoint("http://dev:8080");

        Context prodCtx = new Context();
        prodCtx.setEndpoint("http://prod:8080");

        cfg.setContexts(Map.of("dev", devCtx, "prod", prodCtx));
        store.save(cfg);

        ResolvedContext resolved = store.loadResolvedContext();

        assertThat(resolved.contextName()).isEqualTo("prod");
        assertThat(resolved.endpoint()).isEqualTo("http://prod:8080");
    }

    @Test
    void legacyNamespacePropertyIsIgnored() throws Exception {
        Path path = tmp.resolve("config.yaml");
        Files.writeString(path, """
                currentContext: dev
                contexts:
                  dev:
                    endpoint: http://localhost:8080
                    namespace: legacy
                """);

        ResolvedContext resolved = new ConfigStore(path, key -> null).loadResolvedContext();

        assertThat(resolved).isEqualTo(new ResolvedContext("dev", "http://localhost:8080"));
    }

    @Test
    void setContextsNullCreatesEmptyMap() {
        Config cfg = new Config();
        cfg.setContexts(null);
        assertThat(cfg.getContexts()).isNotNull().isEmpty();
    }

    @Test
    void configWithNoCurrentContextResolvesNullContextName() {
        Path p = tmp.resolve("config.yaml");
        ConfigStore store = new ConfigStore(p, k -> null);

        Config cfg = new Config();
        // No currentContext set, but contexts map has an entry
        Context ctx = new Context();
        ctx.setEndpoint("http://localhost:8080");
        cfg.setContexts(java.util.Map.of("dev", ctx));
        store.save(cfg);

        ResolvedContext resolved = store.loadResolvedContext();

        // contextName is null since no currentContext and no env override
        assertThat(resolved.contextName()).isNull();
        // endpoint is null since no context was selected
        assertThat(resolved.endpoint()).isNull();
    }

    @Test
    void missingConfigFileReturnsDefaultResolvedContext() {
        Path p = tmp.resolve("nonexistent/config.yaml");
        ConfigStore store = new ConfigStore(p, k -> null);

        ResolvedContext resolved = store.loadResolvedContext();

        assertThat(resolved.contextName()).isNull();
        assertThat(resolved.endpoint()).isNull();
    }

    @Test
    void saveReplacesTheFileAndPreservesTheOldContentsOnSerializationFailure() throws Exception {
        Path file = tmp.resolve("config.yaml");
        var store = new ConfigStore(file);
        Config cfg = new Config();
        cfg.setCurrentContext("original");
        store.save(cfg);
        var original = Files.readString(file);
        cfg.setContexts(Collections.singletonMap(null, new Context()));
        assertThatThrownBy(() -> store.save(cfg))
                .isInstanceOf(UncheckedIOException.class);
        assertThat(Files.readString(file)).isEqualTo(original);
    }

    @Test
    void savesThroughAnExistingSymlinkWithoutReplacingTheLink() throws Exception {
        Path target = Files.createFile(tmp.resolve("managed.yaml"));
        Path link = Files.createSymbolicLink(tmp.resolve("config.yaml"), target.getFileName());
        var cfg = new Config();
        cfg.setCurrentContext("selected");
        new ConfigStore(link).save(cfg);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(new ConfigStore(target).load().getCurrentContext()).isEqualTo("selected");
        if (Files.getFileStore(target).supportsFileAttributeView("posix")) {
            assertThat(Files.getPosixFilePermissions(target))
                    .isEqualTo(PosixFilePermissions.fromString("rw-------"));
        }
    }
}
