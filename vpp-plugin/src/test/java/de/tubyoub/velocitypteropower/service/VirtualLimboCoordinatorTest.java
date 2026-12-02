package de.tubyoub.velocitypteropower.service;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VirtualLimboCoordinatorTest {
    private final UUID id = UUID.randomUUID();
    private final Player player = mock(Player.class);
    private final RegisteredServer target = mock(RegisteredServer.class);
    private final VirtualLimboGateway gateway = mock(VirtualLimboGateway.class);
    private final VirtualLimboGateway.Session handle = mock(VirtualLimboGateway.Session.class);
    private final VirtualLimboCoordinator coordinator = new VirtualLimboCoordinator(gateway);
    private VirtualLimboGateway.EntryListener listener;

    @BeforeEach void setup() {
        when(player.getUniqueId()).thenReturn(id);
        when(target.getServerInfo()).thenReturn(new ServerInfo("sv02", new InetSocketAddress("localhost", 25568)));
        doAnswer(invocation -> {
            listener = invocation.getArgument(1);
            return null;
        }).when(gateway).enter(eq(player), any());
    }

    private void enter() {
        assertTrue(coordinator.enter(player, "sv02", failure -> fail(failure)));
    }

    @Test void transferRequiresReadyAndBackendConfirmation() {
        enter();
        assertTrue(coordinator.isWaitingFor(id, "sv02"));
        assertFalse(coordinator.transfer(id, target));
        listener.onReady(handle);
        assertTrue(coordinator.transfer(id, target));
        assertFalse(coordinator.transfer(id, target));
        verify(handle).transfer(target);
        var ticket = coordinator.find(id).orElseThrow().ticket();
        listener.onExit();
        assertTrue(coordinator.isWaitingFor(id, "sv02"));
        assertFalse(coordinator.confirm(ticket, "sv03"));
        assertTrue(coordinator.confirm(ticket, "sv02"));
        assertTrue(coordinator.find(id).isEmpty());
    }

    @Test void timeoutOnlyExpiresMatchingInFlightTransfer() {
        enter();
        var ticket = coordinator.find(id).orElseThrow().ticket();
        assertFalse(coordinator.expireTransfer(ticket));
        listener.onReady(handle);
        assertFalse(coordinator.expireTransfer(ticket));
        assertTrue(coordinator.transfer(id, target));
        assertTrue(coordinator.expireTransfer(ticket));
        assertFalse(coordinator.confirm(ticket, "sv02"));
        enter();
        assertFalse(coordinator.expireTransfer(ticket));
        assertTrue(coordinator.isWaitingFor(id, "sv02"));
    }

    @Test void confirmedTransferCannotBeExpired() {
        enter();
        listener.onReady(handle);
        var ticket = coordinator.find(id).orElseThrow().ticket();
        assertTrue(coordinator.transfer(id, target));
        assertTrue(coordinator.confirm(ticket, "sv02"));
        assertFalse(coordinator.expireTransfer(ticket));
    }

    @Test void duplicateEntryRejected() {
        enter();
        assertFalse(coordinator.enter(player, "sv03", failure -> fail(failure)));
        verify(gateway, times(1)).enter(eq(player), any());
    }

    @Test void exitBeforeTransferRemovesSession() {
        enter();
        listener.onReady(handle);
        listener.onExit();
        assertTrue(coordinator.find(id).isEmpty());
    }

    @Test void lateReadyAfterCancellationClosesHandle() {
        enter();
        var ticket = coordinator.find(id).orElseThrow().ticket();
        assertTrue(coordinator.cancel(ticket));
        listener.onReady(handle);
        verify(handle).close();
        assertTrue(coordinator.find(id).isEmpty());
    }

    @Test void staleExitCannotRemoveReplacement() {
        enter();
        var old = listener;
        coordinator.cancel(coordinator.find(id).orElseThrow().ticket());
        enter();
        old.onExit();
        assertTrue(coordinator.isWaitingFor(id, "sv02"));
    }

    @Test void entryFailureReleasesReservation() {
        var cause = new IllegalStateException("entry failed");
        @SuppressWarnings("unchecked")
        Consumer<Throwable> failure = mock(Consumer.class);
        assertTrue(coordinator.enter(player, "sv02", failure));
        listener.onFailure(cause);
        verify(failure).accept(cause);
        assertTrue(coordinator.find(id).isEmpty());
    }

    @Test void shutdownClosesReadySessionBeforeDisposalAndRejectsEntry() {
        enter();
        listener.onReady(handle);
        coordinator.shutdown();
        var order = inOrder(handle, gateway);
        order.verify(handle).close();
        order.verify(gateway).dispose();
        assertTrue(coordinator.find(id).isEmpty());
        assertFalse(coordinator.enter(player, "sv02", failure -> fail(failure)));
        coordinator.shutdown();
        verify(gateway, times(1)).dispose();
    }

    @Test void lateReadyAfterShutdownDoesNotRestoreSession() {
        enter();
        coordinator.shutdown();
        listener.onReady(handle);
        verify(handle).close();
        assertTrue(coordinator.find(id).isEmpty());
    }

    @Test void shutdownDisposesProviderEvenIfHandleCloseFails() {
        enter();
        listener.onReady(handle);
        doThrow(new IllegalStateException("close failed")).when(handle).close();
        assertThrows(IllegalStateException.class, coordinator::shutdown);
        verify(gateway).dispose();
        assertTrue(coordinator.find(id).isEmpty());
        assertFalse(coordinator.enter(player, "sv02", failure -> fail(failure)));
    }

    @Test void transferFailureReleasesReservation() {
        enter();
        listener.onReady(handle);
        doThrow(new IllegalStateException("transfer failed")).when(handle).transfer(target);
        assertThrows(IllegalStateException.class, () -> coordinator.transfer(id, target));
        assertTrue(coordinator.find(id).isEmpty());
    }
}
