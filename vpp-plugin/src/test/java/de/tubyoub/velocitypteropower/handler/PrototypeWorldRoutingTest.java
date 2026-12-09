package de.tubyoub.velocitypteropower.handler;

import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.config.ProxyConfig;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import de.tubyoub.velocitypteropower.VelocityPteroPower;
import de.tubyoub.velocitypteropower.http.PanelAPIClient;
import de.tubyoub.velocitypteropower.manager.ConfigurationManager;
import de.tubyoub.velocitypteropower.manager.MessagesManager;
import de.tubyoub.velocitypteropower.manager.WhitelistManager;
import de.tubyoub.velocitypteropower.model.PteroServerInfo;
import de.tubyoub.velocitypteropower.scaling.AssignmentClient;
import de.tubyoub.velocitypteropower.util.FilteredComponentLogger;
import de.tubyoub.velocitypteropower.util.RateLimitTracker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class PrototypeWorldRoutingTest {
    private ProxyServer proxy;
    private VelocityPteroPower plugin;
    private PanelAPIClient api;
    private WhitelistManager whitelist;
    private Player player;
    private RegisteredServer alpha, beta, lobby;
    private PlayerConnectionHandler handler;
    private AssignmentClient.Result resolved, verified;
    private boolean fail;
    private boolean claimOk;
    private boolean journalUnavailable;
    private int claims;
    private int results;
    private boolean resultUnavailable;
    private int resultCode;
    private static final String GID = "a".repeat(32);
    private final java.util.ArrayDeque<Runnable> tasks = new java.util.ArrayDeque<>();
    private ProxyConfig proxyConfig;

    private RegisteredServer server(String name) {
        var server = mock(RegisteredServer.class);
        when(server.getServerInfo()).thenReturn(new ServerInfo(name,
            InetSocketAddress.createUnresolved(name, 25565)));
        when(proxy.getServer(name)).thenReturn(Optional.of(server));
        return server;
    }

    @BeforeEach void setup() {
        proxy = mock(ProxyServer.class);
        plugin = mock(VelocityPteroPower.class);
        api = mock(PanelAPIClient.class);
        whitelist = mock(WhitelistManager.class);
        proxyConfig = mock(ProxyConfig.class);
        when(proxy.getConfiguration()).thenReturn(proxyConfig);
        when(proxyConfig.isOnlineMode()).thenReturn(true);
        when(plugin.getApiClient()).thenReturn(api);
        when(plugin.getWhitelistManager()).thenReturn(whitelist);
        when(whitelist.isPlayerWhitelisted(anyString(), anyString())).thenReturn(true);
        when(plugin.getFilteredLogger()).thenReturn(mock(FilteredComponentLogger.class));
        when(plugin.getConfigurationManager()).thenReturn(mock(ConfigurationManager.class));
        when(plugin.getMessagesManager()).thenReturn(mock(MessagesManager.class));
        when(plugin.getRateLimitTracker()).thenReturn(mock(RateLimitTracker.class));
        when(plugin.getServerInfoMap()).thenReturn(Map.of(
            "alpha", new PteroServerInfo("srv-a",30,0,false),
            "beta", new PteroServerInfo("srv-b",30,0,false)));
        when(plugin.getStartingServers()).thenReturn(ConcurrentHashMap.newKeySet());
        when(plugin.getWaitingPlayers()).thenReturn(new ConcurrentHashMap<>());
        when(plugin.getPlayerCooldowns()).thenReturn(new ConcurrentHashMap<>());
        when(plugin.getStartInitiators()).thenReturn(new ConcurrentHashMap<>());
        when(plugin.getStartingServersSince()).thenReturn(new ConcurrentHashMap<>());
        when(api.isServerOnline("alpha","srv-a")).thenReturn(true);
        when(api.isServerOnline("beta","srv-b")).thenReturn(true);
        player = mock(Player.class);
        UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        when(player.getUsername()).thenReturn("Fixture");
        when(player.isActive()).thenReturn(true);
        when(player.getCurrentServer()).thenReturn(Optional.empty());
        when(proxy.getPlayer(id)).thenReturn(Optional.of(player));
        alpha = server("alpha"); beta = server("beta"); lobby = server("holding");
        resolved = new AssignmentClient.Result(AssignmentClient.Status.EXISTING,"alpha");
        verified = new AssignmentClient.Result(AssignmentClient.Status.MATCH,"alpha");
        makeHandler(false);
    }

    private void makeHandler(boolean cold) {
        handler = new PlayerConnectionHandler(proxy, plugin, new PrototypeWorldGate(
            new PrototypeWorldGate.Port() {
                public AssignmentClient.Result resolve(UUID p) throws IOException {
                    if (fail) throw new IOException("fixture");
                    return resolved;
                }
                public AssignmentClient.Result verify(UUID p, String target) throws IOException {
                    if (fail) throw new IOException("fixture");
                    return verified;
                }
                public AssignmentClient.Result claimStartEvidenced(UUID p, String target, String panelId) throws IOException {
                    claims++;
                    assertEquals("srv-a", panelId);
                    if (journalUnavailable) throw new IOException("journal unavailable");
                    return new AssignmentClient.Result(claimOk ? AssignmentClient.Status.START_CLAIMED
                        : AssignmentClient.Status.WAIT_EXISTING, target, claimOk ? GID : null);
                }
                public AssignmentClient.Result recordStartResult(UUID p, String target, String panelId, String gid, int code) throws IOException {
                    assertEquals(GID, gid);
                    assertEquals("srv-a", panelId);
                    results++;
                    resultCode = code;
                    if (resultUnavailable) throw new IOException("result unavailable");
                    return new AssignmentClient.Result(AssignmentClient.Status.RESULT_RECORDED,target);
                }
            }, Set.of("alpha","beta"), Set.of("holding"), cold));
    }

    private de.tubyoub.velocitypteropower.service.ServerStateCache coldFixture() {
        makeHandler(true);
        when(api.startObserved("srv-a")).thenReturn(204);
        var conn = mock(com.velocitypowered.api.proxy.ServerConnection.class);
        when(conn.getServer()).thenReturn(lobby);
        when(player.getCurrentServer()).thenReturn(Optional.of(conn));
        when(player.getProtocolState()).thenReturn(com.velocitypowered.api.network.ProtocolState.PLAY);
        when(api.isServerOnline("alpha","srv-a")).thenReturn(false);
        resolved = new AssignmentClient.Result(AssignmentClient.Status.WAIT_EXISTING,"alpha");
        var cfg = plugin.getConfigurationManager();
        when(cfg.resolveStartupTimeout(any())).thenReturn(60);
        when(cfg.getMaxOnlineServers()).thenReturn(2);
        var lifecycle = mock(de.tubyoub.velocitypteropower.lifecycle.ServerLifecycleManager.class);
        when(plugin.getServerLifecycleManager()).thenReturn(lifecycle);
        when(lifecycle.countOnlineServersExcluding(Set.of())).thenReturn(0);
        when(plugin.getRateLimitTracker().canMakeRequest()).thenReturn(true);
        var cache = new de.tubyoub.velocitypteropower.service.ServerStateCache(30);
        cache.put("srv-a", de.tubyoub.velocitypteropower.service.ServerStateCache.State.OFFLINE);
        when(plugin.getServerStateCache()).thenReturn(cache);
        var scheduler = mock(com.velocitypowered.api.scheduler.Scheduler.class);
        when(proxy.getScheduler()).thenReturn(scheduler);
        when(scheduler.buildTask(eq(plugin), any(Runnable.class))).thenAnswer(inv -> {
            Runnable r = inv.getArgument(1);
            var builder = mock(com.velocitypowered.api.scheduler.Scheduler.TaskBuilder.class);
            when(builder.delay(anyLong(), any(java.util.concurrent.TimeUnit.class))).thenReturn(builder);
            when(builder.schedule()).thenAnswer(x -> {
                tasks.add(r);
                return mock(com.velocitypowered.api.scheduler.ScheduledTask.class);
            });
            return builder;
        });
        return cache;
    }

    private void queueCold() {
        var e = new ServerPreConnectEvent(player,beta);
        handler.onServerPreConnect(e);
        assertFalse(e.getResult().isAllowed());
    }

    @Test void claimedStartAndExactTargetTransfer() {
        var cache = coldFixture();
        claimOk = true;
        queueCold();
        queueCold();
        assertEquals(1,tasks.size());
        assertTrue(handler.hasActiveWaiters("alpha"));
        tasks.remove().run();
        assertEquals(1,claims);
        verify(api,times(1)).startObserved("srv-a");
        assertEquals(1,results);
        assertEquals(204,resultCode);
        verified = new AssignmentClient.Result(AssignmentClient.Status.WAIT_EXISTING,"alpha");
        tasks.remove().run();
        verify(player,never()).createConnectionRequest(any());
        cache.put("srv-a",de.tubyoub.velocitypteropower.service.ServerStateCache.State.RUNNING);
        when(api.isServerOnline("alpha","srv-a")).thenReturn(true);
        verified = new AssignmentClient.Result(AssignmentClient.Status.MATCH,"alpha");
        var builder = mock(com.velocitypowered.api.proxy.ConnectionRequestBuilder.class);
        when(player.createConnectionRequest(alpha)).thenReturn(builder);
        resolved = new AssignmentClient.Result(AssignmentClient.Status.EXISTING,"alpha");
        var premature = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(premature);
        assertFalse(premature.getResult().isAllowed());
        when(builder.connect()).thenAnswer(inv -> {
            var event = new ServerPreConnectEvent(player,alpha);
            handler.onServerPreConnect(event);
            handler.onPrototypeFinalConnect(event);
            assertEquals(Optional.of(alpha),event.getResult().getServer());
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        });
        tasks.remove().run();
        verify(player,times(1)).createConnectionRequest(alpha);
        verify(player,never()).createConnectionRequest(beta);
        assertFalse(handler.hasActiveWaiters("alpha"));
        assertTrue(tasks.isEmpty());
    }

    @Test void noClaimNoPower() {
        coldFixture();
        queueCold();
        tasks.remove().run();
        assertEquals(1,claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
        assertTrue(tasks.isEmpty());
    }

    @Test void journalFailureNeverFallsBackToPower() {
        coldFixture();
        claimOk = true;
        journalUnavailable = true;
        queueCold();
        tasks.remove().run();
        assertEquals(1, claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
        assertTrue(tasks.isEmpty());
    }

    @Test void resultFailureStopsPollingAndNeverRetries() {
        coldFixture();
        claimOk = true;
        resultUnavailable = true;
        queueCold();
        tasks.remove().run();
        verify(api,times(1)).startObserved("srv-a");
        assertEquals(1,results);
        assertTrue(tasks.isEmpty());
        verify(api,never()).powerServer(anyString(),any());
    }

    @Test void unknownResponseRecordedAndNeverRetries() {
        coldFixture();
        claimOk = true;
        when(api.startObserved("srv-a")).thenReturn(0);
        queueCold();
        tasks.remove().run();
        verify(api,times(1)).startObserved("srv-a");
        assertEquals(1,results);
        assertEquals(0,resultCode);
        assertTrue(tasks.isEmpty());
    }

    @Test void unknownPanelStateDeniedBeforeClaim() {
        var cache = coldFixture();
        cache.clear();
        queueCold();
        tasks.remove().run();
        assertEquals(0,claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void staleSessionDeniedBeforeClaim() {
        coldFixture();
        queueCold();
        when(proxy.getPlayer(player.getUniqueId())).thenReturn(Optional.of(mock(Player.class)));
        tasks.remove().run();
        assertEquals(0,claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void unknownCapacityDeniedBeforeClaim() {
        coldFixture();
        when(plugin.getServerLifecycleManager().countOnlineServersExcluding(Set.of())).thenReturn(-1);
        queueCold();
        tasks.remove().run();
        assertEquals(0,claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void whitelistRevokedBeforeDispatch() {
        coldFixture();
        queueCold();
        when(whitelist.isPlayerWhitelisted("alpha","Fixture")).thenReturn(false);
        tasks.remove().run();
        assertEquals(0,claims);
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void disconnectCancelsWaiting() {
        coldFixture();
        claimOk = true;
        queueCold();
        tasks.remove().run();
        handler.cancelPendingConnect(player.getUniqueId());
        tasks.remove().run();
        verify(api,times(1)).startObserved("srv-a");
        verify(player,never()).createConnectionRequest(any());
        assertFalse(handler.hasActiveWaiters("alpha"));
    }

    @Test void selectedTargetUsesNormalPolicyAndLateGate() {
        var e = new ServerPreConnectEvent(player,beta);
        handler.onServerPreConnect(e);
        handler.onPrototypeFinalConnect(e);
        assertEquals(Optional.of(alpha),e.getResult().getServer());
        verify(whitelist, atLeastOnce()).isPlayerWhitelisted("alpha","Fixture");
        verify(api, atLeastOnce()).isServerOnline("alpha","srv-a");
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void lateRewriteRejected() {
        var e = new ServerPreConnectEvent(player,beta);
        handler.onServerPreConnect(e);
        e.setResult(ServerPreConnectEvent.ServerResult.allowed(beta));
        handler.onPrototypeFinalConnect(e);
        assertFalse(e.getResult().isAllowed());
    }

    @Test void offlineDoesNotStartOrQueue() {
        when(api.isServerOnline("alpha","srv-a")).thenReturn(false);
        var e = new ServerPreConnectEvent(player,beta);
        handler.onServerPreConnect(e);
        assertFalse(e.getResult().isAllowed());
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
        assertTrue(plugin.getWaitingPlayers().isEmpty());
    }

    @Test void waitAndFailureFailClosed() {
        resolved = new AssignmentClient.Result(AssignmentClient.Status.WAIT_EXISTING,"alpha");
        var e = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(e);
        assertFalse(e.getResult().isAllowed());
        fail = true;
        var f = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(f);
        assertFalse(f.getResult().isAllowed());
        verify(api,never()).powerServer(anyString(),any());
        verify(api,never()).startObserved(anyString());
    }

    @Test void priorDenialAndOfflineAuthenticationPreserved() {
        var e = new ServerPreConnectEvent(player,alpha);
        e.setResult(ServerPreConnectEvent.ServerResult.denied());
        handler.onServerPreConnect(e);
        handler.onPrototypeFinalConnect(e);
        assertFalse(e.getResult().isAllowed());
        when(proxyConfig.isOnlineMode()).thenReturn(false);
        var f = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(f);
        assertFalse(f.getResult().isAllowed());
    }

    @Test void holdingAllowedUnknownDenied() {
        var e = new ServerPreConnectEvent(player,lobby);
        handler.onServerPreConnect(e);
        handler.onPrototypeFinalConnect(e);
        assertEquals(Optional.of(lobby),e.getResult().getServer());
        var f = new ServerPreConnectEvent(player,server("unknown"));
        handler.onServerPreConnect(f);
        assertFalse(f.getResult().isAllowed());
    }

    @Test void finalStateChangeDenied() {
        var e = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(e);
        when(whitelist.isPlayerWhitelisted("alpha","Fixture")).thenReturn(false);
        handler.onPrototypeFinalConnect(e);
        assertFalse(e.getResult().isAllowed());
    }

    @Test void oldSessionDenied() {
        var e = new ServerPreConnectEvent(player,alpha);
        handler.onServerPreConnect(e);
        when(proxy.getPlayer(player.getUniqueId())).thenReturn(Optional.of(mock(Player.class)));
        handler.onPrototypeFinalConnect(e);
        assertFalse(e.getResult().isAllowed());
    }
}
