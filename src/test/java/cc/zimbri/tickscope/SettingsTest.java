/*
 * TickScope - a Prometheus exporter for Paper servers.
 * Copyright (C) 2026 Gabe Zimbric
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package cc.zimbri.tickscope;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class SettingsTest {
    private final Logger logger = Logger.getLogger("SettingsTest");
    @TempDir Path directory;

    @Test void rejectsMalformedAndMissingFilesInsteadOfApplyingDefaults() throws Exception {
        Path file = directory.resolve("config.yml");
        Files.writeString(file, "auth-token: secret\nport: 9200\n");
        var active = TickScope.readSettings(file.toFile(), logger);
        Files.writeString(file, "auth-token: [unterminated\n");
        assertThrows(InvalidConfigurationException.class,
                () -> TickScope.readSettings(file.toFile(), logger));
        assertEquals(List.of("secret"), active.tokens());
        assertEquals(9200, active.port());
        Files.delete(file);
        assertThrows(IOException.class, () -> TickScope.readSettings(file.toFile(), logger));
    }

    @Test void validatesPortBeforeNarrowingAndRejectsWrongTypes() {
        for (Object port : List.of(4294976397L, Long.MAX_VALUE, Long.MIN_VALUE, 0, -1, 65536, "9200", 9200.5)) {
            var config = new YamlConfiguration(); config.set("port", port);
            assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger), "port=" + port);
        }
        for (int port : List.of(1, 9101, 65535)) {
            var config = new YamlConfiguration(); config.set("port", port);
            assertEquals(port, TickScope.parseSettings(config, logger).port());
        }
    }

    @Test void suppliesDefaultsAndValidatesFilters() {
        var config = new YamlConfiguration();
        var defaults = TickScope.parseSettings(config, logger);
        assertEquals(9101, defaults.port());
        assertTrue(defaults.excludedWorlds().isEmpty());
        assertEquals(32, defaults.scanChunksPerTick());
        config.set("exclude-worlds", List.of("lobby"));
        config.set("entity-types.allowlist", List.of("zombie", "chicken"));
        var filtered = TickScope.parseSettings(config, logger);
        assertEquals(Set.of("lobby"), filtered.excludedWorlds());
        assertEquals(Set.of("zombie", "chicken"), filtered.allowedTypes());
        config.set("exclude-worlds", "lobby");
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("exclude-worlds", List.of(42));
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
    }

    @Test void normalisesAllowlistEntriesToRegistryKeys() {
        var config = new YamlConfiguration();
        // The forms operators copy from logs, commands and the Bukkit enum all mean the same entity.
        config.set("entity-types.allowlist", List.of("Zombie", "minecraft:chicken", " ITEM_FRAME ", "zombie"));
        assertEquals(Set.of("zombie", "chicken", "item_frame"),
                TickScope.parseSettings(config, logger).allowedTypes());
        for (String bad : List.of("zom bie", "minecraft:", "zombie!", "")) {
            config.set("entity-types.allowlist", List.of(bad));
            assertThrows(IllegalArgumentException.class,
                    () -> TickScope.parseSettings(config, logger), "allowlist entry " + bad);
        }
        // World names are exact and case-sensitive; they are not normalised.
        config.set("entity-types.allowlist", List.of());
        config.set("exclude-worlds", List.of("Lobby"));
        assertEquals(Set.of("Lobby"), TickScope.parseSettings(config, logger).excludedWorlds());
    }

    @Test void rejectsPathsTheEndpointCouldNeverServe() {
        var config = new YamlConfiguration();
        for (String bad : List.of("//metrics", "/met%20rics", "metrics", "/metrics/", "/m?x", "/m#f", "")) {
            config.set("path", bad);
            assertThrows(IllegalArgumentException.class,
                    () -> TickScope.parseSettings(config, logger), "path " + bad);
        }
        // A scraper percent-encodes a space, and the request path is compared decoded, so
        // these are reachable and stay allowed.
        for (String ok : List.of("/", "/metrics", "/my metrics", "/a//b", "/métriques")) {
            config.set("path", ok);
            assertEquals(ok, TickScope.parseSettings(config, logger).path());
        }
    }

    @Test void acceptsTheBracketedFormOfAnIpv6BindAddress() {
        var config = new YamlConfiguration();
        config.set("bind-address", "[::1]");
        assertEquals("::1", TickScope.parseSettings(config, logger).bind());
        config.set("bind-address", "::1");
        assertEquals("::1", TickScope.parseSettings(config, logger).bind());
        config.set("bind-address", "0.0.0.0");
        assertEquals("0.0.0.0", TickScope.parseSettings(config, logger).bind());
    }

    @Test void rejectsABlankTokenButAcceptsAnEmptyOne() {
        var config = new YamlConfiguration();
        config.set("auth-token", "   ");
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("auth-token", "");
        assertEquals(List.of(), TickScope.parseSettings(config, logger).tokens());
        config.set("auth-token", " s3cret ");
        assertEquals(List.of("s3cret"), TickScope.parseSettings(config, logger).tokens());
    }

    @Test void acceptsSeveralTokensForRotationAndBoundsTheirNumber() {
        var config = new YamlConfiguration();
        config.set("auth-token", "old");
        config.set("auth-tokens", List.of("new", "old", " spare "));
        var settings = TickScope.parseSettings(config, logger);
        assertEquals(List.of("old", "new", "spare"), settings.tokens(), "auth-token first, deduplicated, trimmed");
        // Tokens are swapped in place, so they never count as an endpoint change.
        config.set("auth-tokens", List.of("rotated"));
        assertTrue(settings.sameEndpoint(TickScope.parseSettings(config, logger)));

        config.set("auth-token", "");
        config.set("auth-tokens", List.of("only"));
        assertEquals(List.of("only"), TickScope.parseSettings(config, logger).tokens());
        config.set("auth-tokens", List.of("a", "b", "c", "d", "e", "f", "g", "h", "i"));
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("auth-tokens", "not-a-list");
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("auth-tokens", List.of(""));
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
    }

    @Test void boundsTheConnectionsServedPerAddress() {
        var config = new YamlConfiguration();
        assertEquals(2, TickScope.parseSettings(config, logger).maxConnectionsPerAddress());
        for (int bad : List.of(0, -1, 13)) {
            config.set("max-connections-per-address", bad);
            assertThrows(IllegalArgumentException.class,
                    () -> TickScope.parseSettings(config, logger), "cap " + bad);
        }
        config.set("max-connections-per-address", 4);
        var raised = TickScope.parseSettings(config, logger);
        assertEquals(4, raised.maxConnectionsPerAddress());
        // The listener is built from the cap, so changing it is an endpoint change.
        assertFalse(raised.sameEndpoint(TickScope.parseSettings(new YamlConfiguration(), logger)));
    }

    @Test void rejectsWrongValueTypesInsteadOfApplyingDefaults() {
        var config = new YamlConfiguration();
        // The javadoc's own motivating cases: a quoted boolean or number must not silently
        // become the default.
        config.set("per-world", "false");
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("per-world", false);
        config.set("entity-types.enabled", "true");
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
        config.set("entity-types.enabled", false);
        assertFalse(TickScope.parseSettings(config, logger).perWorld());
        assertFalse(TickScope.parseSettings(config, logger).byType());
        config.set("server-id", 42);
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(config, logger));
    }

    @Test void raisesTooFastIntervalsToTheMinimumInsteadOfRejectingThem() {
        var config = new YamlConfiguration();
        config.set("collection-interval-ticks", 5);
        config.set("entity-types.interval-ticks", 50);
        var settings = TickScope.parseSettings(config, logger);
        assertEquals(20, settings.interval());
        assertEquals(100, settings.scanInterval());
        config.set("collection-interval-ticks", 20);
        config.set("entity-types.interval-ticks", 100);
        assertEquals(20, TickScope.parseSettings(config, logger).interval());
        assertEquals(100, TickScope.parseSettings(config, logger).scanInterval());
    }

    /** A logger that keeps what it is told, for the settings that warn instead of refusing. */
    private static Logger capturing(List<String> warnings) {
        Logger capturing = Logger.getAnonymousLogger();
        capturing.setUseParentHandlers(false);
        capturing.addHandler(new Handler() {
            @Override public void publish(LogRecord record) { warnings.add(record.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        return capturing;
    }

    @Test void lowersAbsurdIntervalsToTheMaximumInsteadOfLettingCollectionStop() {
        var warnings = new ArrayList<String>();
        var config = new YamlConfiguration();
        config.set("collection-interval-ticks", Long.MAX_VALUE);
        config.set("entity-types.interval-ticks", 5_000_000);
        var settings = TickScope.parseSettings(config, capturing(warnings));
        assertEquals(72_000, settings.interval());
        assertEquals(1_728_000, settings.scanInterval());
        assertEquals(2, warnings.size(), warnings.toString());
    }

    @Test void pointsAtKeysItDoesNotReadInsteadOfIgnoringThemInSilence() {
        var warnings = new ArrayList<String>();
        var config = new YamlConfiguration();
        // A misspelling, a token indented under the wrong section, and a stray section.
        config.set("auth_token", "misspelt-secret");
        config.set("entity-types.enabled", true);
        config.set("entity-types.auth-token", "nested-secret");
        config.set("extras.one", 1);
        config.set("extras.two", 2);
        assertTrue(TickScope.parseSettings(config, capturing(warnings)).tokens().isEmpty());
        assertEquals(3, warnings.size(), "one per mistake, and one for a whole unknown section: " + warnings);
        assertTrue(warnings.stream().anyMatch(w -> w.contains("\"auth_token\"")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("\"entity-types.auth-token\"")));
        assertTrue(warnings.stream().noneMatch(w -> w.contains("secret")), "values are never repeated");

        warnings.clear();
        TickScope.parseSettings(new YamlConfiguration(), capturing(warnings));
        assertTrue(warnings.isEmpty(), "defaults are not a mistake");

        var scalar = new YamlConfiguration();
        scalar.set("entity-types", false);
        assertThrows(IllegalArgumentException.class, () -> TickScope.parseSettings(scalar, logger),
                "a scalar would read as every key under it being absent");
    }

    @Test void refusesATopLevelKeySetTwice() throws Exception {
        Path file = directory.resolve("config.yml");
        // The shipped file ends with an empty auth-token; YAML keeps the last one.
        Files.writeString(file, "auth-token: \"real-token\"\nport: 9200\nauth-token: \"\"\n");
        var refused = assertThrows(IllegalArgumentException.class,
                () -> TickScope.readSettings(file.toFile(), logger));
        assertTrue(refused.getMessage().startsWith("auth-token is set more than once"), refused.getMessage());
        assertFalse(refused.getMessage().contains("real-token"));

        // Comments, nested keys and a name reused inside a section are not repeats.
        Files.writeString(file, "# port: 1\nport: 9200\nentity-types:\n  enabled: false\n"
                + "  port: ignored\nper-world: true\n");
        assertEquals(9200, TickScope.readSettings(file.toFile(), logger).port());
    }

    @Test void rejectionMessagesNeverRepeatAToken() throws Exception {
        var config = new YamlConfiguration();
        config.set("auth-tokens", List.of(12345678));
        var unquoted = assertThrows(IllegalArgumentException.class,
                () -> TickScope.parseSettings(config, logger));
        assertFalse(unquoted.getMessage().contains("12345678"), unquoted.getMessage());

        Path file = directory.resolve("config.yml");
        Files.writeString(file, "port: 9200\nauth-token: \"s3cret-value\n");
        var yaml = assertThrows(InvalidConfigurationException.class,
                () -> TickScope.readSettings(file.toFile(), logger));
        assertTrue(yaml.getMessage().contains("s3cret-value"),
                "the parser quotes the line it stopped at, which is why the log line is filtered");
        String logged = TickScope.problem(yaml);
        assertFalse(logged.contains("s3cret-value"), logged);
        assertTrue(logged.startsWith("config.yml is not valid YAML:"), logged);
        assertTrue(logged.contains("line 2"), logged);

        assertEquals("port must be between 1 and 65535, but is 0",
                TickScope.problem(new IllegalArgumentException("port must be between 1 and 65535, but is 0")));
    }

    @Test void validatesChunkBudget() {
        var config = new YamlConfiguration();
        for (int bad : List.of(0, -1, 1001)) {
            config.set("entity-types.chunks-per-tick", bad);
            assertThrows(IllegalArgumentException.class,
                    () -> TickScope.parseSettings(config, logger));
        }
        config.set("entity-types.chunks-per-tick", 16);
        assertEquals(16, TickScope.parseSettings(config, logger).scanChunksPerTick());
    }
}
