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
            }, Set.of("alpha","beta"), Set.of("holding")));
    }

    @Test void selectedTargetUsesNormalPolicyAndLateGate() {
        var e = new ServerPreConnectEvent(player,beta);
        handler.onServerPreConnect(e);
        handler.onPrototypeFinalConnect(e);
        assertEquals(Optional.of(alpha),e.getResult().getServer());
        verify(whitelist, atLeastOnce()).isPlayerWhitelisted("alpha","Fixture");
        verify(api, atLeastOnce()).isServerOnline("alpha","srv-a");
        verify(api, never()).powerServer(anyString(),any());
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
