# MCAM Admission Coordination — Isolated Runtime Checklist

**Status:** implementation in progress; do not enable in production.

This test validates the low-power path: VPP accepts a player request, obtains a short-lived admission reservation from MCAM, starts only the requested backend, keeps the player in Configuration Holding, and releases the reservation only after the player reaches the backend or a terminal outcome is confirmed.

There is no physical lobby in this design. Virtual Limbo must remain disabled for the tested NeoForge 1.21.1 client path; C05-8C with LimboAPI 1.2.0 failed.

## 1. Isolation and safety

- Use a dedicated test Velocity proxy and a dedicated Pterodactyl test backend.
- Use the MCAM feature branch / Draft PR #3, not the production installation.
- With coordination requested (including invalid startup settings), VPP delegates all built-in automatic shutdown paths to MCAM: normal idle stop, stop retries, abandoned cold start, lobby scale-down and proxy-exit stop. Legacy mode is unchanged. Explicit administrative stop/restart commands and external addons are outside this policy; do not invoke them during this test.
- Keep MCAM's real shutdown implementation in DRY RUN. Do not send Pterodactyl `stop` signals during this test.
- Do not use production server UUIDs, panel credentials, or production player data.
- Ensure the test backend is not also used by another proxy or monitor.
- Record the original MCAM and VPP configuration and take backups before changing them.

## 2. Private coordinator transport

MCAM binds only to loopback or a private IPv4 address. If VPP runs inside a Pterodactyl container, `127.0.0.1` refers to the container itself. Select the host-side private address reachable from the actual Velocity container network; do not guess the Docker gateway.

Create a fresh shared secret on the MCAM host and keep it out of shell history and logs:

```bash
sudo install -d -o root -g root -m 700 /etc/minecraft-auto-manager
sudo sh -c 'umask 077; openssl rand -hex 32 > /etc/minecraft-auto-manager/coordinator_secret'
sudo chown root:root /etc/minecraft-auto-manager/coordinator_secret
sudo chmod 600 /etc/minecraft-auto-manager/coordinator_secret
```

Set the MCAM config (replace the bind address with the verified private host address):

```json
{
  "power_coordinator": {
    "enabled": true,
    "host": "PRIVATE_HOST_IPV4",
    "port": 8766,
    "secret_file": "/etc/minecraft-auto-manager/coordinator_secret",
    "reservation_ttl": 900,
    "max_reservations_per_server": 64
  }
}
```

Set VPP's `VPP_COORDINATOR_SECRET` environment variable to the same secret, without printing it. Configure VPP:

```yaml
powerCoordinator:
  enabled: true
  url: "http://PRIVATE_HOST_IPV4:8766"
  serverUuids:
    testbackend: "FULL-PTERODACTYL-SERVER-UUID"
```

Allow TCP/8766 only from the trusted Velocity container network. Do not bind to `0.0.0.0` or a public address. Restart MCAM and the isolated proxy after changing the settings.

The MCAM lease defaults to 900 seconds. Keep it longer than the maximum `startupTimeoutSeconds` configured in VPP; increase the MCAM TTL if the VPP timeout is raised above 600 seconds.

## 3. Configuration

- Set `virtualLimbo.enabled: false` and `virtualLimbo.initialLoginEnabled: false` for this NeoForge client path.
- Set `initialHolding.defaultMode: INHERIT` and the target backend's `initialHolding.serverOverrides.<backend>: CONFIGURATION`.
- Keep `lobbyBalancer.enableBuiltin: false` unless another independent use requires it.
- Do not configure a physical holding lobby or limbo server for this test.
- Ensure the target alias maps to the exact full Pterodactyl UUID in `powerCoordinator.serverUuids`.
- Ensure the NeoForge backend remains stopped before the first connection attempt.

## 4. Runtime test cases

| ID | Action | Expected result |
|---|---|---|
| A01 | Connect while target backend is stopped | VPP obtains one admission reservation before issuing START |
| A02 | Observe the player during startup | Player remains in Configuration Holding; no physical lobby is started |
| A03 | Observe MCAM while reservation is active | Idle-stop candidate is blocked with `ADMISSION_BLOCKED` |
| A04 | Let backend become READY | Original client connection resumes directly to the requested backend |
| A05 | Confirm backend join | VPP releases the exact reservation; MCAM can later consider the server idle |
| A06 | Deny admission (wrong UUID / unknown server) | VPP denies the connection and sends no START request |
| A07 | Stop the MCAM coordinator API | VPP fails closed and sends no START request |
| A08 | Disconnect while Configuration Holding | Reservation is released only after cancellation is confirmed |
| A09 | Restart MCAM during an active reservation | Persisted reservation remains active after MCAM restarts |
| A10 | Let startup timeout elapse | VPP cancels the player wait; no stale dispatch is treated as successful |
| A11 | A later event listener re-enables a denied route or redirects to an unreserved backend | Final admission check denies the route; no unreserved backend connection |
| A12 | VPP idle timer, abandoned startup timer, stop retry, lobby scale-down or proxy-exit stop triggers | No VPP automatic STOP in coordinated mode; MCAM remains DRY RUN |

For A03, use a temporary low idle threshold only in the isolated environment. Restore the original value afterward. The test must observe a blocked shutdown decision, never a real stop signal.

## 5. Evidence to collect

- MCAM monitor log showing coordinator availability and `ADMISSION_BLOCKED` while the reservation is active.
- MCAM reservation state file metadata (do not print reservation tokens).
- VPP logs showing admission acquired, Configuration Holding started/READY, backend transfer, and reservation release confirmation.
- Mock panel logs proving exactly one START request and zero STOP requests.
- NeoForge logs proving the player joined the intended backend.
- Before/after server state and process/port evidence.
- CI run URLs and commit SHAs for both Draft PRs.

