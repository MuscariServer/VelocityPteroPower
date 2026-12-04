package de.tubyoub.velocitypteropower.service;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdmissionRegistryTest {
    private final AdmissionRegistry registry = new AdmissionRegistry();
    private final UUID player = UUID.randomUUID();
    private final UUID server = UUID.randomUUID();
    private final Object owner = new Object();
    private final PowerCoordinatorClient client = mock(PowerCoordinatorClient.class);
    private final String token = "a".repeat(32);

    private AdmissionRegistry.Entry begin() {
        return registry.begin(player, owner, server, client, Runnable::run).orElseThrow();
    }

    @Test void duplicateAttemptCannotReplaceReservation() {
        var entry = begin();
        assertTrue(registry.begin(player, owner, server, client, Runnable::run).isEmpty());
        assertTrue(registry.begin(player, new Object(), UUID.randomUUID(), client, Runnable::run).isEmpty());
        assertSame(entry, registry.find(player, owner).orElseThrow());
        assertEquals(1, registry.outstandingCount());
    }

    @Test void ownerIdentityIsRequired() {
        var entry = begin();
        assertSame(entry, registry.find(player, owner).orElseThrow());
        assertTrue(registry.find(player, new Object()).isEmpty());
    }

    @Test void newAndHeldReservationsCannotBeForgotten() throws Exception {
        var entry = begin();
        assertFalse(registry.forgetTerminal(player, entry));
        when(client.acquireAdmission(server, entry.reservation().requestId())).thenReturn(Optional.of(token));
        assertTrue(entry.reservation().acquire().join());
        assertFalse(registry.forgetTerminal(player, entry));
        assertEquals(1, registry.outstandingCount());
    }

    @Test void deniedReservationCanBeReplacedButStaleCleanupCannotRemoveReplacement() throws Exception {
        var entry = begin();
        when(client.acquireAdmission(server, entry.reservation().requestId())).thenReturn(Optional.empty());
        assertFalse(entry.reservation().acquire().join());
        assertTrue(registry.forgetTerminal(player, entry));
        var replacement = begin();
        assertFalse(registry.forgetTerminal(player, entry));
        assertSame(replacement, registry.find(player, owner).orElseThrow());
    }

    @Test void confirmedReleaseAllowsCleanup() throws Exception {
        var entry = begin();
        var request = entry.reservation().requestId();
        when(client.acquireAdmission(server, request)).thenReturn(Optional.of(token));
        when(client.releaseAdmission(server, request, token)).thenReturn(true);
        assertTrue(entry.reservation().acquire().join());
        assertTrue(entry.reservation().release().join());
        assertTrue(registry.forgetTerminal(player, entry));
        assertEquals(0, registry.outstandingCount());
    }

    @Test void ambiguousAcquireRemainsTracked() throws Exception {
        var entry = begin();
        when(client.acquireAdmission(server, entry.reservation().requestId())).thenThrow(new IOException());
        assertThrows(CompletionException.class, () -> entry.reservation().acquire().join());
        assertFalse(registry.forgetTerminal(player, entry));
        assertTrue(registry.begin(player, new Object(), server, client, Runnable::run).isEmpty());
    }

    @Test void ambiguousReleaseRemainsTracked() throws Exception {
        var entry = begin();
        var request = entry.reservation().requestId();
        when(client.acquireAdmission(server, request)).thenReturn(Optional.of(token));
        when(client.releaseAdmission(server, request, token)).thenReturn(false);
        assertTrue(entry.reservation().acquire().join());
        assertFalse(entry.reservation().release().join());
        assertFalse(registry.forgetTerminal(player, entry));
        assertEquals(1, registry.outstandingCount());
    }

    @Test void differentPlayersHaveIndependentReservations() {
        var first = begin();
        var second = registry.begin(UUID.randomUUID(), new Object(), server, client, Runnable::run).orElseThrow();
        assertNotEquals(first.reservation().requestId(), second.reservation().requestId());
        assertEquals(2, registry.outstandingCount());
    }
}
