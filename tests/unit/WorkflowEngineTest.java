///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.0
//DEPS org.junit.platform:junit-platform-launcher:1.10.0
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ../../plugins/workflow-engine/WorkflowEngine.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * Unit tests for Phase 4: WorkflowEngine DAG executor.
 *
 * Covers:
 *  - parseTask: capability, tool, depends_on, on_failure fields
 *  - resolveBindings: {{Tx.output.field}} substitution
 *  - isError: TOOL_ prefix, ERROR: prefix, JSON status=error
 *  - parseOutput: valid JSON, plain string fallback
 *  - dependency readiness logic (dispatchReady with stubbed BufferedWriter)
 *  - retry routing state transitions
 */
class WorkflowEngineTest {

    // ── parseTask ──────────────────────────────────────────────────────────────

    @Test
    void parseTask_capabilityField() throws Exception {
        JsonNode t = Event.MAPPER.readTree("""
            {"id":"T1","capability":"tool.creation.java","input":{"tool_name":"Foo"}}
            """);
        WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);

        assertEquals("T1",                 task.id());
        assertEquals("tool.creation.java", task.capability());
        assertNull(task.tool());
        assertTrue(task.dependsOn().isEmpty());
        assertNull(task.onFailure());
    }

    @Test
    void parseTask_toolField() throws Exception {
        JsonNode t = Event.MAPPER.readTree("""
            {"id":"T2","tool":"SearchTool","input":{"query":"BTC price"}}
            """);
        WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);

        assertEquals("T2",          task.id());
        assertNull(task.capability());
        assertEquals("SearchTool",  task.tool());
    }

    @Test
    void parseTask_dependsOn() throws Exception {
        JsonNode t = Event.MAPPER.readTree("""
            {"id":"T3","capability":"code.testing","depends_on":["T1","T2"],"input":{}}
            """);
        WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);

        assertEquals(List.of("T1", "T2"), task.dependsOn());
    }

    @Test
    void parseTask_onFailure_allFields() throws Exception {
        JsonNode t = Event.MAPPER.readTree("""
            {"id":"T4","capability":"web.search","input":{},
             "on_failure":{"retry_task":"T5","pass_error_as":"fix_context","max_attempts":3}}
            """);
        WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);

        assertNotNull(task.onFailure());
        assertEquals("T5",          task.onFailure().retryTask());
        assertEquals("fix_context", task.onFailure().passErrorAs());
        assertEquals(3,             task.onFailure().maxAttempts());
    }

    @Test
    void parseTask_missingIdGetsGenerated() throws Exception {
        JsonNode t = Event.MAPPER.readTree("""
            {"capability":"web.search","input":{}}
            """);
        WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);
        assertNotNull(task.id());
        assertFalse(task.id().isBlank());
    }

    // ── resolveBindings ───────────────────────────────────────────────────────

    @Test
    void resolveBindings_substitutesSingleField() throws Exception {
        Map<String, JsonNode> outputs = new HashMap<>();
        ObjectNode t1out = Event.MAPPER.createObjectNode();
        t1out.put("file_path", "tools/WeatherTool.java");
        outputs.put("T1", t1out);

        JsonNode input = Event.MAPPER.readTree("""
            {"source":"{{T1.output.file_path}}","test_input":{}}
            """);
        JsonNode resolved = WorkflowEngine.resolveBindings(input, outputs);

        assertEquals("tools/WeatherTool.java", resolved.get("source").asText());
    }

    @Test
    void resolveBindings_multipleBindingsInSameNode() throws Exception {
        Map<String, JsonNode> outputs = new HashMap<>();

        ObjectNode t1 = Event.MAPPER.createObjectNode();
        t1.put("name",  "WeatherTool");
        outputs.put("T1", t1);

        ObjectNode t2 = Event.MAPPER.createObjectNode();
        t2.put("status", "ok");
        outputs.put("T2", t2);

        JsonNode input = Event.MAPPER.readTree("""
            {"tool_name":"{{T1.output.name}}","prev_status":"{{T2.output.status}}"}
            """);
        JsonNode resolved = WorkflowEngine.resolveBindings(input, outputs);

        assertEquals("WeatherTool", resolved.get("tool_name").asText());
        assertEquals("ok",          resolved.get("prev_status").asText());
    }

    @Test
    void resolveBindings_missingOutputKeepsPlaceholder() throws Exception {
        Map<String, JsonNode> outputs = new HashMap<>();
        JsonNode input = Event.MAPPER.readTree("""
            {"source":"{{T99.output.file_path}}"}
            """);
        JsonNode resolved = WorkflowEngine.resolveBindings(input, outputs);
        assertEquals("{{T99.output.file_path}}", resolved.get("source").asText());
    }

    @Test
    void resolveBindings_noBindingsReturnsSameNode() throws Exception {
        JsonNode input = Event.MAPPER.readTree("{\"tool_name\":\"Foo\"}");
        JsonNode resolved = WorkflowEngine.resolveBindings(input, Map.of());
        assertSame(input, resolved);
    }

    // ── isError ───────────────────────────────────────────────────────────────

    @Test
    void isError_toolNotFoundPrefix() {
        assertTrue(WorkflowEngine.isError("TOOL_NOT_FOUND: WeatherTool"));
    }

    @Test
    void isError_toolCompileErrorPrefix() {
        assertTrue(WorkflowEngine.isError("TOOL_COMPILE_ERROR: missing semicolon"));
    }

    @Test
    void isError_errorColonPrefix() {
        assertTrue(WorkflowEngine.isError("ERROR: something went wrong"));
    }

    @Test
    void isError_jsonStatusError() throws Exception {
        assertTrue(WorkflowEngine.isError("{\"status\":\"error\",\"errorType\":\"runtime\"}"));
    }

    @Test
    void isError_jsonStatusOk_isFalse() {
        assertFalse(WorkflowEngine.isError("{\"status\":\"ok\",\"tool\":\"WeatherTool\"}"));
    }

    @Test
    void isError_plainSuccess_isFalse() {
        assertFalse(WorkflowEngine.isError("{\"result\":\"sunny\"}"));
    }

    @Test
    void isError_null_isFalse() {
        assertFalse(WorkflowEngine.isError(null));
    }

    // ── parseOutput ───────────────────────────────────────────────────────────

    @Test
    void parseOutput_validJson() throws Exception {
        JsonNode out = WorkflowEngine.parseOutput("{\"file_path\":\"tools/Foo.java\",\"status\":\"ok\"}");
        assertEquals("tools/Foo.java", out.get("file_path").asText());
        assertEquals("ok",             out.get("status").asText());
    }

    @Test
    void parseOutput_plainString_wrappedInRaw() {
        JsonNode out = WorkflowEngine.parseOutput("plain text result");
        assertEquals("plain text result", out.get("raw").asText());
    }

    @Test
    void parseOutput_null_returnsEmptyObject() {
        JsonNode out = WorkflowEngine.parseOutput(null);
        assertTrue(out.isObject());
        assertEquals(0, out.size());
    }

    // ── Dependency readiness ──────────────────────────────────────────────────

    @Test
    void dispatchReady_onlyDispatchesTasksWithSatisfiedDeps() throws Exception {
        WorkflowEngine.missions.clear();
        WorkflowEngine.corrToMission.clear();

        WorkflowEngine.DagContext ctx = new WorkflowEngine.DagContext();
        ctx.missionId   = "test-mission";
        ctx.originEvent = Event.of("workflow.dag", "{}", "test");
        ctx.startTime   = System.currentTimeMillis();

        // T1 has no deps, T2 depends on T1
        JsonNode t1 = Event.MAPPER.readTree("{\"id\":\"T1\",\"capability\":\"web.search\",\"input\":{}}");
        JsonNode t2 = Event.MAPPER.readTree("{\"id\":\"T2\",\"capability\":\"code.testing\",\"input\":{},\"depends_on\":[\"T1\"]}");

        WorkflowEngine.DagTask task1 = WorkflowEngine.parseTask(t1);
        WorkflowEngine.DagTask task2 = WorkflowEngine.parseTask(t2);

        ctx.tasks.put("T1", task1);
        ctx.tasks.put("T2", task2);
        ctx.states.put("T1", WorkflowEngine.TaskState.PENDING);
        ctx.states.put("T2", WorkflowEngine.TaskState.PENDING);
        ctx.attempts.put("T1", 0);
        ctx.attempts.put("T2", 0);

        WorkflowEngine.missions.put(ctx.missionId, ctx);

        // Use null writer — publishSafe swallows the NPE
        WorkflowEngine.dispatchReady(ctx, null);

        // T1 should be RUNNING, T2 still PENDING (dep not satisfied)
        assertEquals(WorkflowEngine.TaskState.RUNNING,  ctx.states.get("T1"));
        assertEquals(WorkflowEngine.TaskState.PENDING,  ctx.states.get("T2"));
    }

    @Test
    void dispatchReady_dispatchesT2AfterT1Done() throws Exception {
        WorkflowEngine.missions.clear();
        WorkflowEngine.corrToMission.clear();

        WorkflowEngine.DagContext ctx = new WorkflowEngine.DagContext();
        ctx.missionId   = "test-mission-2";
        ctx.originEvent = Event.of("workflow.dag", "{}", "test");
        ctx.startTime   = System.currentTimeMillis();

        JsonNode t1 = Event.MAPPER.readTree("{\"id\":\"T1\",\"capability\":\"web.search\",\"input\":{}}");
        JsonNode t2 = Event.MAPPER.readTree("{\"id\":\"T2\",\"capability\":\"code.testing\",\"input\":{},\"depends_on\":[\"T1\"]}");

        ctx.tasks.put("T1", WorkflowEngine.parseTask(t1));
        ctx.tasks.put("T2", WorkflowEngine.parseTask(t2));
        // T1 already DONE
        ctx.states.put("T1", WorkflowEngine.TaskState.DONE);
        ctx.states.put("T2", WorkflowEngine.TaskState.PENDING);
        ctx.attempts.put("T2", 0);
        ctx.outputs.put("T1", Event.MAPPER.readTree("{\"result\":\"sunny\"}"));

        WorkflowEngine.missions.put(ctx.missionId, ctx);
        WorkflowEngine.dispatchReady(ctx, null);

        // T2 should now be RUNNING since T1 is DONE
        assertEquals(WorkflowEngine.TaskState.RUNNING, ctx.states.get("T2"));
    }

    // ── plugin.json ───────────────────────────────────────────────────────────

    @Test
    void pluginJson_hasRequiredSubscriptions() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/workflow-engine/plugin.json").toFile());

        List<String> subs = toList(cfg.get("subscribes"));
        assertTrue(subs.contains("workflow.dag"),  "missing workflow.dag");
        assertTrue(subs.contains("tool.result"),   "missing tool.result");
        assertTrue(subs.contains("agent.result"),  "missing agent.result");
    }

    @Test
    void pluginJson_publishesDagResultAndError() throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(
                java.nio.file.Path.of("plugins/workflow-engine/plugin.json").toFile());

        List<String> pubs = toList(cfg.get("publishes"));
        assertTrue(pubs.contains("workflow.dag.result"), "missing workflow.dag.result");
        assertTrue(pubs.contains("workflow.dag.error"),  "missing workflow.dag.error");
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<String> toList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        var list = new java.util.ArrayList<String>();
        arr.forEach(n -> list.add(n.asText()));
        return list;
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(WorkflowEngineTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nWorkflowEngineTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
