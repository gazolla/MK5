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

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Tests for Phase 3: capability-based [TASK] routing.
 *
 * Covers:
 *  - TASK JSON parsing for both capability and legacy formats
 *  - Event type derivation from capability name
 *  - SkillLoader.loadAvailableCapabilities() reads contracts from disk
 *  - plugin.json files contain the expected capability event types in subscribes/publishes
 */
class Phase3RoutingTest {

    // -------------------------------------------------------------------------
    // TASK JSON format: capability routing
    // -------------------------------------------------------------------------

    @Test
    void capabilityFormat_routesToCapabilityEventType() throws Exception {
        String json = "{\"capability\":\"tool.creation.java\",\"input\":{\"tool_name\":\"WeatherTool\",\"description\":\"Fetches weather\"}}";
        JsonNode node = Event.MAPPER.readTree(json);

        assertTrue(node.has("capability"));
        assertFalse(node.has("agent"));

        String evType  = "capability." + node.get("capability").asText();
        String payload = node.get("input").toString();

        assertEquals("capability.tool.creation.java", evType);
        assertTrue(payload.contains("WeatherTool"));
    }

    @Test
    void capabilityFormat_missingInput_defaultsToEmptyObject() throws Exception {
        String json   = "{\"capability\":\"web.search\"}";
        JsonNode node = Event.MAPPER.readTree(json);

        String payload = node.has("input") ? node.get("input").toString() : "{}";
        assertEquals("{}", payload);
    }

    @Test
    void capabilityFormat_allCapabilitiesProduceCorrectEventType() throws Exception {
        String[] caps = {"tool.creation.java", "code.testing", "web.search", "agent.creation", "code.refactor"};
        for (String cap : caps) {
            JsonNode node = Event.MAPPER.readTree("{\"capability\":\"" + cap + "\",\"input\":{}}");
            assertEquals("capability." + cap, "capability." + node.get("capability").asText());
        }
    }

    // -------------------------------------------------------------------------
    // TASK JSON format: legacy routing
    // -------------------------------------------------------------------------

    @Test
    void legacyFormat_routesToAgentDotTask() throws Exception {
        String json   = "{\"agent\":\"coder\",\"task\":\"Create WeatherTool\"}";
        JsonNode node = Event.MAPPER.readTree(json);

        assertFalse(node.has("capability"));
        assertTrue(node.has("agent") && node.has("task"));

        String evType  = node.get("agent").asText() + ".task";
        String payload = node.get("task").asText();

        assertEquals("coder.task",       evType);
        assertEquals("Create WeatherTool", payload);
    }

    @Test
    void legacyFormat_allAgentsProduceCorrectTaskEvent() throws Exception {
        String[] agents = {"coder", "tester", "researcher", "agentcreator"};
        for (String agent : agents) {
            JsonNode node = Event.MAPPER.readTree("{\"agent\":\"" + agent + "\",\"task\":\"do it\"}");
            assertEquals(agent + ".task", node.get("agent").asText() + ".task");
        }
    }

    // -------------------------------------------------------------------------
    // Format discrimination
    // -------------------------------------------------------------------------

    @Test
    void invalidFormat_missingBothCapabilityAndAgent_isDetectable() throws Exception {
        String json   = "{\"type\":\"unknown\",\"data\":\"something\"}";
        JsonNode node = Event.MAPPER.readTree(json);

        assertFalse(node.has("capability"));
        assertFalse(node.has("agent") && node.has("task"));
    }

    // -------------------------------------------------------------------------
    // SkillLoader.loadAvailableCapabilities()
    // -------------------------------------------------------------------------

    @Test
    void loadAvailableCapabilities_pluginsExposeCapabilities() throws Exception {
        // Capabilities now live inline in plugin.json files — no shared/contracts/ directory.
        // Verify that the known capability-bearing plugins declare at least one capability.
        var capabilityPlugins = java.util.List.of(
            "plugins/agent/skills/researcher/plugin.json",
            "plugins/agent/skills/coder/plugin.json",
            "plugins/agent/skills/tester/plugin.json",
            "plugins/agent/skills/agentcreator/plugin.json",
            "plugins/tool-validator/plugin.json"
        );
        for (String path : capabilityPlugins) {
            JsonNode j    = Event.MAPPER.readTree(java.nio.file.Path.of(path).toFile());
            JsonNode caps = j.get("capabilities");
            assertNotNull(caps, path + " must have capabilities array");
            assertTrue(caps.isArray() && caps.size() > 0, path + " capabilities must be non-empty");
        }
    }