## 6. Pass criteria

- No backend START is sent before admission succeeds.
- No MCAM idle-stop candidate proceeds while a reservation exists or the coordinator is unavailable.
- The player waits in Configuration Holding without an always-on lobby.
- The player reaches only the requested backend.
- The reservation is released on confirmed join or confirmed cancellation; uncertain outcomes remain fail-closed until lease expiry.
- No real STOP request is issued in this phase.

**Release gate:** this checklist must pass in isolation before `powerCoordinator.enabled` is considered for production. Production deployment, PR merge, and real shutdown activation are out of scope.

## Lease expiry and reconnect recovery

MCAM returns the actual remaining lease as `remaining_ms`. VPP subtracts the full request round-trip conservatively, uses a monotonic local clock, and refuses new dispatch when 120 seconds or less remain. Keep MCAM's lease comfortably above the maximum VPP startup timeout plus the 120-second margin, initial check delay and transport overhead. The current default is 900 seconds; shorter TTL settings may intentionally refuse admission.

A replacement authenticated connection may abandon a previous locally UNCERTAIN entry only if there is no pending dispatch. It obtains a new request ID and never sends a release for the old entry; MCAM retains any orphan lease until its natural expiry. A potentially in-flight dispatch is not abandoned. Test response loss, reconnect, expiry before dispatch, and a lost release response. The 120-second margin alone does not prove an already-dispatched connection has finished before remote lease expiry. Do not enable real STOP until in-flight expiry/restart safety and clock behavior have been validated.

## Durable dispatch protection

Before a new backend dispatch, the final pre-connect event must pause and obtain an authenticated MCAM `/v1/admission/pin` acknowledgement. The event remains denied until confirmation and exact-session revalidation. Pinned entries survive TTL expiry and MCAM restart. A lost pin acknowledgement never authorizes a connection; the known token can be released if no dispatch began. If release is uncertain after an actual dispatch, the durable pin must not expire. Verify that restart and elapsed TTL do not permit STOP, then confirm normal backend arrival removes the pin. Recovery of orphaned pins after a proxy crash requires separate operator reconciliation; never delete the state file or downgrade it. Real STOP remains disabled.

## Fault denial and background start policy

The MCAM acquire response may contain `{"token":null,"reason":"SHUTDOWN_FAULT"}`.
This is an explicit denial (no reservation), not a transport failure. VPP
shows a fixed recovery message without exposing raw errors. A player already
on a lobby/backend remains there; an initial login without a backend is denied
with the message, not redirected through an unreserved backend. No automatic
retry/START/holding transfer is scheduled by this denial. A new connection
attempt after administrator recovery must obtain a fresh admission. Older MCAM
null-token responses retain the generic denial; older VPP clients still deny.

When coordination is requested, unreserved background starts (always-online
keeper, lobby/limbo scaling, linked peers and capacity-watcher retries) are
suppressed, including invalid coordination configuration. Prestart independent
holding infrastructure under a separately approved operating procedure; no
automatic start fallback is authorized. This is a conservative functional
restriction until each such path can acquire its own durable protection.
Explicit admin commands, external Panel operations, direct backend access,
third-party addons and previously in-flight operations must still be fenced
operationally. This does not establish distributed exactly-once cold START
across proxies or prove live Velocity/MCAM deployment compatibility. All
proxies must share the same coordinator with correct UUID mapping. No live
power operation or release publication is part of this change.

Coordinated player cold START uses immediate local submission rather than the
legacy rate-limit scheduler queue. The exact current admission/session and
rate limit are checked again at submission. This removes locally deferred START
work, not the possibility of a previously dispatched ambiguous Panel request.
A distributed START ownership/terminal-proof protocol is still required before
claiming exactly-once or production-safe power control across proxies.

## R09-12B: one-shot coordinated player START

The exact reservation must obtain a separate authenticated claim-start grant
from MCAM before the player path submits START. The event is held denied while
that RPC runs on the coordinator worker; no legacy Panel request queue or
retry. A missing endpoint, malformed response, explicit denial, lost response,
expired lease, cancelled or replaced session, or stale local startup generation
cannot authorize a new submission. Local cancellation before the submission
commit prevents the call; cancellation after commitment cannot revoke an
in-flight HTTP operation and defers lease cleanup until the call returns.
The coordinator's separate durable START intent remains even after release.

Only the Pterodactyl transport is enabled for this experimental path. Its
configured identifier must match the first eight characters of the explicitly
mapped full UUID. The mapping and Panel identity must be independently verified
before deployment. Other transports fail closed; legacy behavior is unchanged.
Dedicated START transport bypasses the mutable addon power-signal event to
prevent rewriting START into another power signal. Route/maintenance controls
still run before START; external addons/admin power paths must be fenced.
HTTP 204 means acknowledgement, not proof of Wings completion. No application
retry or fallback after any result, including 204. No automatic MCAM START
intent release yet. Do not mix old proxies, or enable real STOP/START until
terminal settlement and live integration are qualified. Production AERO stays
untouched.

Unsupported Panel transports or mismatched short identifiers are rejected before
claiming START ownership. Pterodactyl START uses a bounded ten-second HTTP wait;
interrupt or timeout cancels the client wait, not the remote Panel operation.
The short identifier check is not a live Panel UUID attestation. A correct,
unchanged mapping and fenced external operations remain prerequisites.
