package de.tubyoub.velocitypteropower.service;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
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
    // Refuse a new dispatch unless there is at least this much lease left.
    // This is a conservative admission margin, not proof that an in-flight
    // backend connection has a bounded lifetime.
    static final long DISPATCH_MARGIN_NANOS = TimeUnit.SECONDS.toNanos(120);
    private final LongSupplier nanoTime;
    private long leaseDeadlineNanos;
    private final UUID requestId = UUID.randomUUID();
    private State state = State.NEW;
    private boolean shutdownFaultDenied;
    private String token;
    private boolean dispatchPinned;
    private CompletableFuture<Boolean> pinOperation;
    private boolean dispatchClaimed;
    private boolean dispatchPending;
    private boolean startAttempted;
    private boolean startPending;
    private CompletableFuture<Boolean> acquisition;
    private CompletableFuture<Boolean> releaseOperation;
    private CompletableFuture<Boolean> cancellation;

    public AdmissionReservation(PowerCoordinatorClient client, Executor worker, UUID server) {
        this(client, worker, server, System::nanoTime);
    }

    AdmissionReservation(PowerCoordinatorClient client, Executor worker, UUID server,
                         LongSupplier nanoTime) {
        this.client = java.util.Objects.requireNonNull(client);
        this.worker = java.util.Objects.requireNonNull(worker);
        this.server = java.util.Objects.requireNonNull(server);
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime);
    }

    public synchronized State state() {
        return state;
    }

    public synchronized boolean isShutdownFaultDenied() {
        return state == State.DENIED && shutdownFaultDenied;
    }

    public synchronized boolean isUsable() {
        return state == State.HELD && cancellation == null
                && leaseDeadlineNanos - nanoTime.getAsLong() > DISPATCH_MARGIN_NANOS;
    }

    /** No connection can be authorized by this attempt again. Remote cleanup
     * remains uncertain: the server-side lease must still expire normally.
     */
    synchronized boolean isAbandonableUncertain() {
        return state == State.UNCERTAIN && !dispatchPending && !startPending;
    }

    /**
     * Persist dispatch protection on MCAM before a backend connection is allowed.
     * A lost response cannot authorize dispatch. The known token can still be
     * released when no dispatch was started. Cancellation waits for this RPC.
     */
    public synchronized CompletableFuture<Boolean> pinForDispatch() {
        if (!isUsable() || dispatchClaimed || startPending) return CompletableFuture.completedFuture(false);
        if (pinOperation != null) return pinOperation.copy();
        String heldToken = token;
        try {
            pinOperation = CompletableFuture.supplyAsync(() -> {
                try {
                    boolean pinned = client.pinAdmission(server, requestId, heldToken);
                    synchronized (this) {
                        dispatchPinned = pinned;
                        return pinned && isUsable();
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(error);
                } catch (IOException | RuntimeException error) {
                    throw new CompletionException(error);
                }
            }, worker);
        } catch (RuntimeException error) {
            pinOperation = CompletableFuture.failedFuture(error);
        }
        return pinOperation.copy();
    }

    /** Claim one dispatch before invoking external connection code.
     * Cleanup is deferred until the caller confirms that the dispatch has settled.
     */
    public synchronized boolean claimDispatch() {
        if (!isUsable() || !dispatchPinned || dispatchClaimed || startPending) return false;
        dispatchClaimed = true;
        dispatchPending = true;
        return true;
    }

    /** Call only when the claimed connection attempt can no longer reach the backend. */
    public synchronized void finishDispatch() {
        if (!dispatchPending) return;
        dispatchPending = false;
        if (cancellation != null) finishCancellation(cancellation);
    }

    /**
     * One attempt on the coordinator worker, with no retry even on denial or
     * response loss. The remote START intent is independent of lease release.
     * Cancellation before local submission commitment prevents the Panel call;
     * after commitment cleanup waits for the call to return (not Wings proof).
     */
    public synchronized CompletableFuture<Boolean> startOnce(
            java.util.function.BooleanSupplier eligible,
            java.util.function.BooleanSupplier submit) {
        if (!isUsable() || startAttempted || dispatchClaimed || pinOperation != null) {
            return CompletableFuture.completedFuture(false);
        }
        startAttempted = true;
        startPending = true;
        String heldToken = token;
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    synchronized (this) {
                        if (Thread.currentThread().isInterrupted() || !isUsable() || !eligible.getAsBoolean()) return false;
                    }
                    if (!client.claimStart(server, requestId, heldToken)) return false;
                    synchronized (this) {
                        if (Thread.currentThread().isInterrupted() || !isUsable() || !eligible.getAsBoolean()) return false;
                        // Submission commits here, mutually exclusive with cancel().
                        // No further queue or retry after this point.
                    }
                    return submit.getAsBoolean();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new CompletionException(error);
                } catch (IOException | RuntimeException error) {
                    throw new CompletionException(error);
                } finally {
                    synchronized (this) {
                        startPending = false;
                        if (cancellation != null) finishCancellation(cancellation);
                    }
                }
            }, worker).copy();
        } catch (RuntimeException error) {
            startPending = false;
            return CompletableFuture.failedFuture(error);
        }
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
            acquisition = CompletableFuture.supplyAsync(() -> {
                try {
                    // Measure from before the request so the full transport
                    // round-trip is conservatively deducted from the lease.
                    long sentAt = nanoTime.getAsLong();
                    var result = client.acquireAdmission(server, requestId);
                    synchronized (this) {
                        var lease = result.orElse(null);
                        token = lease == null ? null : lease.token();
                        if (lease != null) {
                            leaseDeadlineNanos = sentAt + TimeUnit.MILLISECONDS.toNanos(lease.remainingMillis());
                        }
                        state = token == null ? State.DENIED : State.HELD;
                        return token != null;
                    }
                } catch (PowerCoordinatorClient.ShutdownFaultDenied denied) {
                    synchronized (this) {
                        shutdownFaultDenied = true;
                        state = State.DENIED;
                        return false;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw uncertain(e);
                } catch (IOException | RuntimeException e) {
                    throw uncertain(e);
                }
            }, worker);
            return acquisition.copy();
        } catch (RuntimeException e) {
            state = State.UNCERTAIN;
            return CompletableFuture.failedFuture(e);
        }
    }

    /** Request cleanup after acquisition settles; never cancel the transport future. */
    public synchronized CompletableFuture<Boolean> cancel() {
        if (cancellation != null) return cancellation.copy();
        cancellation = new CompletableFuture<>();
        var result = cancellation;
        if (dispatchPending || startPending) return result.copy();
        if (pinOperation != null && !pinOperation.isDone()) {
            pinOperation.whenComplete((pinned, error) -> finishCancellation(result));
            return result.copy();
        }
        if (state == State.NEW) {
            state = State.DENIED;
            result.complete(true);
        } else if (state == State.ACQUIRING) {
            acquisition.whenComplete((held, error) -> {
                if (error != null) result.completeExceptionally(error);
                else finishCancellation(result);
            });
        } else {
            finishCancellation(result);
        }
        return result.copy();
    }

    private synchronized void finishCancellation(CompletableFuture<Boolean> result) {
        CompletableFuture<Boolean> cleanup;
        if (state == State.RELEASING) cleanup = releaseOperation;
        else if (state == State.UNCERTAIN) {
            result.complete(false);
            return;
        } else cleanup = release();
        cleanup.whenComplete((released, error) -> {
            if (error != null) result.completeExceptionally(error);
            else result.complete(released);
        });
    }

    public synchronized CompletableFuture<Boolean> release() {
        if (state == State.RELEASED || state == State.DENIED) {
            return CompletableFuture.completedFuture(true);
        }
        if (state != State.HELD || dispatchPending || startPending || (pinOperation != null && !pinOperation.isDone())) {
            return CompletableFuture.failedFuture(new IllegalStateException("Admission not releasable"));
        }
        state = State.RELEASING;
        String heldToken = token;
        try {
            releaseOperation = CompletableFuture.supplyAsync(() -> {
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
            return releaseOperation.copy();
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
