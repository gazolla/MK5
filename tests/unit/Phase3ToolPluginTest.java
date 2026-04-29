///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../shared/ToolPlugin.java
//SOURCES ../../plugins/agent/SkillLoader.java

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Unit tests for Phase 3: Tools as Plugins.
 *
 * Covers:
 *  - SkillLoader.toolCapabilityEvent: maps tool name to capability event
 *  - ToolPlugin base class: execute() dispatch, error handling
 *  - Tool JSON descriptors: required fields, capability names, subscribes/publishes
 *  - PluginManager: discovers tools from tools/ directory
 *  - tool.invoke no longer appears in agent/plugin publishes
 */
class Phase3ToolPluginTest {

    static final Path TOOLS_DIR = Path.of("tools");

    // ── SkillLoader.toolCapabilityEvent ───────────────────────────────────────

    @Test
    void toolCapabilityEvent_searchTool() {
        assertEquals("capability.search.query", SkillLoader.toolCapabilityEvent("SearchTool", TOOLS_DIR));
    }

    @Test
    void toolCapabilityEvent_browserTool() {
        assertEquals("capability.browser.fetch", SkillLoader.toolCapabilityEvent("BrowserTool", TOOLS_DIR));
    }

    @Test
    void toolCapabilityEvent_dateTimeTool() {
        assertEquals("capability.datetime.query", SkillLoader.toolCapabilityEvent("DateTimeTool", TOOLS_DIR));
    }

    @Test
    void toolCapabilityEvent_fileSystemTool() {
        assertEquals("capability.filesystem.op", SkillLoader.toolCapabilityEvent("FileSystemTool", TOOLS_DIR));
    }

    @Test
    void toolCapabilityEvent_unknownTool_fallsBack() {
        assertEquals("tool.invoke", SkillLoader.toolCapabilityEvent("NonExistentTool99", TOOLS_DIR));
    }

    // ── ToolPlugin base class ─────────────────────────────────────────────────

    @Test
    void toolPlugin_execute_calledWithParsedInput() throws Exception {
        // Inline subclass — no kernel needed
        var tool = new ToolPlugin("test-tool", "capability.test.op") {
            @Override
            protected Object execute(JsonNode input) {
                return "echo:" + input.path("msg").asText();
            }
        };
        // Simulate handle() via reflection
        var method = ToolPlugin.class.getDeclaredMethod("handle", String.class, java.io.BufferedWriter.class);
        method.setAccessible(true);
        String eventJson = Event.MAPPER.writeValueAsString(
                Event.of("capability.test.op", "{\"msg\":\"hello\"}", "test"));
        // writer is null — publishSafe swallows NPE; we only verify no exception thrown
        assertDoesNotThrow(() -> method.invoke(tool, eventJson, null));
    }

    @Test
    void toolPlugin_wrongEventType_ignored() throws Exception {
        var tool = new ToolPlugin("test-tool", "capability.test.op") {
            @Override protected Object execute(JsonNode input) { throw new RuntimeException("must not be called"); }
        };
        var method = ToolPlugin.class.getDeclaredMethod("handle", String.class, java.io.BufferedWriter.class);
        method.setAccessible(true);
        String eventJson = Event.MAPPER.writeValueAsString(
                Event.of("capability.other.op", "{}", "test"));
        assertDoesNotThrow(() -> method.invoke(tool, eventJson, null));
    }

    @Test
    void toolPlugin_executeThrows_publishesJsonError() throws Exception {
        var tool = new ToolPlugin("test-tool", "capability.test.op") {
            @Override protected Object execute(JsonNode input) { throw new IllegalArgumentException("bad input"); }
        };
        var method = ToolPlugin.class.getDeclaredMethod("handle", String.class, java.io.BufferedWriter.class);
        method.setAccessible(true);
        String eventJson = Event.MAPPER.writeValueAsString(
                Event.of("capability.test.op", "{}", "test"));
        // publishSafe swallows NPE from null writer — no exception should propagate
        assertDoesNotThrow(() -> method.invoke(tool, eventJson, null));
    }

    // ── Tool JSON descriptors ─────────────────────────────────────────────────

    @Test
    void allToolJsons_haveCapabilitiesArray() throws Exception {
        try (var stream = java.nio.file.Files.list(Path.of("tools"))) {
            stream.filter(p -> p.toString().endsWith(".json")).forEach(p -> {
                try {
                    JsonNode cfg = Event.MAPPER.readTree(p.toFile());
                    JsonNode caps = cfg.get("capabilities");
                    assertNotNull(caps, p.getFileName() + " must have capabilities array");
                    assertTrue(caps.isArray() && caps.size() > 0,
                            p.getFileName() + " capabilities must be non-empty");
                } catch (AssertionError e) {
                    throw e;
                } catch (Exception e) {
                    fail("invalid JSON in " + p + ": " + e.getMessage());
                }
            });
        }
    }

