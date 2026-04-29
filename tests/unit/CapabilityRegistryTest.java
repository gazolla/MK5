///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../plugins/capability-registry/CapabilityRegistry.java

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.io.*;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

class CapabilityRegistryTest {

    // Skills dir relative to MK5/ (tests run from there)
    static final Path SKILLS_DIR = Path.of("plugins/agent/skills");

    @BeforeEach
    void clearIndex() {
        CapabilityRegistry.index.clear();
    }

    // -------------------------------------------------------------------------
    // loadFromDisk
    // -------------------------------------------------------------------------

    @Test
    void loadFromDisk_indexesAllDeclaredCapabilities() {
        CapabilityRegistry.loadFromDisk(SKILLS_DIR);

        // specialists declared in plugin.json files
        assertTrue(CapabilityRegistry.index.containsKey("tool.creation.java"), "missing tool.creation.java");
        assertTrue(CapabilityRegistry.index.containsKey("code.refactor"),      "missing code.refactor");
        assertTrue(CapabilityRegistry.index.containsKey("code.testing"),       "missing code.testing");
        assertTrue(CapabilityRegistry.index.containsKey("web.search"),         "missing web.search");
        assertTrue(CapabilityRegistry.index.containsKey("agent.creation"),     "missing agent.creation");
    }

    @Test
    void loadFromDisk_coderHasTwoCapabilities() {
        CapabilityRegistry.loadFromDisk(SKILLS_DIR);

        long coderCaps = CapabilityRegistry.index.values().stream()
                .flatMap(List::stream)
                .filter(r -> "coder".equals(r.agentId()))
                .count();
        assertEquals(2, coderCaps, "coder should have 2 capabilities");
    }

    @Test
    void loadFromDisk_agentIdAndVersionArePresent() {
        CapabilityRegistry.loadFromDisk(SKILLS_DIR);

        var refs = CapabilityRegistry.index.get("code.testing");
        assertNotNull(refs);
        assertEquals(1, refs.size());
        assertEquals("tester",  refs.get(0).agentId());
        assertEquals("2.0.0",   refs.get(0).version());
        assertNotNull(refs.get(0).description());
    }

    @Test
    void loadFromDisk_missingDirDoesNotThrow() {
        assertDoesNotThrow(() -> CapabilityRegistry.loadFromDisk(Path.of("nonexistent/path")));
    }

    // -------------------------------------------------------------------------
    // handleRegister
    // -------------------------------------------------------------------------

    @Test
    void handleRegister_addsCapabilityFromEvent() throws Exception {
        String payload = Event.MAPPER.writeValueAsString(new Event.PluginConfig(
                "test-agent",
                List.of("capability.tool.creation.java"),
                List.of("agent.result"),
                "persistent", null, null, null, null, null, null,
                "1.0.0", "specialist", 0.1, 4096,
                List.of(new Event.CapabilityConfig(
                        "tool.creation.java", "Test cap", "tool.creation.java", "artifact.source_code"))));

        Event ev = Event.of("plugin.register", payload, "test-agent");
        CapabilityRegistry.handleRegister(ev);

        var refs = CapabilityRegistry.index.get("tool.creation.java");
        assertNotNull(refs);
        assertEquals(1, refs.size());
        assertEquals("test-agent", refs.get(0).agentId());
    }

    @Test
    void handleRegister_replacesStaleEntryOnReRegister() throws Exception {
        // register once
        String payload = Event.MAPPER.writeValueAsString(new Event.PluginConfig(
                "agent-x", List.of(), List.of(), null, null, null, null, null, null, null,
                "1.0.0", "specialist", 0.1, 4096,
                List.of(new Event.CapabilityConfig("web.search", "desc", "web.search", "agent.result"))));
        Event ev = Event.of("plugin.register", payload, "agent-x");
        CapabilityRegistry.handleRegister(ev);
        assertEquals(1, CapabilityRegistry.index.get("web.search").size());

        // re-register same agent — should not duplicate
        CapabilityRegistry.handleRegister(ev);
        assertEquals(1, CapabilityRegistry.index.get("web.search").size());
    }

    @Test
    void handleRegister_ignoresPluginWithNoCapabilities() throws Exception {
        String payload = Event.MAPPER.writeValueAsString(
                new Event.PluginConfig("infra-plugin", List.of("tool.invoke"), List.of()));
        Event ev = Event.of("plugin.register", payload, "infra-plugin");
        CapabilityRegistry.handleRegister(ev);
        assertTrue(CapabilityRegistry.index.isEmpty());
    }

    // -------------------------------------------------------------------------
    // handleQuery
    // -------------------------------------------------------------------------

    @Test
    void handleQuery_returnsMatchingAgents() throws Exception {
        CapabilityRegistry.loadFromDisk(SKILLS_DIR);

        StringWriter sw = new StringWriter();
        BufferedWriter bw = new BufferedWriter(sw);
        String queryPayload = "{\"capability\":\"code.testing\"}";
        Event query = Event.request("capability.query", queryPayload,
                "test-caller", "corr-1", null, "capability.response");

        CapabilityRegistry.handleQuery(query, bw);
        bw.flush();

        // response is a JSON event line
        String line = sw.toString().strip();
        Event responseEvent = Event.MAPPER.readValue(line, Event.class);
        assertEquals("capability.response", responseEvent.type());
        assertEquals("corr-1", responseEvent.correlationId());

        JsonNode body = Event.MAPPER.readTree(responseEvent.payload());
        assertEquals("code.testing", body.get("capability").asText());
        assertEquals(1, body.get("agents").size());
        assertEquals("tester", body.get("agents").get(0).get("agentId").asText());
    }

    @Test
    void handleQuery_returnsEmptyListForUnknownCapability() throws Exception {
        String queryPayload = "{\"capability\":\"no.such.capability\"}";
        Event query = Event.request("capability.query", queryPayload,
                "test-caller", "corr-2", null, "capability.response");

        StringWriter sw = new StringWriter();
        CapabilityRegistry.handleQuery(query, new BufferedWriter(sw));

        JsonNode body = Event.MAPPER.readTree(
                Event.MAPPER.readValue(sw.toString().strip(), Event.class).payload());
        assertEquals(0, body.get("agents").size());
    }

    // -------------------------------------------------------------------------
    // Runner
    // -------------------------------------------------------------------------

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(CapabilityRegistryTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nCapabilityRegistryTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
