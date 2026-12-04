package de.tubyoub.velocitypteropower.service;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.io.IOException;

/**
 * One admission attempt. Keep this object until release is confirmed.
 * An ambiguous acquisition must not authorize a backend connection.
 */
public final class AdmissionReservation {
    public enum State { NEW, ACQUIRING, HELD, DENIED, RELEASING, RELEASED, UNCERTAIN }

    private final PowerCoordinatorClient client;
    private final Executor worker;
    private final UUID server;
    private final UUID requestId = UUID.randomUUID();
    private State state = State.NEW;
    private String token;

    public AdmissionReservation(PowerCoordinatorClient client, Executor worker, UUID server) {
        this.client = java.util.Objects.requireNonNull(client);
        this.worker = java.util.Objects.requireNonNull(worker);
        this.server = java.util.Objects.requireNonNull(server);
    }

    public synchronized State state() {
        return state;
    }

    public UUID requestId() {
        return requestId;
    }

    public synchronized CompletableFuture<Boolean> acquire() {
        if (state != State.NEW) {
            return CompletableFuture.failedFuture(new IllegalStateException("Admission already attempted"));
        }
        state = State.ACQUIRING;
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    var result = client.acquireAdmission(server, requestId);
                    synchronized (this) {
                        token = result.orElse(null);
                        state = token == null ? State.DENIED : State.HELD;
                        return token != null;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw uncertain(e);
                } catch (IOException | RuntimeException e) {
                    throw uncertain(e);
                }
            }, worker);
        } catch (RuntimeException e) {
            state = State.UNCERTAIN;
            return CompletableFuture.failedFuture(e);
        }
    }

    public synchronized CompletableFuture<Boolean> release() {
        if (state == State.RELEASED || state == State.DENIED) {
            return CompletableFuture.completedFuture(true);
        }
        if (state != State.HELD) {
            return CompletableFuture.failedFuture(new IllegalStateException("Admission not held"));
        }
        state = State.RELEASING;
        String heldToken = token;
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    boolean released = client.releaseAdmission(server, requestId, heldToken);
                    synchronized (this) {
                        state = released ? State.RELEASED : State.UNCERTAIN;
                        if (released) {
                            token = null;
                        }
                    }
                    return released;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw uncertain(e);
                } catch (IOException | RuntimeException e) {
                    throw uncertain(e);
                }
            }, worker);
        } catch (RuntimeException e) {
            state = State.UNCERTAIN;
            return CompletableFuture.failedFuture(e);
        }
    }

    private synchronized CompletionException uncertain(Exception error) {
        state = State.UNCERTAIN;
        return new CompletionException(error);
    }
}