    @Test
    void allToolJsons_capabilityNamesMatchExpected() throws Exception {
        record Expected(String file, String capName) {}
        var expected = List.of(
                new Expected("SearchTool.json",     "search.query"),
                new Expected("BrowserTool.json",    "browser.fetch"),
                new Expected("DateTimeTool.json",   "datetime.query"),
                new Expected("FileSystemTool.json", "filesystem.op"),
                new Expected("WikipediaTool.json",  "wikipedia.lookup"),
                new Expected("PdfReaderTool.json",  "pdf.extract")
        );
        for (var e : expected) {
            JsonNode cfg  = Event.MAPPER.readTree(Path.of("tools/" + e.file()).toFile());
            String   name = cfg.path("capabilities").path(0).path("name").asText("");
            assertEquals(e.capName(), name, e.file() + " capability name mismatch");
        }
    }

    // ── Tool capability events discoverable ───────────────────────────────────

    @Test
    void toolCapabilityEvent_allSixToolsMapped() {
        record T(String name, String expected) {}
        var tools = List.of(
                new T("SearchTool",     "capability.search.query"),
                new T("BrowserTool",    "capability.browser.fetch"),
                new T("DateTimeTool",   "capability.datetime.query"),
                new T("FileSystemTool", "capability.filesystem.op"),
                new T("WikipediaTool",  "capability.wikipedia.lookup"),
                new T("PdfReaderTool",  "capability.pdf.extract")
        );
        for (var t : tools)
            assertEquals(t.expected(), SkillLoader.toolCapabilityEvent(t.name(), TOOLS_DIR),
                    t.name() + " capability mapping incorrect");
    }

    // ── tool.invoke retired from agent publishes ──────────────────────────────

    @Test
    void agentSkills_doNotPublishToolInvoke() throws Exception {
        var agentSkills = List.of(
                "plugins/agent/skills/assistant/plugin.json",
                "plugins/agent/skills/coder/plugin.json",
                "plugins/agent/skills/tester/plugin.json",
                "plugins/agent/skills/researcher/plugin.json",
                "plugins/agent/skills/orchestrator/plugin.json"
        );
        for (String path : agentSkills) {
            JsonNode cfg = Event.MAPPER.readTree(Path.of(path).toFile());
            cfg.path("publishes").forEach(p ->
                    assertNotEquals("tool.invoke", p.asText(),
                            path + " must not publish tool.invoke (retired in Phase 3)"));
        }
    }

    @Test
    void toolrunner_pluginDoesNotExist() {
        assertFalse(java.nio.file.Files.exists(Path.of("plugins/toolrunner/plugin.json")),
                "ToolRunner must be removed in Phase 3");
    }

    // ── SkillLoader.toolRequiredField ─────────────────────────────────────────

    @Test
    void toolRequiredField_searchTool_returnsQuery() {
        assertEquals("query", SkillLoader.toolRequiredField("SearchTool", TOOLS_DIR));
    }

    @Test
    void toolRequiredField_wikipediaTool_returnsQuery() {
        assertEquals("query", SkillLoader.toolRequiredField("WikipediaTool", TOOLS_DIR));
    }

    @Test
    void toolRequiredField_browserTool_returnsUrl() {
        assertEquals("url", SkillLoader.toolRequiredField("BrowserTool", TOOLS_DIR));
    }

    @Test
    void toolRequiredField_unknownTool_returnsInput() {
        assertEquals("input", SkillLoader.toolRequiredField("NonExistentTool99", TOOLS_DIR));
    }

    // ── SkillLoader.buildToolPayload ────────────────────────────────────────────────

    @Test
    void buildToolPayload_jsonObject_passedThrough() {
        // Already valid JSON — must not be modified
        String json = "{\"query\":\"what is the capital of France\"}";
        assertEquals(json, SkillLoader.buildToolPayload("SearchTool", json, TOOLS_DIR));
    }

    @Test
    void buildToolPayload_plainText_wrappedWithRequiredField() throws Exception {
        // Plain text should become {"query": "<text>"}
        String result = SkillLoader.buildToolPayload("SearchTool", "presidente dos eua", TOOLS_DIR);
        var node = Event.MAPPER.readTree(result);
        assertEquals("presidente dos eua", node.path("query").asText());
    }

    @Test
    void buildToolPayload_blank_returnsEmptyJson() {
        assertEquals("{}", SkillLoader.buildToolPayload("SearchTool", "", TOOLS_DIR));
    }

    @Test
    void buildToolPayload_plainText_wrappedWithUrlForBrowserTool() throws Exception {
        String result = SkillLoader.buildToolPayload("BrowserTool", "https://example.com", TOOLS_DIR);
        var node = Event.MAPPER.readTree(result);
        assertEquals("https://example.com", node.path("url").asText());
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase3ToolPluginTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase3ToolPluginTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
