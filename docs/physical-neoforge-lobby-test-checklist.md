# Physical NeoForge lobby fallback — design and runtime checklist

Status: **DESIGN READY; isolated runtime validation not yet executed**.

This is the C05-9 follow-up to the confirmed C05-8C failure. It reuses VPP's existing physical holding-server path; it does not introduce a new protocol or weaken backend authentication.

## Why this path

C05-8C tested a Minecraft 1.21.1 NeoForge client with VPP 0.9.6-beta and LimboAPI 1.2.0. The client rejected the VPP Virtual Waiting Limbo because it was not running NeoForge. The current virtual-waiting adapter must not be treated as compatible with this tested client/modpack combination.

A physical NeoForge lobby is a real NeoForge backend. The client therefore completes a normal modded-server handshake when it enters the lobby. For the lobby-to-target transfer, the lobby and target must have compatible Minecraft/NeoForge versions and the client-required mod set.

## Existing VPP behavior confirmed in the branch

- `PlayerConnectionHandler.handleOfflineServerConnection` attempts virtual holding first. When virtual holding is disabled, `sendToLimboOnStart` selects the existing physical holding-server path.
- `findHoldingServer()` checks configured physical limbos first, then falls back to `LobbyBalancerManager.pickLobby()`. For this NeoForge test, leave the physical `limbos` list empty so the NeoForge lobby is selected.
- `VelocityPteroPower` only creates `LobbyBalancerManager` when `lobbyBalancer.enableBuiltin: true`. With it false, no lobby manager is available to the holding-server selection path.
- `pickLobby()` only considers lobby names that are both managed in VPP's `servers` configuration and registered in Velocity. Managed lobbies must also report online through the panel API before they are selected.
- The existing startup watcher owns the target START request, wait queue, readiness/settle checks and later transfer. The new lobby does not need to implement this queue itself.

A regression test in `PlayerConnectionScenariosTest` covers routing an offline target switch to a configured lobby when virtual holding is disabled, and keeping a player already on that lobby there while the target starts. This verifies the VPP decision path, not the NeoForge network handshake.

## Isolated configuration

Use only a separate test proxy, a separate panel server entry for the lobby, and a separate NeoForge lobby instance. Do not modify production proxy/backend configuration or existing backend mods, forwarding secrets, authentication, or server settings.

VPP configuration (merge these values into the existing test configuration; preserve unrelated settings):

```yaml
virtualLimbo:
  enabled: false
  initialLoginEnabled: false

lobbyBalancer:
  enableBuiltin: true
  lobbies:
    - neoforge-lobby
  limbos: []
  minOnline: 1
  maxOnline: 1
  autoScaleEnabled: false
  scaleDownEnabled: false
  sendToLimboOnStart: true

servers:
  neoforge-lobby:
    id: "REPLACE_WITH_TEST_PANEL_SERVER_ID"
    timeout: -1
    startupJoinDelay: 2
```

Also register the same lobby in the isolated `velocity.toml`:

```toml
[servers]
neoforge-lobby = "127.0.0.1:25580"
```

Use an unused isolated port in place of `25580` if needed. Keep the lobby backend reachable only through the proxy/private test network. `timeout: -1` prevents VPP's idle-shutdown policy from stopping the lobby. `minOnline: 1` keeps one lobby available; the auto-scale and scale-down features remain disabled for this single-lobby test.

Important configuration details:

- Keep `lobbyBalancer.enableBuiltin: true`; otherwise VPP does not construct the lobby manager.
- Keep `lobbyBalancer.limbos: []`; the current handler prefers a configured physical limbo before a lobby.
- Set `sendToLimboOnStart: true` explicitly. Its default is based on whether physical limbos are configured, and this plan intentionally has none.
- Keep `virtualLimbo.enabled: false` so the NeoForge client is not sent to LimboAPI.
- Add the lobby to both Velocity's `[servers]` and VPP's `servers` with the correct panel ID.
- Build the lobby from the same Minecraft version, exact NeoForge build, and client-required modpack as the target. Keep the proxy-forwarding integration and secret consistent with the isolated proxy. Do not disable authentication or forwarding to make the test pass.

## Runtime test sequence

1. Create a new isolated NeoForge lobby instance using a copy of the target's compatible modpack. Do not repurpose the existing target server as the lobby.
2. Register it in the isolated Velocity proxy and VPP config. Start it and confirm the panel reports it online and Velocity can reach it.
3. Keep the test target backend offline. Keep a separate source backend online.
4. Connect the NeoForge client to the isolated proxy and enter the source backend.
5. Request the offline target (for example, `/server testtarget`).
6. Confirm VPP transfers the player to `neoforge-lobby`, sends exactly one START request for the target, and keeps the player connected there while the target starts.
7. When the target is online and its settle delay completes, confirm VPP transfers the player from the lobby to the target and the NeoForge client remains connected.
8. Repeat while already standing in the lobby. The player must stay there while the target starts; VPP must not bounce the player or issue a duplicate START.
9. Repeat with the target already online to confirm the normal direct transfer path.
10. Optionally stop the test lobby in the isolated environment and verify the documented fallback: the player remains on the current source backend while queued, or receives the configured safe failure. The client must never be sent to Virtual Waiting Limbo.

## Evidence and acceptance criteria

Record the VPP commit, Velocity build, Java version, lobby/target Minecraft and NeoForge builds, modpack identity, redacted configuration, client screenshot, proxy logs, lobby and target logs, and mock/panel power events.

Expected evidence:

- A VPP message indicating redirection to `neoforge-lobby` while the target starts.
- `[server connection] player -> neoforge-lobby has connected`.
- Exactly one target START request.
- Target-online and settle messages followed by `[server connection] player -> testtarget has connected`.
- A successful player join in the target NeoForge log.
- No `VPP Virtual Waiting Limbo` connection attempt and no NeoForge handshake rejection.

**PASS** requires the real NeoForge client to stay connected through lobby entry and target transfer. Unit tests and CI only validate routing/build behavior; they do not replace this live handshake test.

Do not deploy to production or merge PR #1 as part of C05-9. Keep the PR Draft until runtime evidence has been reviewed.
