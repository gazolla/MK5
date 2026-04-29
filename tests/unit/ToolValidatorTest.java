///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../plugins/tool-validator/ToolValidator.java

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
 * Unit tests for Phase 6: ToolValidator choreography plugin.
 *
 * Covers:
 *  - isAgentError: detects error prefixes and JSON status=error
 *  - parseJson: valid JSON, plain string fallback
 *  - Job lifecycle: CREATING → TESTING → success/failure/retry transitions
 *  - Max-attempts guard
 *  - plugin.json subscriptions, publications, and capabilities
 *  - shared/contracts/tool.validate.json is valid and complete
 *  - Orchestrator planning.md uses tool.validate pattern (string check)
 */
class ToolValidatorTest {

    @BeforeEach
    void clearJobs() {
        ToolValidator.jobs.clear();
    }

    // ── isAgentError ──────────────────────────────────────────────────────────

    @Test
    void isAgentError_errorColonPrefix() {
        assertTrue(ToolValidator.isAgentError("ERROR: Coder failed to produce output"));
    }

    @Test
    void isAgentError_toolPrefix() {
        assertTrue(ToolValidator.isAgentError("TOOL_COMPILE_ERROR: missing semicolon"));
    }

    @Test
    void isAgentError_jsonStatusError() {
        assertTrue(ToolValidator.isAgentError("{\"status\":\"error\",\"errorType\":\"compile\"}"));
    }

    @Test
    void isAgentError_jsonStatusOk_isFalse() {
        assertFalse(ToolValidator.isAgentError("{\"status\":\"ok\"}"));
    }

    @Test
    void isAgentError_plainText_isFalse() {
        assertFalse(ToolValidator.isAgentError("Tool WeatherTool created. Files written: tools/WeatherTool.java"));
    }

    @Test
    void isAgentError_null_isFalse() {
        assertFalse(ToolValidator.isAgentError(null));
    }

    // ── parseJson ─────────────────────────────────────────────────────────────

    @Test
    void parseJson_validJson() {
        JsonNode n = ToolValidator.parseJson("{\"status\":\"ok\",\"tool\":\"WeatherTool\"}");
        assertEquals("ok",          n.get("status").asText());
        assertEquals("WeatherTool", n.get("tool").asText());
    }

    @Test
    void parseJson_plainString_wrappedInRaw() {
        JsonNode n = ToolValidator.parseJson("Tool created successfully.");
        assertEquals("Tool created successfully.", n.get("raw").asText());
    }

    @Test
    void parseJson_null_returnsEmptyObject() {
        JsonNode n = ToolValidator.parseJson(null);
        assertTrue(n.isObject());
        assertEquals(0, n.size());
    }

    // ── Job lifecycle — state transitions via jobs map ─────────────────────────

    @Test
    void startValidation_registersJobAndDispatchesCreate() throws Exception {
        String payload = "{\"tool_name\":\"PriceTool\",\"description\":\"Fetches asset price from an API\"}";
        Event ev = Event.request("capability.tool.validate", payload, "test", "corr-1", null, "agent.result");

        // startValidation publishes with null writer (publishSafe swallows NPE)
        // The job is registered under the new corrId before publish
        int before = ToolValidator.jobs.size();
        // We can't call private startValidation directly, but we can verify via dispatch
        // by injecting the event JSON into the plugin. Instead, test the observable effect:
        // after calling dispatch, one job should be in the map in CREATING phase.
        // Use reflection to access the private method since we test as white-box.
        var m = ToolValidator.class.getDeclaredMethod("startValidation", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, ev, null);

        assertEquals(before + 1, ToolValidator.jobs.size());
        ToolValidator.ValidationJob job = ToolValidator.jobs.values().iterator().next();
        assertEquals("PriceTool",                        job.toolName);
        assertEquals(ToolValidator.Phase.CREATING,        job.phase);
        assertEquals(1,                                   job.attempts);
    }

