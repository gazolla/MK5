///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../plugins/agent/SkillLoader.java

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.file.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Phase 4: Coder skill update tests.
 *
 * Verifies that all tools in tools/ follow the ToolPlugin pattern,
 * and that all tool JSON descriptors satisfy the required Phase 4 schema.
 */
class Phase4CoderSkillTest {

    static final Path TOOLS_DIR = Path.of("tools");

    // ── All tool .java files must extend ToolPlugin ───────────────────────────

    @Test
    void allToolJavas_extendToolPlugin() throws Exception {
        try (Stream<Path> stream = Files.list(TOOLS_DIR)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String content = Files.readString(p);
                    assertTrue(content.contains("extends ToolPlugin"),
                            p.getFileName() + " must extend ToolPlugin");
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("Could not read " + p + ": " + e.getMessage());
                }
            });
        }
    }

    @Test
    void allToolJavas_doNotUseStdin() throws Exception {
        try (Stream<Path> stream = Files.list(TOOLS_DIR)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String content = Files.readString(p);
                    assertFalse(content.contains("System.in.readAllBytes()"),
                            p.getFileName() + " must not use System.in (stdin pattern retired in Phase 3)");
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("Could not read " + p + ": " + e.getMessage());
                }
            });
        }
    }

    @Test
    void allToolJavas_includeToolPluginSource() throws Exception {
        try (Stream<Path> stream = Files.list(TOOLS_DIR)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(p -> {
                try {
                    String content = Files.readString(p);
                    assertTrue(content.contains("//SOURCES ../shared/ToolPlugin.java"),
                            p.getFileName() + " must include //SOURCES ../shared/ToolPlugin.java");
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("Could not read " + p + ": " + e.getMessage());
                }
            });
        }
    }

    // ── All tool JSON files must satisfy Phase 4 schema ───────────────────────

    @Test
    void allToolJsons_haveRequiredSchema() throws Exception {
        try (Stream<Path> stream = Files.list(TOOLS_DIR)) {
            stream.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                try {
                    JsonNode cfg  = Event.MAPPER.readTree(p.toFile());
                    String   file = p.getFileName().toString();

                    assertFalse(cfg.path("id").asText("").isBlank(),
                            file + ": missing 'id' field");
                    assertEquals("tool", cfg.path("type").asText(""),
                            file + ": 'type' must be 'tool'");
                    assertEquals("on-demand", cfg.path("lifecycle").asText(""),
                            file + ": 'lifecycle' must be 'on-demand'");
                    assertEquals("ready", cfg.path("status").asText(""),
                            file + ": 'status' must be 'ready'");
                    assertTrue(cfg.path("capabilities").isArray() && cfg.path("capabilities").size() > 0,
                            file + ": 'capabilities' must be a non-empty array");
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("Could not read " + p + ": " + e.getMessage());
                }
            });
        }
    }

    @Test
    void allToolJsons_capabilityNameIsLowerDotNotation() throws Exception {
        try (Stream<Path> stream = Files.list(TOOLS_DIR)) {
            stream.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                try {
                    JsonNode cfg = Event.MAPPER.readTree(p.toFile());
                    String file  = p.getFileName().toString();
                    for (JsonNode cap : cfg.path("capabilities")) {
                        String name = cap.path("name").asText("");
                        assertFalse(name.isBlank(),
                                file + ": capability name must not be blank");
                        assertEquals(name.toLowerCase(), name,
                                file + ": capability name must be lowercase — got: " + name);
                        assertFalse(name.contains("-"),
                                file + ": capability name must use dots, not hyphens — got: " + name);
                        assertFalse(name.startsWith("capability."),
                                file + ": capability name must NOT include 'capability.' prefix — got: " + name);
                    }
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("Could not read " + p + ": " + e.getMessage());
                }
            });
        }
    }

    // ── CryptoPriceTool — verifies the fix for the tool generated with old pattern ──

    @Test
    void cryptoPriceTool_java_extendsToolPlugin() throws Exception {
        String content = Files.readString(TOOLS_DIR.resolve("CryptoPriceTool.java"));
        assertTrue(content.contains("extends ToolPlugin"),
                "CryptoPriceTool.java must extend ToolPlugin");
        assertFalse(content.contains("System.in.readAllBytes()"),
                "CryptoPriceTool.java must not use stdin");
        assertTrue(content.contains("//SOURCES ../shared/ToolPlugin.java"),
                "CryptoPriceTool.java must include ToolPlugin source");
    }

    @Test
    void cryptoPriceTool_json_hasCorrectSchema() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(TOOLS_DIR.resolve("CryptoPriceTool.json").toFile());
        assertEquals("crypto-price-tool", cfg.path("id").asText(),
                "CryptoPriceTool.json: wrong id");
        assertEquals("tool",      cfg.path("type").asText(),
                "CryptoPriceTool.json: wrong type");
        assertEquals("on-demand", cfg.path("lifecycle").asText(),
                "CryptoPriceTool.json: wrong lifecycle");
        assertEquals("ready",     cfg.path("status").asText(),
                "CryptoPriceTool.json: wrong status");
        assertTrue(cfg.path("capabilities").isArray() && cfg.path("capabilities").size() > 0,
                "CryptoPriceTool.json: missing capabilities");
        assertEquals("crypto.price", cfg.path("capabilities").path(0).path("name").asText(),
                "CryptoPriceTool.json: wrong capability name");
    }

    @Test
    void cryptoPriceTool_capabilityEvent_resolves() {
        assertEquals("capability.crypto.price",
                SkillLoader.toolCapabilityEvent("CryptoPriceTool", TOOLS_DIR),
                "SkillLoader must resolve CryptoPriceTool → capability.crypto.price (not tool.invoke)");
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase4CoderSkillTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase4CoderSkillTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
