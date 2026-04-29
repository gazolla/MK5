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
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.file.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Phase 5: Capability-native dispatch tests.
 *
 * Verifies that SkillLoader.resolveAction() correctly handles both the Phase 5
 * native capability format and the legacy tool-name format, and that skill files
 * use the new capability format in their [ACTION] examples.
 */
class Phase5CapabilityNativeTest {

    static final Path TOOLS_DIR   = Path.of("tools");
    static final Path SKILLS_DIR  = Path.of("plugins/agent/skills");

    // ── SkillLoader.resolveAction — native capability format ──────────────────

    @Test
    void resolveAction_nativeFormat_extractsEventAndPayload() throws Exception {
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("capability", "search.query");
        ObjectNode input = call.putObject("input");
        input.put("query", "bitcoin price");

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("capability.search.query", res.event());
        JsonNode parsed = Event.MAPPER.readTree(res.payload());
        assertEquals("bitcoin price", parsed.path("query").asText());
    }

    @Test
    void resolveAction_nativeFormat_nonObjectInput_returnsEmptyPayload() throws Exception {
        // input is a string, not an object — should fall back to "{}"
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("capability", "search.query");
        call.put("input", "plain text");    // string, not object

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("capability.search.query", res.event());
        assertEquals("{}", res.payload());
    }

    @Test
    void resolveAction_nativeFormat_missingInput_returnsEmptyPayload() throws Exception {
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("capability", "datetime.query");
        // no "input" field at all

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("capability.datetime.query", res.event());
        assertEquals("{}", res.payload());
    }

    // ── SkillLoader.resolveAction — legacy tool format ────────────────────────

    @Test
    void resolveAction_legacyFormat_resolvesCapabilityEventViaLookup() throws Exception {
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("tool",  "SearchTool");
        call.put("input", "bitcoin price");

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("capability.search.query", res.event());
        JsonNode parsed = Event.MAPPER.readTree(res.payload());
        assertEquals("bitcoin price", parsed.path("query").asText());
    }

    @Test
    void resolveAction_legacyFormat_alreadyJsonObject_passedThrough() throws Exception {
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("tool",  "SearchTool");
        call.put("input", "{\"query\":\"bitcoin\"}");   // already JSON

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("capability.search.query", res.event());
        JsonNode parsed = Event.MAPPER.readTree(res.payload());
        assertEquals("bitcoin", parsed.path("query").asText());
    }

    @Test
    void resolveAction_legacyFormat_unknownTool_fallsBackToToolInvoke() throws Exception {
        ObjectNode call = Event.MAPPER.createObjectNode();
        call.put("tool",  "NonExistentTool99");
        call.put("input", "some input");

        var res = SkillLoader.resolveAction(call, TOOLS_DIR);

        assertEquals("tool.invoke", res.event());
    }

    // ── SkillLoader.loadAvailableTools — capability annotation ────────────────

    @Test
    void loadAvailableTools_includesCapabilityAnnotation() {
        String tools = SkillLoader.loadAvailableTools(TOOLS_DIR);
        // Every ready tool must have [capability.X] annotation
        assertTrue(tools.contains("[capability.search.query]"),
                "loadAvailableTools must annotate SearchTool with [capability.search.query]");
        assertTrue(tools.contains("[capability.datetime.query]"),
                "loadAvailableTools must annotate DateTimeTool with [capability.datetime.query]");
        assertTrue(tools.contains("[capability.crypto.price]"),
                "loadAvailableTools must annotate CryptoPriceTool with [capability.crypto.price]");
    }

    // ── Skill files use the new capability format ─────────────────────────────

    @Test
    void assistantExecutionMd_usesCapabilityFormat() throws Exception {
        String content = Files.readString(
                SKILLS_DIR.resolve("assistant/execution.md"));
        assertTrue(content.contains("\"capability\":"),
                "assistant/execution.md must teach the capability format");
        assertFalse(content.contains("\"tool\": \"SearchTool\""),
                "assistant/execution.md must not use legacy tool class names in examples");
    }

    @Test
    void testerExecutionMd_usesCapabilityFormat() throws Exception {
        String content = Files.readString(
                SKILLS_DIR.resolve("tester/execution.md"));
        assertTrue(content.contains("\"capability\":"),
                "tester/execution.md must teach the capability format");
        assertFalse(content.contains("\"tool\": \"FileSystemTool\""),
                "tester/execution.md must not use legacy tool class names in examples");
    }

    @Test
    void researcherPlanningMd_usesCapabilityFormat() throws Exception {
        String content = Files.readString(
                SKILLS_DIR.resolve("researcher/planning.md"));
        assertTrue(content.contains("\"capability\":"),
                "researcher/planning.md must teach the capability format");
        assertFalse(content.contains("\"tool\": \"SearchTool\""),
                "researcher/planning.md must not use legacy tool class names in examples");
    }

    @Test
    void coderExecutionMd_usesCapabilityFormat() throws Exception {
        String content = Files.readString(
                SKILLS_DIR.resolve("coder/execution.md"));
        assertTrue(content.contains("\"capability\": \"filesystem.op\""),
                "coder/execution.md must use capability format for FileSystemTool reads");
        assertFalse(content.contains("\"tool\": \"FileSystemTool\""),
                "coder/execution.md must not use legacy FileSystemTool class name");
    }

    @Test
    void orchestratorRoutingMd_usesCapabilityFormat() throws Exception {
        String content = Files.readString(
                SKILLS_DIR.resolve("orchestrator/routing.md"));
        assertTrue(content.contains("\"capability\":"),
                "orchestrator/routing.md must teach the capability format for [ACTION]");
        assertFalse(content.contains("\"tool\": \"SearchTool\""),
                "orchestrator/routing.md must not use legacy tool class names in [ACTION] examples");
        assertFalse(content.contains("\"tool\": \"BrowserTool\""),
                "orchestrator/routing.md must not use legacy tool class names in [ACTION] examples");
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase5CapabilityNativeTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase5CapabilityNativeTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
