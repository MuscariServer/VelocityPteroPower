package de.tubyoub.velocitypteropower.service;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Experimental admission decision helper; not yet wired into Velocity events. */
public final class AdmissionGate {
    public enum Decision {
        LEGACY, RESERVED, INVALID_CONFIGURATION, UNKNOWN_SERVER,
        OUTSTANDING_ATTEMPT, DENIED, UNCERTAIN, CANCELLED
    }

    public record Result(Decision decision, AdmissionRegistry.Entry entry) {}

    private final AdmissionRegistry registry;
    private final Executor worker;

    public AdmissionGate(AdmissionRegistry registry, Executor worker) {
        this.registry = Objects.requireNonNull(registry);
        this.worker = Objects.requireNonNull(worker);
    }

    public CompletableFuture<Result> acquire(PowerCoordinatorSettings settings,
                                              UUID player, Object owner, String alias) {
        Objects.requireNonNull(settings);
        Objects.requireNonNull(player);
        Objects.requireNonNull(owner);
        if (settings.mode() == PowerCoordinatorSettings.Mode.INVALID) {
            return completed(Decision.INVALID_CONFIGURATION);
        }
        if (settings.mode() == PowerCoordinatorSettings.Mode.DISABLED) {
            return completed(Decision.LEGACY);
        }
        UUID server;
        try {
            server = settings.serverUuid(alias).orElse(null);
        } catch (IllegalArgumentException invalidAlias) {
            return completed(Decision.UNKNOWN_SERVER);
        }
        if (server == null) {
            return completed(Decision.UNKNOWN_SERVER);
        }
        var attempt = registry.begin(player, owner, server, settings.client(), worker);
        if (attempt.isEmpty()) {
            return completed(Decision.OUTSTANDING_ATTEMPT);
        }
        var entry = attempt.orElseThrow();
        return entry.reservation().acquire().handle((held, error) -> {
            if (error != null) {
                return new Result(Decision.UNCERTAIN, entry);
            }
            if (!Boolean.TRUE.equals(held)) {
                registry.forgetTerminal(player, entry);
                return new Result(Decision.DENIED, null);
            }
            if (!entry.reservation().isUsable()) {
                return new Result(Decision.CANCELLED, entry);
            }
            return new Result(Decision.RESERVED, entry);
        }).copy();
    }

    /** Cancel only the exact session's reservation; retain ambiguous cleanup. */
    public CompletableFuture<Boolean> cancel(UUID player, Object owner) {
        Objects.requireNonNull(player);
        Objects.requireNonNull(owner);
        var entry = registry.find(player, owner).orElse(null);
        if (entry == null) return CompletableFuture.completedFuture(true);
        return entry.reservation().cancel().thenApply(released -> {
            if (Boolean.TRUE.equals(released)) registry.forgetTerminal(player, entry);
            return released;
        }).copy();
    }

    /** Recheck immediately before dispatch; a result is not a permanent authorization. */
    public boolean isCurrentReservation(UUID player, Object owner, Result result) {
        return result != null && result.decision() == Decision.RESERVED
                && result.entry() != null
                && registry.find(player, owner).orElse(null) == result.entry()
                && result.entry().reservation().isUsable();
    }

    private static CompletableFuture<Result> completed(Decision decision) {
        return CompletableFuture.completedFuture(new Result(decision, null));
    }
}
