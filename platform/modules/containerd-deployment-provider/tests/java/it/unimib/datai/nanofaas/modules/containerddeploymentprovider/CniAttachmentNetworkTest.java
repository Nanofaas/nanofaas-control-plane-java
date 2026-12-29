package it.unimib.datai.nanofaas.modules.containerddeploymentprovider;

import io.nanofaas.containerd.NetworkAttachment;
import io.nanofaas.containerd.spi.ContainerNetwork;
import it.unimib.datai.nanofaas.common.persistence.ModuleRecordStore;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CniAttachmentNetworkTest {
    private static final String SPACE = "containerd-deployment-provider";
    private static final String ID = "nanofaas-echo-abc-r1-1234567890abcdef";
    private final ModuleRecordStore records = mock(ModuleRecordStore.class);
    private final ContainerNetwork network = mock(ContainerNetwork.class);
    private final ContainerdProperties properties = ContainerdProperties.defaults(
            Map.of("HOME", "/home/service", "XDG_RUNTIME_DIR", "/run/user/1000"));

    private ContainerNetwork restart() {
        return new CniAttachmentNetwork(network, records, properties);
    }

    @Test
    void persistsBeforeAddAndRemovesOnlyAfterSuccessfulDelAcrossRestart() throws Exception {
        var saved = new AtomicReference<byte[]>();
        when(records.get(SPACE, ID)).thenAnswer(call -> Optional.ofNullable(saved.get()));
        doAnswer(call -> {
            saved.set(call.getArgument(2));
            return null;
        }).when(records).put(eq(SPACE), eq(ID), any());
        when(network.attach(ID, "net", 123)).thenReturn(NetworkAttachment.EMPTY);
        assertThat(restart().attach(ID, "net", 123)).isSameAs(NetworkAttachment.EMPTY);
        var order = inOrder(records, network);
        order.verify(records).put(eq(SPACE), eq(ID), any());
        order.verify(network).attach(ID, "net", 123);
        var restarted = restart();
        assertThatThrownBy(() -> restarted.detach(ID, "wrong", 0)).isInstanceOf(IllegalStateException.class);
        verify(network, never()).detach(any(), any(), anyInt());
        doThrow(new IllegalStateException("DEL failed")).doNothing().when(network).detach(ID, "net", 0);
        assertThatThrownBy(() -> restart().detach(ID, "net", 0)).hasMessage("DEL failed");
        verify(records, never()).delete(any(), any());
        restart().detach(ID, "net", 0);
        order.verify(network, times(2)).detach(ID, "net", 0);
        order.verify(records).delete(SPACE, ID);
    }

    @Test
    void failedWritePreventsAdd() throws Exception {
        doThrow(new IOException("full")).when(records).put(eq(SPACE), eq(ID), any());
        var restarted = restart();
        assertThatThrownBy(() -> restarted.attach(ID, "net", 123)).isInstanceOf(UncheckedIOException.class);
        verifyNoInteractions(network);
    }

    @Test
    void existingAttachmentsWithoutRecordsStillUseLibraryRecovery() throws Exception {
        restart().detach(ID, "net", 0);
        verify(network).detach(ID, "net", 0);
        verify(records, never()).delete(any(), any());
    }
}
