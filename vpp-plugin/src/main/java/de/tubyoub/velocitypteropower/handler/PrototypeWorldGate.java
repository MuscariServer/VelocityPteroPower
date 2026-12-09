package de.tubyoub.velocitypteropower.handler;

import de.tubyoub.velocitypteropower.scaling.AssignmentClient;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Isolated prototype. Cold start requires separate explicit opt-in. */
final class PrototypeWorldGate {
    interface Port {
        AssignmentClient.Result resolve(UUID player) throws IOException;
        AssignmentClient.Result verify(UUID player, String target) throws IOException;
        default AssignmentClient.Result claimStartEvidenced(UUID player, String target, String panelId) throws IOException {
            throw new IOException("startup claim unavailable");
        }
        default AssignmentClient.Result recordStartResult(UUID p, String t, String panelId, String grantId, int code) throws IOException {
            throw new IOException("dispatch result unavailable");
        }
    }
    private final Port port;
    private final Set<String> worlds;
    private final Set<String> holding;
    private final boolean coldStart;

    PrototypeWorldGate(Port port, Set<String> worlds, Set<String> holding) {
        this(port, worlds, holding, false);
    }

    PrototypeWorldGate(Port port, Set<String> worlds, Set<String> holding, boolean coldStart) {
        this.coldStart = coldStart;
        if (coldStart && holding.isEmpty()) throw new IllegalArgumentException("cold start requires holding");
        this.port = java.util.Objects.requireNonNull(port);
        this.worlds = Set.copyOf(worlds);
        this.holding = Set.copyOf(holding);
        if (worlds.isEmpty() || !java.util.Collections.disjoint(worlds, holding)
            || java.util.stream.Stream.concat(worlds.stream(), holding.stream())
                  .anyMatch(s -> !s.matches("[a-z][a-z0-9_-]{0,63}")))
            throw new IllegalArgumentException("invalid world/holding scope");
    }

    private PrototypeWorldGate() { port = null; worlds = Set.of(); holding = Set.of(); coldStart = false; }

    static PrototypeWorldGate fromProperties() {
        String socket = System.getProperty("vpp.scaling.prototype.socket");
        String worlds = System.getProperty("vpp.scaling.prototype.worlds");
        String holding = System.getProperty("vpp.scaling.prototype.holding");
        String cold = System.getProperty("vpp.scaling.prototype.coldStart");
        if (cold != null && !cold.equals("true") && !cold.equals("false"))
            throw new IllegalArgumentException("invalid coldStart flag");
        if (socket == null && worlds == null && holding == null && cold == null) return new PrototypeWorldGate();
        if (socket == null || worlds == null || holding == null)
            throw new IllegalArgumentException("all isolated routing properties required");
        var client = new AssignmentClient(Path.of(socket), 1500);
        return new PrototypeWorldGate(new Port() {
            public AssignmentClient.Result resolve(UUID p) throws IOException { return client.resolve(p); }
            public AssignmentClient.Result verify(UUID p, String t) throws IOException { return client.verify(p, t); }
            public AssignmentClient.Result claimStartEvidenced(UUID p, String t, String panelId) throws IOException { return client.claimStartEvidenced(p, t, panelId); }
            public AssignmentClient.Result recordStartResult(UUID p, String t, String panelId, String gid, int code) throws IOException { return client.recordStartResult(p,t,panelId,gid,code); }
        }, parse(worlds), parse(holding), "true".equals(cold));
    }

    private static Set<String> parse(String text) {
        if (text.isEmpty()) return Set.of();
        var fields = Arrays.asList(text.split(",", -1));
        var result = new HashSet<>(fields);
        if (fields.size() != result.size()) throw new IllegalArgumentException("duplicate target");
        return result;
    }

    boolean enabled() { return port != null; }
    boolean coldStart() { return coldStart; }
    boolean holding(String target) { return holding.contains(target); }

    String select(UUID player, String requested) {
        if (!worlds.contains(requested)) return null;
        try {
            var r = port.resolve(player);
            if (r == null || r.serverId() == null || !worlds.contains(r.serverId())) return null;
            if (r.status() == AssignmentClient.Status.ASSIGNED
                || r.status() == AssignmentClient.Status.EXISTING
                || (coldStart && r.status() == AssignmentClient.Status.WAIT_EXISTING)) return r.serverId();
            return null;
        } catch (IOException | RuntimeException ex) { return null; }
    }

    String claim(UUID player, String target, String panelId) {
        if (!coldStart || !worlds.contains(target)) return null;
        try {
            var r = port.claimStartEvidenced(player, target, panelId);
            return r != null && r.status() == AssignmentClient.Status.START_CLAIMED
                && target.equals(r.serverId()) && r.grantId() != null && r.grantId().matches("[0-9a-f]{32}")
                ? r.grantId() : null;
        } catch (IOException | RuntimeException ex) { return null; }
    }

    boolean record(UUID player, String target, String panelId, String gid, int code) {
        if (!coldStart || !worlds.contains(target)) return false;
        try {
            var r = port.recordStartResult(player, target, panelId, gid, code);
            return r != null && r.status() == AssignmentClient.Status.RESULT_RECORDED
                && target.equals(r.serverId());
        } catch (IOException | RuntimeException ex) { return false; }
    }

    boolean matches(UUID player, String target) {
        if (!worlds.contains(target)) return false;
        try {
            var r = port.verify(player, target);
            return r != null && r.status() == AssignmentClient.Status.MATCH
                && target.equals(r.serverId());
        } catch (IOException | RuntimeException ex) { return false; }
    }
}