    @Test
    void handleAgentResult_creatingSuccess_transitionsToTesting() throws Exception {
        // Pre-populate a CREATING job
        ToolValidator.ValidationJob job = new ToolValidator.ValidationJob();
        job.toolName    = "PriceTool";
        job.description = "Fetches asset price";
        job.testInput   = Event.MAPPER.createObjectNode();
        job.jbangDeps   = List.of();
        job.phase       = ToolValidator.Phase.CREATING;
        job.attempts    = 1;
        job.origin      = Event.of("capability.tool.validate", "{}", "test");
        job.startTime   = System.currentTimeMillis();

        String corrId = java.util.UUID.randomUUID().toString();
        ToolValidator.jobs.put(corrId, job);

        // Simulate successful agent.result from Coder
        Event result = new Event(java.util.UUID.randomUUID().toString(), "agent.result",
            "[ANSWER] Tool PriceTool created. FILES WRITTEN: tools/PriceTool.java",
            java.time.LocalDateTime.now(), "coder", corrId, null, null, null);

        var m = ToolValidator.class.getDeclaredMethod("handleAgentResult", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, result, null);

        // Old CREATING job removed, new TESTING job added
        assertFalse(ToolValidator.jobs.containsKey(corrId), "CREATING job must be removed");
        ToolValidator.ValidationJob testingJob = ToolValidator.jobs.values().stream().findFirst().orElse(null);
        assertNotNull(testingJob, "TESTING job must be registered");
        assertEquals(ToolValidator.Phase.TESTING, testingJob.phase);
        assertEquals(1, testingJob.attempts, "attempt count stays at 1 after creation");
    }

    @Test
    void handleAgentResult_testingSuccess_publishesOkResult() throws Exception {
        ToolValidator.ValidationJob job = makeTestingJob("WeatherTool", 1);
        String corrId = java.util.UUID.randomUUID().toString();
        ToolValidator.jobs.put(corrId, job);

        Event result = agentResult(corrId, "{\"status\":\"ok\",\"tool\":\"WeatherTool\",\"output\":\"{}\"}");

        var m = ToolValidator.class.getDeclaredMethod("handleAgentResult", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, result, null);

        // Job must be removed — it reached terminal state
        assertFalse(ToolValidator.jobs.containsKey(corrId));
        assertTrue(ToolValidator.jobs.isEmpty(), "no further jobs after success");
    }

    @Test
    void handleAgentResult_testingFailure_retriesCreate() throws Exception {
        ToolValidator.ValidationJob job = makeTestingJob("WeatherTool", 1);
        String corrId = java.util.UUID.randomUUID().toString();
        ToolValidator.jobs.put(corrId, job);

        Event result = agentResult(corrId,
            "{\"status\":\"error\",\"errorType\":\"compile\",\"fix\":\"Add missing import\"}");

        var m = ToolValidator.class.getDeclaredMethod("handleAgentResult", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, result, null);

        // Must spawn a new CREATING job for the fix round
        assertFalse(ToolValidator.jobs.containsKey(corrId));
        ToolValidator.ValidationJob fixJob = ToolValidator.jobs.values().stream().findFirst().orElse(null);
        assertNotNull(fixJob, "fix CREATING job must be registered");
        assertEquals(ToolValidator.Phase.CREATING, fixJob.phase);
        assertEquals(2, fixJob.attempts, "attempt count must increment to 2");
    }

    @Test
    void handleAgentResult_testingFailureAtMaxAttempts_publishes_error() throws Exception {
        // attempts already at MAX_ATTEMPTS — next failure must terminate
        ToolValidator.ValidationJob job = makeTestingJob("WeatherTool", ToolValidator.MAX_ATTEMPTS);
        String corrId = java.util.UUID.randomUUID().toString();
        ToolValidator.jobs.put(corrId, job);

        Event result = agentResult(corrId,
            "{\"status\":\"error\",\"errorType\":\"runtime\",\"fix\":\"Check null pointer\"}");

        var m = ToolValidator.class.getDeclaredMethod("handleAgentResult", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, result, null);

        // No new job — max attempts exhausted
        assertFalse(ToolValidator.jobs.containsKey(corrId));
        assertTrue(ToolValidator.jobs.isEmpty(), "no retry job after max attempts");
    }

    @Test
    void handleAgentResult_unknownCorrId_ignored() throws Exception {
        Event result = agentResult("unknown-corr-id", "{\"status\":\"ok\"}");
        var m = ToolValidator.class.getDeclaredMethod("handleAgentResult", Event.class, java.io.BufferedWriter.class);
        m.setAccessible(true);
        m.invoke(null, result, null);
        assertTrue(ToolValidator.jobs.isEmpty()); // no crash, no state change
    }

