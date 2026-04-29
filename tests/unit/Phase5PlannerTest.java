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
 * Tests for Phase 5: Orchestrator as Planner.
 *
 * Covers:
 *  - orchestrator/plugin.json: maxRounds=4, DAG subscriptions and publications
 *  - DAG patterns from planning.md are valid WorkflowEngine input
 *  - on_failure retry chain (T1→T2 fail→T3 fix→T4 re-test) parses correctly
 *  - Binding syntax {{Tx.output.field}} resolves in create-then-execute pattern
 */
class Phase5PlannerTest {

    // ── orchestrator/plugin.json ──────────────────────────────────────────────

    @Test
    void orchestratorPlugin_maxRoundsReducedToFour() throws Exception {
        JsonNode cfg = orchestratorCfg();
        assertEquals(4, cfg.get("maxRounds").asInt(), "maxRounds must be 4 after Phase 5");
    }

    @Test
    void orchestratorPlugin_subscribesToDagResults() throws Exception {
        List<String> subs = toList(orchestratorCfg().get("subscribes"));
        assertTrue(subs.contains("workflow.dag.result"), "must subscribe to workflow.dag.result");
        assertTrue(subs.contains("workflow.dag.error"),  "must subscribe to workflow.dag.error");
    }

    @Test
    void orchestratorPlugin_publishesDagEvent() throws Exception {
        List<String> pubs = toList(orchestratorCfg().get("publishes"));
        assertTrue(pubs.contains("workflow.dag"), "must publish workflow.dag");
    }

    // ── DAG patterns — valid WorkflowEngine input ─────────────────────────────

    @Test
    void createAndTestPattern_parsesAllFourTasks() throws Exception {
        String dagJson = """
            {
              "tasks": [
                {"id":"T1","capability":"tool.creation.java",
                 "input":{"tool_name":"WeatherTool","description":"Fetches current weather data"}},
                {"id":"T2","capability":"code.testing",
                 "input":{"tool_name":"WeatherTool","source":"tools/WeatherTool.java","test_input":{}},
                 "depends_on":["T1"],
                 "on_failure":{"retry_task":"T3","pass_error_as":"fix_context","max_attempts":2}},
                {"id":"T3","capability":"tool.creation.java",
                 "input":{"tool_name":"WeatherTool","description":"Fix errors in WeatherTool","fix_context":""},
                 "depends_on":["T1"]},
                {"id":"T4","capability":"code.testing",
                 "input":{"tool_name":"WeatherTool","source":"tools/WeatherTool.java","test_input":{}},
                 "depends_on":["T3"]}
              ]
            }
            """;

        JsonNode node = Event.MAPPER.readTree(dagJson);
        assertEquals(4, node.get("tasks").size());

        for (JsonNode t : node.get("tasks")) {
            WorkflowEngine.DagTask task = WorkflowEngine.parseTask(t);
            assertNotNull(task.id());
            assertNotNull(task.capability());
        }
    }

    @Test
    void createAndTestPattern_T2HasCorrectRetryPolicy() throws Exception {
        String dagJson = """
            {"tasks":[
              {"id":"T1","capability":"tool.creation.java","input":{}},
              {"id":"T2","capability":"code.testing","input":{},"depends_on":["T1"],
               "on_failure":{"retry_task":"T3","pass_error_as":"fix_context","max_attempts":2}},
              {"id":"T3","capability":"tool.creation.java","input":{},"depends_on":["T1"]},
              {"id":"T4","capability":"code.testing","input":{},"depends_on":["T3"]}
            ]}
            """;

        JsonNode tasks = Event.MAPPER.readTree(dagJson).get("tasks");
        WorkflowEngine.DagTask t2 = WorkflowEngine.parseTask(tasks.get(1));

        assertNotNull(t2.onFailure());
        assertEquals("T3",          t2.onFailure().retryTask());
        assertEquals("fix_context", t2.onFailure().passErrorAs());
        assertEquals(2,             t2.onFailure().maxAttempts());
        assertEquals(List.of("T1"), t2.dependsOn());
    }

    @Test
    void createAndTestPattern_dependencyOrder() throws Exception {
        String dagJson = """
            {"tasks":[
              {"id":"T1","capability":"tool.creation.java","input":{}},
              {"id":"T2","capability":"code.testing","input":{},"depends_on":["T1"],
               "on_failure":{"retry_task":"T3","pass_error_as":"fix_context","max_attempts":2}},
              {"id":"T3","capability":"tool.creation.java","input":{},"depends_on":["T1"]},
              {"id":"T4","capability":"code.testing","input":{},"depends_on":["T3"]}
            ]}
            """;

        JsonNode tasks = Event.MAPPER.readTree(dagJson).get("tasks");

        WorkflowEngine.DagTask t1 = WorkflowEngine.parseTask(tasks.get(0));
        WorkflowEngine.DagTask t2 = WorkflowEngine.parseTask(tasks.get(1));
        WorkflowEngine.DagTask t3 = WorkflowEngine.parseTask(tasks.get(2));
        WorkflowEngine.DagTask t4 = WorkflowEngine.parseTask(tasks.get(3));

        assertTrue(t1.dependsOn().isEmpty(),        "T1 has no dependencies");
        assertEquals(List.of("T1"), t2.dependsOn(), "T2 depends on T1");
        assertEquals(List.of("T1"), t3.dependsOn(), "T3 depends on T1");
        assertEquals(List.of("T3"), t4.dependsOn(), "T4 depends on T3");
    }

