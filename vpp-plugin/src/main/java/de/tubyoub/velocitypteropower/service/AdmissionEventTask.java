package de.tubyoub.velocitypteropower.service;

import com.velocitypowered.api.event.EventTask;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/** Bridges asynchronous admission decisions to Velocity event continuations. */
public final class AdmissionEventTask {
    private AdmissionEventTask() {}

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
                        continuation.resumeWithException(failure);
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