    // ── plugin.json ───────────────────────────────────────────────────────────

    @Test
    void pluginJson_subscribesToValidateAndAgentResult() throws Exception {
        JsonNode cfg  = pluginCfg();
        List<String> subs = toList(cfg.get("subscribes"));
        assertTrue(subs.contains("capability.tool.validate"), "must subscribe to capability.tool.validate");
        assertTrue(subs.contains("agent.result"),             "must subscribe to agent.result");
    }

    @Test
    void pluginJson_publishesAgentResultAndCapabilities() throws Exception {
        JsonNode cfg  = pluginCfg();
        List<String> pubs = toList(cfg.get("publishes"));
        assertTrue(pubs.contains("agent.result"),                  "must publish agent.result");
        assertTrue(pubs.contains("capability.tool.creation.java"), "must publish capability.tool.creation.java");
        assertTrue(pubs.contains("capability.code.testing"),       "must publish capability.code.testing");
    }

    @Test
    void pluginJson_declaresToolValidateCapability() throws Exception {
        JsonNode caps = pluginCfg().get("capabilities");
        assertNotNull(caps, "capabilities array must be present");
        boolean found = false;
        for (JsonNode c : caps) {
            if ("tool.validate".equals(c.path("name").asText())) { found = true; break; }
        }
        assertTrue(found, "capabilities must include tool.validate");
    }

    // ── tool-validator/plugin.json — inline capability contract ──────────────

    @Test
    void toolValidateContract_existsAndIsValid() throws Exception {
        JsonNode plugin = Event.MAPPER.readTree(
            Path.of("plugins/tool-validator/plugin.json").toFile());
        JsonNode caps = plugin.get("capabilities");
        assertNotNull(caps, "tool-validator must declare capabilities");
        assertTrue(caps.isArray() && caps.size() > 0, "capabilities must be non-empty");
        JsonNode cap = caps.get(0);
        assertEquals("tool.validate", cap.path("name").asText());
        assertNotNull(cap.get("description"));
        assertNotNull(cap.get("input"));
        assertNotNull(cap.get("output"));
    }

    @Test
    void toolValidateContract_requiredFieldsPresent() throws Exception {
        JsonNode plugin = Event.MAPPER.readTree(
            Path.of("plugins/tool-validator/plugin.json").toFile());
        JsonNode required = plugin.path("capabilities").path(0).path("input").path("required");
        List<String> req = toList(required);
        assertTrue(req.contains("tool_name"),   "tool_name must be required");
        assertTrue(req.contains("description"), "description must be required");
    }

    // ── orchestrator/logic.md drives capability-based routing ────────────────

    @Test
    void orchestratorLogicMd_existsAndReferencesDependsOn() throws Exception {
        String content = java.nio.file.Files.readString(
            Path.of("plugins/agent/skills/orchestrator/logic.md"));
        assertTrue(content.contains("depends_on"),
            "logic.md must explain dependency chaining");
        assertTrue(content.contains("AVAILABLE CAPABILITIES"),
            "logic.md must reference AVAILABLE CAPABILITIES for capability discovery");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ToolValidator.ValidationJob makeTestingJob(String toolName, int attempts) {
        var job = new ToolValidator.ValidationJob();
        job.toolName    = toolName;
        job.description = "test job";
        job.testInput   = Event.MAPPER.createObjectNode();
        job.jbangDeps   = List.of();
        job.phase       = ToolValidator.Phase.TESTING;
        job.attempts    = attempts;
        job.origin      = Event.of("capability.tool.validate", "{}", "test");
        job.startTime   = System.currentTimeMillis();
        return job;
    }

    private Event agentResult(String corrId, String payload) {
        return new Event(java.util.UUID.randomUUID().toString(), "agent.result",
            payload, java.time.LocalDateTime.now(), "coder", corrId, null, null, null);
    }

    private JsonNode pluginCfg() throws Exception {
        return Event.MAPPER.readTree(Path.of("plugins/tool-validator/plugin.json").toFile());
    }

    private List<String> toList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        var list = new java.util.ArrayList<String>();
        arr.forEach(n -> list.add(n.asText()));
        return list;
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(ToolValidatorTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nToolValidatorTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
