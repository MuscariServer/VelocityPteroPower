package de.tubyoub.velocitypteropower.scaling;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;
import java.util.regex.Pattern;

/** Assignment client for isolated integration; no VPP event registration. */
public final class AssignmentClient {
    private static final Pattern RESPONSE = Pattern.compile(
        "\\{\"version\":1,\"mode\":\"assignment\",\"status\":\"([A-Z_]+)\",\"server_id\":(null|\"([a-z][a-z0-9_-]{0,63})\")\\}");
    public enum Status {
        ASSIGNED, EXISTING, WAIT_EXISTING, WAIT_RESERVATION, NO_CANDIDATE,
        MATCH, START_CANDIDATE, START_CLAIMED, RESULT_RECORDED, UNAVAILABLE, BAD_REQUEST, DENIED
    }
    public record Result(Status status, String serverId, String grantId) {
        public Result(Status status, String serverId) { this(status, serverId, null); }
    }
    private final ShadowClient transport;

    public AssignmentClient(Path path, int timeoutMs) {
        transport = new ShadowClient(path, timeoutMs);
    }

    private static Result parse(String response, String op, String target) throws IOException {
        String grantId = null;
        var grant = Pattern.compile(",\"grant_id\":\"([0-9a-f]{32})\"\\}$").matcher(response);
        if (grant.find()) {
            grantId = grant.group(1);
            response = response.substring(0, grant.start()) + "}";
        }
        var m = RESPONSE.matcher(response);
        if (!m.matches()) throw new IOException("invalid assignment response");
        try {
            Status status = Status.valueOf(m.group(1));
            String server = m.group(3);
            boolean carriesServer = switch (status) {
                case ASSIGNED, EXISTING, WAIT_EXISTING, WAIT_RESERVATION, MATCH,
                     START_CANDIDATE, START_CLAIMED, RESULT_RECORDED -> true;
                default -> false;
            };
            if (carriesServer != (server != null)) throw new IOException("inconsistent response");
            boolean valid = switch (status) {
                case UNAVAILABLE, BAD_REQUEST, DENIED -> true;
                case ASSIGNED, EXISTING, WAIT_RESERVATION, NO_CANDIDATE -> op.equals("resolve");
                case WAIT_EXISTING -> true;
                case MATCH -> op.equals("verify");
                case START_CANDIDATE -> op.equals("check_start");
                case START_CLAIMED -> op.equals("claim_start") || op.equals("claim_start_logged") || op.equals("claim_start_evidenced");
                case RESULT_RECORDED -> op.equals("record_start_result");
            };
            if (!valid) throw new IOException("unexpected operation status");
            if (target != null && server != null && !target.equals(server))
                throw new IOException("target mismatch");
            if ((grantId != null) != (op.equals("claim_start_evidenced") && status == Status.START_CLAIMED))
                throw new IOException("missing or unexpected grant ID");
            return new Result(status, server, grantId);
        } catch (IllegalArgumentException ex) {
            throw new IOException("unknown status");
        }
    }

    public Result resolve(UUID player) throws IOException {
        return request(player, "resolve", null);
    }

    public Result verify(UUID player, String target) throws IOException {
        return targetRequest(player, "verify", target);
    }

    public Result checkStart(UUID player, String target) throws IOException {
        return targetRequest(player, "check_start", target);
    }

    /** Consume once, immediately before dispatch; never retry a lost success. */
    public Result claimStart(UUID player, String target) throws IOException {
        return targetRequest(player, "claim_start", target);
    }

    /** Requires the journal-enabled service; never falls back to claimStart. */
    public Result claimStartLogged(UUID player, String target, String panelId) throws IOException {
        if (target == null || !target.matches("[a-z][a-z0-9_-]{0,63}")
            || panelId == null || !panelId.matches("[0-9a-f]{8}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
            || player == null || player.equals(new UUID(0, 0)))
            throw new IOException("invalid logged claim");
        return parse(transport.exchange("{\"version\":1,\"op\":\"claim_start_logged\""
            + ",\"player_uuid\":\"" + player + "\",\"target\":\"" + target
            + "\",\"panel_id\":\"" + panelId + "\"}\n"), "claim_start_logged", target);
    }

    public Result claimStartEvidenced(UUID player, String target, String panelId) throws IOException {
        return evidenceRequest(player, target, panelId, "claim_start_evidenced", "");
    }

    public Result recordStartResult(UUID player, String target, String panelId, String grantId, int code) throws IOException {
        if (grantId == null || !grantId.matches("[0-9a-f]{32}") || !(code == 0 || code >= 200 && code <= 599))
            throw new IOException("invalid result");
        return evidenceRequest(player, target, panelId, "record_start_result",
            ",\"grant_id\":\"" + grantId + "\",\"http_status\":" + code);
    }

    private Result evidenceRequest(UUID player, String target, String panelId, String op, String tail) throws IOException {
        if (target == null || !target.matches("[a-z][a-z0-9_-]{0,63}")
            || panelId == null || !panelId.matches("[0-9a-f]{8}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
            || player == null || player.equals(new UUID(0, 0)))
            throw new IOException("invalid evidence request");
        return parse(transport.exchange("{\"version\":1,\"op\":\"" + op
            + "\",\"player_uuid\":\"" + player + "\",\"target\":\"" + target
            + "\",\"panel_id\":\"" + panelId + "\"" + tail + "}\n"), op, target);
    }

    private Result targetRequest(UUID player, String op, String target) throws IOException {
        if (target == null || !target.matches("[a-z][a-z0-9_-]{0,63}"))
            throw new IOException("invalid target");
        return request(player, op, target);
    }

    private Result request(UUID player, String op, String target) throws IOException {
        if (player == null || player.equals(new UUID(0, 0))) throw new IOException("invalid UUID");
        String tail = target == null ? "" : ",\"target\":\"" + target + "\"";
        return parse(transport.exchange("{\"version\":1,\"op\":\"" + op
            + "\",\"player_uuid\":\"" + player + "\"" + tail + "}\n"), op, target);
    }
}
