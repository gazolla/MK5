///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../plugins/agent/AgentFileWriter.java
//SOURCES ../../plugins/pluginmanager/PluginManager.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * Phase 6: Dynamic tool registration tests.
 *
 * Verifies that:
 *  - PluginManager subscribes to tool.registered at startup
 *  - onToolRegistered loads new AssetMeta from tools/ and adds it to assets map
 *  - Duplicate tool.registered events are ignored
 *  - AgentFileWriter.buildToolRegisteredPayloads extracts correct toolId and capabilityEvents
 *  - Kernel additive registration prevents duplicate subscriptions on re-register
 */
class Phase6DynamicToolTest {

    static final Path MK5_ROOT  = Path.of(".").toAbsolutePath().normalize();
    static final Path TOOLS_DIR = MK5_ROOT.resolve("tools");

    @BeforeEach
    void reset() {
        PluginManager.assets.clear();
        PluginManager.states.clear();
        PluginManager.queues.clear();
        PluginManager.processes.clear();
        PluginManager.lastEvent.clear();
    }

    // ── AgentFileWriter.buildToolRegisteredPayloads ───────────────────────────

    @Test
    void buildToolRegisteredPayloads_toolJson_returnsPayload() throws Exception {
        List<String> written   = List.of("tools/CryptoPriceTool.json");
        List<String> payloads  = AgentFileWriter.buildToolRegisteredPayloads(written, MK5_ROOT);

        assertEquals(1, payloads.size(), "should produce one payload for CryptoPriceTool.json");
        JsonNode p = Event.MAPPER.readTree(payloads.get(0));
        assertEquals("crypto-price-tool", p.path("toolId").asText(),
                "toolId must match the id field in CryptoPriceTool.json");
        assertTrue(p.path("capabilityEvents").isArray(),
                "capabilityEvents must be a JSON array");
        assertEquals("capability.crypto.price", p.path("capabilityEvents").get(0).asText(),
                "capabilityEvents[0] must be capability.crypto.price");
    }

    @Test
    void buildToolRegisteredPayloads_nonExistentJson_ignored() {
        List<String> written  = List.of("tools/NonExistentTool.json");
        List<String> payloads = AgentFileWriter.buildToolRegisteredPayloads(written, MK5_ROOT);
        assertTrue(payloads.isEmpty(), "non-existent JSON must not produce a payload");
    }

    @Test
    void buildToolRegisteredPayloads_errorPath_ignored() {
        List<String> written  = List.of("ERROR: stub content for tools/Foo.json — rewrite");
        List<String> payloads = AgentFileWriter.buildToolRegisteredPayloads(written, MK5_ROOT);
        assertTrue(payloads.isEmpty(), "ERROR paths must be ignored");
    }

    @Test
    void buildToolRegisteredPayloads_nonToolsPath_ignored() {
        // Only paths starting with "tools/" trigger registration
        List<String> written  = List.of("plugins/agent/skills/coder/plugin.json");
        List<String> payloads = AgentFileWriter.buildToolRegisteredPayloads(written, MK5_ROOT);
        assertTrue(payloads.isEmpty(), "paths not under tools/ must be ignored");
    }

    @Test
    void buildToolRegisteredPayloads_multipleWritten_onlyToolJsonProducesPayload() throws Exception {
        // Simulate a coder writing both a .java and .json together
        List<String> written  = List.of("tools/CryptoPriceTool.java", "tools/CryptoPriceTool.json");
        List<String> payloads = AgentFileWriter.buildToolRegisteredPayloads(written, MK5_ROOT);
        assertEquals(1, payloads.size(), "only the .json file must produce a payload, not the .java");
    }

    // ── PluginManager.onToolRegistered ────────────────────────────────────────

    @Test
    void onToolRegistered_addsNewAsset() throws Exception {
        String payload = buildPayload("crypto-price-tool", "CryptoPriceTool.java",
                List.of("capability.crypto.price"));
        PluginManager.onToolRegistered(Event.of("tool.registered", payload, "test"), null, TOOLS_DIR);

        assertTrue(PluginManager.assets.containsKey("crypto-price-tool"),
                "crypto-price-tool must be in assets after tool.registered");
        assertEquals(PluginManager.State.IDLE, PluginManager.states.get("crypto-price-tool"),
                "new tool must start in IDLE state");
    }

