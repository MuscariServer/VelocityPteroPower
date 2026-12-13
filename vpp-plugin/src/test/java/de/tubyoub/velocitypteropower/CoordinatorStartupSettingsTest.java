package de.tubyoub.velocitypteropower;

import de.tubyoub.velocitypteropower.manager.ConfigurationManager;
import de.tubyoub.velocitypteropower.service.PowerCoordinatorSettings;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CoordinatorStartupSettingsTest {
    @TempDir Path directory;

    private VelocityPteroPower plugin() {
        return new VelocityPteroPower(null, directory, null, mock(ComponentLogger.class), null);
    }

    private void write(String section) throws Exception {
        Files.writeString(directory.resolve("config.yml"), """
                fileversion: 17
                pterodactyl:
                  url: "https://panel.example/"
                  apiKey: "ptlc_abc"
                servers:
                  survival:
                    id: "abcd1234"
                """ + section);
    }

    // Isolate the startup assignment from unrelated panel and proxy initialization.
    private void capture(VelocityPteroPower plugin, PowerCoordinatorSettings settings) throws Exception {
        Field field = VelocityPteroPower.class.getDeclaredField("startupCoordinatorSettings");
        field.setAccessible(true);
        field.set(plugin, settings);
    }

    @Test void beforeStartupSettingsAreInvalid() {
        assertEquals(PowerCoordinatorSettings.Mode.INVALID, plugin().getStartupCoordinatorSettings().mode());
    }

    @Test void disabledSnapshotSurvivesInvalidConfigurationReload() throws Exception {
        var plugin = plugin();
        var manager = new ConfigurationManager(plugin);
        write("powerCoordinator:\n  enabled: false\n");
        manager.loadConfig();
        var snapshot = manager.getPowerCoordinatorSettings();
        assertEquals(PowerCoordinatorSettings.Mode.DISABLED, snapshot.mode());
        capture(plugin, snapshot);
        var registry = plugin.getAdmissionRegistry();
        var gate = plugin.getAdmissionGate();
        write("powerCoordinator: broken\n");
        manager.loadConfig();
        assertEquals(PowerCoordinatorSettings.Mode.INVALID, manager.getPowerCoordinatorSettings().mode());
        assertSame(snapshot, plugin.getStartupCoordinatorSettings());
        assertSame(registry, plugin.getAdmissionRegistry());
        assertSame(gate, plugin.getAdmissionGate());
    }

    @Test void invalidSnapshotDoesNotBecomeLegacyAfterConfigurationReload() throws Exception {
        var plugin = plugin();
        var manager = new ConfigurationManager(plugin);
        write("powerCoordinator: broken\n");
        manager.loadConfig();
        var snapshot = manager.getPowerCoordinatorSettings();
        assertEquals(PowerCoordinatorSettings.Mode.INVALID, snapshot.mode());
        capture(plugin, snapshot);
        write("powerCoordinator:\n  enabled: false\n");
        manager.loadConfig();
        assertEquals(PowerCoordinatorSettings.Mode.DISABLED, manager.getPowerCoordinatorSettings().mode());
        assertSame(snapshot, plugin.getStartupCoordinatorSettings());
    }
    @Test void automaticShutdownOwnerIsFixedByStartupSnapshot() throws Exception {
        var plugin = plugin();
        assertTrue(plugin.isAutomaticShutdownDelegated());
        capture(plugin, PowerCoordinatorSettings.disabled());
        assertFalse(plugin.isAutomaticShutdownDelegated());
        capture(plugin, PowerCoordinatorSettings.enabled("http://127.0.0.1:8766",
                "s".repeat(32), java.util.Map.of("survival", "12345678-1234-1234-1234-123456789abc")));
        assertTrue(plugin.isAutomaticShutdownDelegated());
        capture(plugin, PowerCoordinatorSettings.invalid());
        assertTrue(plugin.isAutomaticShutdownDelegated());
    }

}
