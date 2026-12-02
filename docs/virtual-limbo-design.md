# Virtual limbo integration

## Status
Design requirements; implementation and runtime compatibility not yet verified.

## Mandatory constraints
- No changes to existing backend servers: no additional mods/plugins, version changes, or configuration edits.
- Preserve authentication, forwarding security, permissions, maintenance, whitelist, rate limits and existing VPP lifecycle behavior. Do not silently weaken security to enable connectivity.
- Support mixed backend Minecraft versions and client-specific virtual waiting protocols. Initial validation targets 1.20.1, 1.21.1 and 26.3 where supported by Velocity/LimboAPI. This is not arbitrary cross-version modded backend translation; transfer requires compatible client, backend and existing forwarding configuration.
- Virtual waiting must not require a physical waiting server. Keep existing physical waiting behavior as an optional compatibility path when virtual waiting is disabled.
- Start target on demand, queue while starting, automatically transfer when ready, and report incompatibility or failures without endless retries.

## Proposed architecture
Optional LimboAPI integration in VPP core; preserve all existing admission checks before entering virtual waiting. Track virtual sessions explicitly rather than assuming Player.getCurrentServer() is present. Use LimboAPI session transfer and observe backend connection events with bounded timeout; handle cancellation, disconnect and shutdown. Verify initial-login authentication ordering before implementing entry. Do not assume public addon routing hooks preserve the core admission checks.

## Acceptance tests
- Existing baseline tests remain passing with virtual mode disabled.
- Authenticated initial login and transfer from an existing backend; no admission bypass.
- Offline target starts once, multiple players queue, successful transfers clear queue.
- Disconnect, startup timeout, API timeout, incompatible client/backend and failed transfer are handled safely.
- Mixed-version virtual waiting sessions with representative compatible backend transfers; Forge, NeoForge and Vanilla as supported by existing connection setup.
- No changes to production backend settings or mods during tests.

## Baselines and open issues
VPP baseline e852f21 (0.9.6-beta); prior local baseline verify passed 92 tests. LimboAPI 1.2.0 with typed Gson map compatibility fix previously initialized on the test Velocity 4.3.2-SNAPSHOT. Actual login/transfer remains unverified. Existing modern forwarding compatibility is a separate prerequisite; if a backend cannot already accept the secure proxy connection, report that limitation rather than modify it. Panel API timeouts also need independent handling.
