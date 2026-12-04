package de.tubyoub.velocitypteropower.service;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static de.tubyoub.velocitypteropower.service.AdmissionGate.Decision.*;

class AdmissionGateTest {
    private final AdmissionRegistry registry = new AdmissionRegistry();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final AdmissionGate gate = new AdmissionGate(registry, tasks::add);
    private final UUID player = UUID.randomUUID();
    private final UUID server = UUID.randomUUID();
    private final Object owner = new Object();
    private final PowerCoordinatorClient client = mock(PowerCoordinatorClient.class);

    private PowerCoordinatorSettings enabled() {
        var settings = mock(PowerCoordinatorSettings.class);
        when(settings.mode()).thenReturn(PowerCoordinatorSettings.Mode.ENABLED);
        when(settings.serverUuid("survival")).thenReturn(Optional.of(server));
        when(settings.serverUuid("unknown")).thenReturn(Optional.empty());
        when(settings.serverUuid(" ")).thenThrow(new IllegalArgumentException());
        when(settings.client()).thenReturn(client);
        return settings;
    }

    @Test void disabledUsesLegacyWithoutReservation() {
        assertEquals(LEGACY, gate.acquire(PowerCoordinatorSettings.disabled(), player, owner, "survival").join().decision());
        assertEquals(0, registry.outstandingCount());
        assertTrue(tasks.isEmpty());
        verifyNoInteractions(client);
    }

    @Test void invalidConfigurationFailsClosed() {
        assertEquals(INVALID_CONFIGURATION, gate.acquire(PowerCoordinatorSettings.invalid(), player, owner, "survival").join().decision());
        assertEquals(0, registry.outstandingCount());
        assertTrue(tasks.isEmpty());
        verifyNoInteractions(client);
    }

    @Test void unknownAndInvalidAliasesFailClosed() {
        var settings = enabled();
        for (String alias : new String[]{"unknown", " "}) {
            assertEquals(UNKNOWN_SERVER, gate.acquire(settings, player, owner, alias).join().decision());
        }
        assertEquals(0, registry.outstandingCount());
        assertTrue(tasks.isEmpty());
        verifyNoInteractions(client);
    }

    @Test void successfulAcquireReturnsExactHeldEntryAsynchronously() throws Exception {
        when(client.acquireAdmission(eq(server), any(UUID.class))).thenReturn(Optional.of("a".repeat(32)));
        var future = gate.acquire(enabled(), player, owner, "survival");
        assertFalse(future.isDone());
        verifyNoInteractions(client);
        var entry = registry.find(player, owner).orElseThrow();
        tasks.remove().run();
        assertEquals(RESERVED, future.join().decision());
        assertSame(entry, future.join().entry());
        assertEquals(AdmissionReservation.State.HELD, entry.reservation().state());
        verify(client).acquireAdmission(server, entry.reservation().requestId());
    }

    @Test void duplicateAttemptDoesNotReplaceOutstandingEntry() {
        var settings = enabled();
        var first = gate.acquire(settings, player, owner, "survival");
        assertEquals(OUTSTANDING_ATTEMPT, gate.acquire(settings, player, new Object(), "survival").join().decision());
        assertFalse(first.isDone());
        assertEquals(1, tasks.size());
        assertEquals(1, registry.outstandingCount());
    }

    @Test void deniedAcquireRemovesTerminalEntry() throws Exception {
        when(client.acquireAdmission(eq(server), any(UUID.class))).thenReturn(Optional.empty());
        var future = gate.acquire(enabled(), player, owner, "survival");
        tasks.remove().run();
        assertEquals(DENIED, future.join().decision());
        assertNull(future.join().entry());
        assertEquals(0, registry.outstandingCount());
    }

    @Test void transportFailureRetainsUncertainEntry() throws Exception {
        when(client.acquireAdmission(eq(server), any(UUID.class))).thenThrow(new IOException());
        var settings = enabled();
        var future = gate.acquire(settings, player, owner, "survival");
        tasks.remove().run();
        assertEquals(UNCERTAIN, future.join().decision());
        assertSame(registry.find(player, owner).orElseThrow(), future.join().entry());
        assertEquals(OUTSTANDING_ATTEMPT, gate.acquire(settings, player, new Object(), "survival").join().decision());
    }

    @Test void rejectedWorkerFailsClosed() {
        var rejectingGate = new AdmissionGate(registry, task -> {
            throw new java.util.concurrent.RejectedExecutionException();
        });
        var result = rejectingGate.acquire(enabled(), player, owner, "survival").join();
        assertEquals(UNCERTAIN, result.decision());
        assertSame(registry.find(player, owner).orElseThrow(), result.entry());
        verifyNoInteractions(client);
    }
}
