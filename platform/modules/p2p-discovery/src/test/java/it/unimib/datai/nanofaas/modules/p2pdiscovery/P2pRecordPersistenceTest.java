package it.unimib.datai.nanofaas.modules.p2pdiscovery;

import it.unimib.datai.nanofaas.controlplaneapi.persistence.ModuleRecordStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class P2pRecordPersistenceTest {
    private final ModuleRecordStore records = mock(ModuleRecordStore.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(P2pConfiguration.class)
            .withBean(ModuleRecordStore.class, () -> records)
            .withPropertyValues("nanofaas.p2p.enabled=true", "nanofaas.p2p.external-host=127.0.0.1",
                    "nanofaas.p2p.state-record=edge-1");

    @Test
    void springRestoresNodeIdAndOverridesFromTheModuleStore() throws Exception {
        var bytes = new AtomicReference<byte[]>();
        when(records.get("p2p-discovery", "edge-1")).thenAnswer(call -> Optional.ofNullable(bytes.get()));
        doAnswer(call -> {
            bytes.set(call.getArgument(2));
            return null;
        }).when(records).put(eq("p2p-discovery"), eq("edge-1"), any());
        var id = new AtomicReference<String>();
        runner.run(context -> {
            id.set(context.getBean(P2pService.class).transportSession().nodeId());
            assertThat(bytes.get()).isNotEmpty();
            context.getBean(P2pSettings.class).patch(Map.of("maxNeighbors", 7));
        });
        runner.run(context -> {
            assertThat(context.getBean(P2pService.class).transportSession().nodeId()).isEqualTo(id.get());
            assertThat(context.getBean(P2pSettings.class).effective().maxNeighbors()).isEqualTo(7);
        });
    }

    @Test
    void refusesTwoStateOwners(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        runner.withPropertyValues("nanofaas.p2p.state-file=" + dir.resolve("legacy.yaml")).run(context ->
                assertThat(context).hasFailed());
        verifyNoInteractions(records);
    }

    @Test
    void unreadableRecordCannotBeOverwrittenWithGeneratedState() throws Exception {
        when(records.get("p2p-discovery", "edge-1")).thenReturn(Optional.of(new byte[]{'['}));
        runner.run(context -> assertThat(context).hasFailed());
        verify(records, never()).put(any(), any(), any());
    }
}