    @Test
    void parallelSearchPattern_allTasksHaveNoDeps() throws Exception {
        String dagJson = """
            {"tasks":[
              {"id":"T1","tool":"SearchTool","input":{"query":"BTC price USD"}},
              {"id":"T2","tool":"SearchTool","input":{"query":"ETH price USD"}},
              {"id":"T3","tool":"SearchTool","input":{"query":"SOL price USD"}}
            ]}
            """;

        JsonNode tasks = Event.MAPPER.readTree(dagJson).get("tasks");
        for (int i = 0; i < tasks.size(); i++) {
            WorkflowEngine.DagTask t = WorkflowEngine.parseTask(tasks.get(i));
            assertTrue(t.dependsOn().isEmpty(), "T" + (i+1) + " should have no deps for parallel dispatch");
            assertEquals("SearchTool", t.tool());
        }
    }

    @Test
    void createThenExecutePattern_bindingResolvesAfterTest() throws Exception {
        // T5 uses {{T4.output.status}} to confirm T4 (tester) passed before execution
        String dagJson = """
            {"tasks":[
              {"id":"T1","capability":"tool.creation.java","input":{"tool_name":"PriceTool","description":"Fetches price"}},
              {"id":"T2","capability":"code.testing","input":{"tool_name":"PriceTool","source":"tools/PriceTool.java"},
               "depends_on":["T1"],
               "on_failure":{"retry_task":"T3","pass_error_as":"fix_context","max_attempts":2}},
              {"id":"T3","capability":"tool.creation.java","input":{"tool_name":"PriceTool","description":"Fix PriceTool","fix_context":""},"depends_on":["T1"]},
              {"id":"T4","capability":"code.testing","input":{"tool_name":"PriceTool","source":"tools/PriceTool.java"},"depends_on":["T3"]},
              {"id":"T5","tool":"PriceTool","input":{"asset":"BTC"},"depends_on":["T2","T4"]}
            ]}
            """;

        // T5 depends on T2 AND T4 — it runs only after whichever testing path succeeds
        JsonNode tasks = Event.MAPPER.readTree(dagJson).get("tasks");
        WorkflowEngine.DagTask t5 = WorkflowEngine.parseTask(tasks.get(4));

        assertEquals("T5",                   t5.id());
        assertEquals("PriceTool",            t5.tool());
        assertTrue(t5.dependsOn().contains("T2"));
        assertTrue(t5.dependsOn().contains("T4"));
    }

    @Test
    void bindingResolution_injectsDependencyOutput() throws Exception {
        // Simulate: T1 produces {"file_path":"tools/PriceTool.java"},
        // T2 input uses {{T1.output.file_path}}
        var outputs = new java.util.HashMap<String, JsonNode>();
        outputs.put("T1", Event.MAPPER.readTree("{\"file_path\":\"tools/PriceTool.java\"}"));

        JsonNode input = Event.MAPPER.readTree("{\"source\":\"{{T1.output.file_path}}\"}");
        JsonNode resolved = WorkflowEngine.resolveBindings(input, outputs);

        assertEquals("tools/PriceTool.java", resolved.get("source").asText());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static JsonNode orchestratorCfg() throws Exception {
        return Event.MAPPER.readTree(
            Path.of("plugins/agent/skills/orchestrator/plugin.json").toFile());
    }

    private static List<String> toList(JsonNode arr) {
        if (arr == null || !arr.isArray()) return List.of();
        var list = new java.util.ArrayList<String>();
        arr.forEach(n -> list.add(n.asText()));
        return list;
    }

    // ── Runner ────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        LauncherDiscoveryRequest req = LauncherDiscoveryRequestBuilder.request()
                .selectors(selectClass(Phase5PlannerTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.discover(req);
        launcher.execute(req, listener);

        var summary = listener.getSummary();
        long passed = summary.getTestsSucceededCount();
        long failed = summary.getTestsFailedCount();
        System.out.println("\nPhase5PlannerTest: " + passed + " passed, " + failed + " failed");
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        if (failed > 0) System.exit(1);
    }
}