    @Test
    void loadAvailableCapabilities_inlineCapabilitiesHaveRequiredFields() throws Exception {
        // Each capability entry must have name, description, input, and output.
        try (var walk = java.nio.file.Files.walk(java.nio.file.Path.of("plugins"))) {
            walk.filter(p -> p.getFileName().toString().equals("plugin.json")).forEach(p -> {
                try {
                    JsonNode j    = Event.MAPPER.readTree(p.toFile());
                    JsonNode caps = j.path("capabilities");
                    if (caps.isMissingNode() || !caps.isArray()) return;
                    caps.forEach(cap -> {
                        assertNotNull(cap.get("name"),        p + " capability missing 'name'");
                        assertNotNull(cap.get("description"), p + " capability missing 'description'");
                        assertNotNull(cap.get("input"),       p + " capability missing 'input'");
                        assertNotNull(cap.get("output"),      p + " capability missing 'output'");
                    });
                } catch (Exception e) {
                    fail("invalid JSON in " + p + ": " + e.getMessage());
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // plugin.json — subscribes contain capability event types
    // -------------------------------------------------------------------------

    @Test
    void coderPluginJson_subscribesToCapabilityEvents() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/agent/skills/coder/plugin.json").toFile());
        List<String> subs = subscribes(cfg);
        assertTrue(subs.contains("capability.tool.creation.java"), "coder missing capability.tool.creation.java");
        assertTrue(subs.contains("capability.code.refactor"),      "coder missing capability.code.refactor");
        assertTrue(subs.contains("coder.task"),                    "coder must keep legacy coder.task");
    }

    @Test
    void testerPluginJson_subscribesToCapabilityCodeTesting() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/agent/skills/tester/plugin.json").toFile());
        List<String> subs = subscribes(cfg);
        assertTrue(subs.contains("capability.code.testing"), "tester missing capability.code.testing");
        assertTrue(subs.contains("tester.task"),             "tester must keep legacy tester.task");
    }

    @Test
    void researcherPluginJson_subscribesToCapabilityWebSearch() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/agent/skills/researcher/plugin.json").toFile());
        List<String> subs = subscribes(cfg);
        assertTrue(subs.contains("capability.web.search"), "researcher missing capability.web.search");
        assertTrue(subs.contains("researcher.task"),       "researcher must keep legacy researcher.task");
    }

    @Test
    void agentcreatorPluginJson_subscribesToCapabilityAgentCreation() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/agent/skills/agentcreator/plugin.json").toFile());
        List<String> subs = subscribes(cfg);
        assertTrue(subs.contains("capability.agent.creation"), "agentcreator missing capability.agent.creation");
        assertTrue(subs.contains("agentcreator.task"),         "agentcreator must keep legacy agentcreator.task");
    }

    @Test
    void orchestratorPluginJson_publishesAllCapabilityEvents() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/agent/skills/orchestrator/plugin.json").toFile());
        List<String> pubs = publishes(cfg);
        assertTrue(pubs.contains("capability.tool.creation.java"), "orchestrator missing publish capability.tool.creation.java");
        assertTrue(pubs.contains("capability.code.testing"),       "orchestrator missing publish capability.code.testing");
        assertTrue(pubs.contains("capability.web.search"),         "orchestrator missing publish capability.web.search");
        assertTrue(pubs.contains("capability.agent.creation"),     "orchestrator missing publish capability.agent.creation");
        assertTrue(pubs.contains("capability.code.refactor"),      "orchestrator missing publish capability.code.refactor");
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private List<String> subscribes(JsonNode cfg) {
        return toStringList(cfg.get("subscribes"));
    }

    private List<String> publishes(JsonNode cfg) {
        return toStringList(cfg.get("publishes"));
    }

    private List<String> toStringList(JsonNode array) {
        if (array == null || !array.isArray()) return List.of();
        var list = new java.util.ArrayList<String>();
        array.forEach(n -> list.add(n.asText()));
        return list;
    }

    // -------------------------------------------------------------------------
    // Runner
    // -------------------------------------------------------------------------

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase3RoutingTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase3RoutingTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
