package de.tubyoub.velocitypteropower.service;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static de.tubyoub.velocitypteropower.service.AdmissionReservation.State.*;

class AdmissionReservationTest {
    private final UUID server = UUID.randomUUID();
    private final String token = "a".repeat(32);
    private final PowerCoordinatorClient client = mock(PowerCoordinatorClient.class);
    private final Queue<Runnable> tasks = new ArrayDeque<>();
    private final AdmissionReservation reservation =
            new AdmissionReservation(client, tasks::add, server);

    private void runTask() {
        tasks.remove().run();
    }

    private void acquireHeld() throws Exception {
        when(client.acquireAdmission(server, reservation.requestId())).thenReturn(Optional.of(token));
        var result = reservation.acquire();
        runTask();
        assertTrue(result.join());
        assertEquals(HELD, reservation.state());
    }

    @Test void successfulLifecycleIsAsynchronous() throws Exception {
        assertEquals(NEW, reservation.state());
        when(client.acquireAdmission(server, reservation.requestId())).thenReturn(Optional.of(token));
        var acquire = reservation.acquire();
        assertEquals(ACQUIRING, reservation.state());
        assertFalse(acquire.isDone());
        verifyNoInteractions(client);
        runTask();
        assertTrue(acquire.join());
        assertEquals(HELD, reservation.state());
        when(client.releaseAdmission(server, reservation.requestId(), token)).thenReturn(true);
        var release = reservation.release();
        assertEquals(RELEASING, reservation.state());
        assertFalse(release.isDone());
        runTask();
        assertTrue(release.join());
        assertEquals(RELEASED, reservation.state());
        assertTrue(reservation.release().join());
        verify(client, times(1)).releaseAdmission(server, reservation.requestId(), token);
    }

    @Test void deniedReservationDoesNotReleaseRemotely() throws Exception {
        when(client.acquireAdmission(server, reservation.requestId())).thenReturn(Optional.empty());
        var result = reservation.acquire();
        runTask();
        assertFalse(result.join());
        assertEquals(DENIED, reservation.state());
        assertTrue(reservation.release().join());
        verify(client, never()).releaseAdmission(any(), any(), any());
    }

    @Test void duplicateAcquireAndPrematureReleaseAreRejected() throws Exception {
        when(client.acquireAdmission(server, reservation.requestId())).thenReturn(Optional.of(token));
        var first = reservation.acquire();
        assertThrows(CompletionException.class, () -> reservation.acquire().join());
        assertThrows(CompletionException.class, () -> reservation.release().join());
        assertEquals(1, tasks.size());
        runTask();
        assertTrue(first.join());
        verify(client, times(1)).acquireAdmission(server, reservation.requestId());
    }

    @Test void duplicateReleaseWhileInFlightIsRejected() throws Exception {
        acquireHeld();
        when(client.releaseAdmission(server, reservation.requestId(), token)).thenReturn(true);
        var first = reservation.release();
        assertThrows(CompletionException.class, () -> reservation.release().join());
        assertEquals(1, tasks.size());
        runTask();
        assertTrue(first.join());
        verify(client, times(1)).releaseAdmission(server, reservation.requestId(), token);
    }

    @Test void failedAcquireRemainsUncertain() throws Exception {
        when(client.acquireAdmission(server, reservation.requestId())).thenThrow(new IOException("lost response"));
        var result = reservation.acquire();
        runTask();
        assertThrows(CompletionException.class, result::join);
        assertEquals(UNCERTAIN, reservation.state());
        assertThrows(CompletionException.class, () -> reservation.acquire().join());
        assertThrows(CompletionException.class, () -> reservation.release().join());
    }

    @Test void failedReleaseRemainsUncertain() throws Exception {
        acquireHeld();
        when(client.releaseAdmission(server, reservation.requestId(), token)).thenThrow(new IOException("lost response"));
        var result = reservation.release();
        runTask();
        assertThrows(CompletionException.class, result::join);
        assertEquals(UNCERTAIN, reservation.state());
    }

    @Test void rejectedReleaseRemainsUncertain() throws Exception {
        acquireHeld();
        when(client.releaseAdmission(server, reservation.requestId(), token)).thenReturn(false);
        var result = reservation.release();
        runTask();
        assertFalse(result.join());
        assertEquals(UNCERTAIN, reservation.state());
    }

    @Test void executorRejectionDoesNotAuthorizeAdmission() {
        var rejected = new AdmissionReservation(client, task -> {
            throw new RejectedExecutionException();
        }, server);
        assertThrows(CompletionException.class, () -> rejected.acquire().join());
        assertEquals(UNCERTAIN, rejected.state());
        verifyNoInteractions(client);
    }

    @Test void separateAttemptsHaveDistinctRequestIds() {
        var another = new AdmissionReservation(client, tasks::add, server);
        assertNotEquals(reservation.requestId(), another.requestId());
    }
}