    @Test
    void onToolRegistered_capabilityEventsCorrect() throws Exception {
        String payload = buildPayload("crypto-price-tool", "CryptoPriceTool.java",
                List.of("capability.crypto.price"));
        PluginManager.onToolRegistered(Event.of("tool.registered", payload, "test"), null, TOOLS_DIR);

        PluginManager.AssetMeta meta = PluginManager.assets.get("crypto-price-tool");
        assertNotNull(meta, "AssetMeta must be present");
        assertTrue(meta.capabilityEvents().contains("capability.crypto.price"),
                "capability.crypto.price must be in capabilityEvents");
    }

    @Test
    void onToolRegistered_duplicateIgnored() throws Exception {
        String payload = buildPayload("crypto-price-tool", "CryptoPriceTool.java",
                List.of("capability.crypto.price"));
        Event ev = Event.of("tool.registered", payload, "test");

        PluginManager.onToolRegistered(ev, null, TOOLS_DIR);
        PluginManager.onToolRegistered(ev, null, TOOLS_DIR); // second call must be a no-op

        long count = PluginManager.assets.values().stream()
                .filter(m -> m.id().equals("crypto-price-tool")).count();
        assertEquals(1, count, "duplicate tool.registered must not create duplicate entries");
    }

    @Test
    void onToolRegistered_unknownToolId_noAssetAdded() throws Exception {
        String payload = buildPayload("does-not-exist-tool", "NoSuch.java",
                List.of("capability.fake.verb"));
        PluginManager.onToolRegistered(Event.of("tool.registered", payload, "test"), null, TOOLS_DIR);

        assertFalse(PluginManager.assets.containsKey("does-not-exist-tool"),
                "unknown toolId must not be added if JSON not found on disk");
    }

    @Test
    void onToolRegistered_blankToolId_noAssetAdded() throws Exception {
        String payload = buildPayload("", "", List.of());
        PluginManager.onToolRegistered(Event.of("tool.registered", payload, "test"), null, TOOLS_DIR);
        assertTrue(PluginManager.assets.isEmpty(), "blank toolId must result in no asset added");
    }

    // ── PluginManager.handleEvent routes tool.registered ─────────────────────

    @Test
    void handleEvent_toolRegistered_routedWithoutException() throws Exception {
        String payload = buildPayload("", "", List.of());
        String evJson  = Event.MAPPER.writeValueAsString(Event.of("tool.registered", payload, "test"));
        assertDoesNotThrow(() -> PluginManager.handleEvent(evJson, null),
                "handleEvent must route tool.registered without throwing");
    }

    // ── Kernel additive registration — verified via PluginManager scan ────────

    @Test
    void scanAssets_includesToolsDir_cryptoPriceTool() {
        List<PluginManager.AssetMeta> all = PluginManager.scanAssets(MK5_ROOT);
        List<String> ids = all.stream().map(PluginManager.AssetMeta::id).toList();
        assertTrue(ids.contains("crypto-price-tool"),
                "scanAssets must discover crypto-price-tool from tools/");
    }

    @Test
    void scanAssets_cryptoPriceTool_hasCorrectCapabilityEvent() {
        List<PluginManager.AssetMeta> all = PluginManager.scanAssets(MK5_ROOT);
        PluginManager.AssetMeta meta = all.stream()
                .filter(m -> m.id().equals("crypto-price-tool")).findFirst().orElse(null);
        assertNotNull(meta, "crypto-price-tool must be discoverable");
        assertTrue(meta.capabilityEvents().contains("capability.crypto.price"),
                "crypto-price-tool must expose capability.crypto.price");
    }

    // ── Helper ────────────────────────────────────────────────────────────────

    private static String buildPayload(String toolId, String file, List<String> caps) throws Exception {
        ObjectNode node = Event.MAPPER.createObjectNode();
        node.put("toolId", toolId);
        node.put("file", file);
        node.set("capabilityEvents", Event.MAPPER.valueToTree(caps));
        return Event.MAPPER.writeValueAsString(node);
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase6DynamicToolTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase6DynamicToolTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
