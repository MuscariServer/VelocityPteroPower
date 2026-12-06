package de.tubyoub.velocitypteropower.service;

import com.velocitypowered.api.event.EventTask;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.BiConsumer;
import com.velocitypowered.api.event.Continuation;

/** Bridges asynchronous admission decisions to Velocity event continuations. */
public final class AdmissionEventTask {
    private AdmissionEventTask() {}


    /**
     * Acquire an admission and let the caller compose the rest of the paused
     * Velocity event. The completion callback owns the continuation: it must
     * resume it or delegate it to a nested EventTask.
     */
    public static EventTask acquireAndContinue(
            AdmissionGate gate, PowerCoordinatorSettings settings,
            UUID player, Object owner, String alias,
            BiConsumer<AdmissionGate.Result, Continuation> completion) {
        Objects.requireNonNull(gate);
        Objects.requireNonNull(completion);
        return EventTask.withContinuation(continuation -> {
            try {
                gate.acquire(settings, player, owner, alias).whenComplete((result, error) -> {
                    if (error != null) {
                        continuation.resumeWithException(error);
                        return;
                    }
                    try {
                        completion.accept(result, continuation);
                    } catch (RuntimeException failure) {
                        if (result != null && result.entry() != null) {
                            try {
                                gate.cancelAttempt(player, owner, result).whenComplete((released, cleanupError) -> {
                                    if (cleanupError != null && cleanupError != failure) {
                                        failure.addSuppressed(cleanupError);
                                    } else if (cleanupError == null && !Boolean.TRUE.equals(released)) {
                                        failure.addSuppressed(new IllegalStateException("Admission cleanup not confirmed"));
                                    }
                                    continuation.resumeWithException(failure);
                                });
                            } catch (RuntimeException cleanupFailure) {
                                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
                                continuation.resumeWithException(failure);
                            }
                        } else {
                            continuation.resumeWithException(failure);
                        }
                    }
                });
            } catch (RuntimeException failure) {
                continuation.resumeWithException(failure);
            }
        });
    }

    public static EventTask acquire(AdmissionGate gate, PowerCoordinatorSettings settings,
                                    UUID player, Object owner, String alias,
                                    Consumer<AdmissionGate.Result> completion) {
        Objects.requireNonNull(gate);
        Objects.requireNonNull(completion);
        return EventTask.withContinuation(continuation -> {
            try {
                gate.acquire(settings, player, owner, alias).whenComplete((result, error) -> {
                    try {
                        if (error != null) {
                            continuation.resumeWithException(error);
                            return;
                        }
                        completion.accept(result);
                    } catch (RuntimeException failure) {
                        // The callback may have acquired a reservation before failing.
                        // Cancel only this attempt; never release a replacement reservation.
                        if (result != null && result.entry() != null) {
                            try {
                                gate.cancelAttempt(player, owner, result).whenComplete((released, cleanupError) -> {
                                    if (cleanupError != null && cleanupError != failure) {
                                        failure.addSuppressed(cleanupError);
                                    } else if (cleanupError == null && !Boolean.TRUE.equals(released)) {
                                        failure.addSuppressed(new IllegalStateException("Admission cleanup not confirmed"));
                                    }
                                    continuation.resumeWithException(failure);
                                });
                            } catch (RuntimeException cleanupFailure) {
                                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
                                continuation.resumeWithException(failure);
                            }
                        } else {
                            continuation.resumeWithException(failure);
                        }
                        return;
                    }
                    continuation.resume();
                });
            } catch (RuntimeException failure) {
                continuation.resumeWithException(failure);
            }
        });
    }
}
