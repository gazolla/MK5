///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedWriter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class WorkflowEngine {

    private static final String SOCKET    = Event.DEFAULT_SOCKET;
    private static final String PLUGIN_ID = "workflow-engine";

    // correlationId → missionId  (for routing results back to the right DAG)
    static final Map<String, String> corrToMission = new ConcurrentHashMap<>();
    // missionId → DagContext
    static final Map<String, DagContext> missions  = new ConcurrentHashMap<>();

    static final Pattern BINDING = Pattern.compile("\\{\\{(\\w+)\\.output\\.(\\w+)\\}\\}");

    // ── Domain types ──────────────────────────────────────────────────────────

    enum TaskState { PENDING, RUNNING, DONE, FAILED }

    record RetryPolicy(String retryTask, String passErrorAs, int maxAttempts) {}

    record DagTask(
        String id,
        String capability,
        String tool,
        JsonNode input,
        List<String> dependsOn,
        RetryPolicy onFailure
    ) {}

    static class DagContext {
        String missionId;
        Map<String, DagTask>   tasks         = new LinkedHashMap<>();
        Map<String, TaskState> states        = new ConcurrentHashMap<>();
        Map<String, JsonNode>  outputs       = new ConcurrentHashMap<>();
        Map<String, Integer>   attempts      = new ConcurrentHashMap<>();
        Map<String, String>    correlations  = new ConcurrentHashMap<>();
        Map<String, JsonNode>  inputOverrides = new ConcurrentHashMap<>();
        Event originEvent;
        long  startTime;
    }

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        System.out.println("[DAG-ENGINE] Starting WorkflowEngine...");
        BasePlugin.run("plugin.json", SOCKET, (json, out) -> dispatch(json, out));
    }

    // ── Dispatcher ────────────────────────────────────────────────────────────

    private static void dispatch(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            switch (ev.type()) {
                case "workflow.dag"   -> startDag(ev, out);
                case "tool.result"    -> handleResult(ev, out);
                case "agent.result"   -> handleResult(ev, out);
                case "kernel.error"   -> handleKernelError(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[DAG-ENGINE] Dispatch error: " + e.getMessage());
        }
    }

    // ── Start DAG ─────────────────────────────────────────────────────────────

    private static void startDag(Event ev, BufferedWriter out) {
        DagContext ctx = new DagContext();
        ctx.missionId   = ev.correlationId() != null ? ev.correlationId() : UUID.randomUUID().toString();
        ctx.originEvent = ev;
        ctx.startTime   = System.currentTimeMillis();

        try {
            JsonNode payload   = Event.MAPPER.readTree(ev.payload());
            JsonNode tasksNode = payload.get("tasks");
            if (tasksNode == null || !tasksNode.isArray())
                throw new IllegalArgumentException("'tasks' array is required");

            Set<String> toolNames = new HashSet<>();
            for (JsonNode t : tasksNode) {
                DagTask task = parseTask(t);
                // Reject DAGs with duplicate tool.validate tasks for the same tool_name —
                // two coders writing the same file in parallel produces a race condition.
                if ("tool.validate".equals(task.capability()) && task.input() != null) {
                    String name = task.input().path("tool_name").asText();
                    if (!name.isBlank() && !toolNames.add(name))
                        throw new IllegalArgumentException(
                            "Duplicate tool.validate for '" + name + "' — use depends_on to sequence tasks");
                }
                ctx.tasks.put(task.id(), task);
                ctx.states.put(task.id(), TaskState.PENDING);
                ctx.attempts.put(task.id(), 0);
            }

            missions.put(ctx.missionId, ctx);
            log(ctx.missionId, "DAG started — " + ctx.tasks.size() + " tasks");
            publishDagState(ctx, out);
            dispatchReady(ctx, out);

        } catch (Exception e) {
            log(ctx.missionId, "Parse error: " + e.getMessage());
            publishError(ev, "Invalid DAG payload: " + e.getMessage(), out);
        }
    }

    // ── Dispatch all tasks whose dependencies are satisfied ───────────────────

    static void dispatchReady(DagContext ctx, BufferedWriter out) {
        ctx.tasks.values().stream()
            .filter(t -> ctx.states.get(t.id()) == TaskState.PENDING)
            .filter(t -> t.dependsOn().stream().allMatch(dep ->
                ctx.states.getOrDefault(dep, TaskState.PENDING) == TaskState.DONE))
            .forEach(t -> dispatchTask(ctx, t, out));

        checkCompletion(ctx, out);
    }

    private static void dispatchTask(DagContext ctx, DagTask task, BufferedWriter out) {
        ctx.states.put(task.id(), TaskState.RUNNING);

        JsonNode input    = ctx.inputOverrides.getOrDefault(task.id(), task.input());
        JsonNode resolved = resolveBindings(input, ctx.outputs);

        String corrId = UUID.randomUUID().toString();
        ctx.correlations.put(corrId, task.id());
        corrToMission.put(corrId, ctx.missionId);

        try {
            String evType, payload, replyTo;
            if (task.capability() != null) {
                evType  = "capability." + task.capability();
                payload = resolved.toString();
                replyTo = "agent.result";
            } else if (task.tool() != null) {
                // Legacy tool-name routing: map to capability event via tools/<Name>.json
                evType  = resolveToolCapability(task.tool());
                payload = resolved.toString();
                replyTo = "tool.result";
            } else {
                throw new IllegalStateException("task " + task.id() + " has no capability or tool");
            }

            BasePlugin.publishSafe(
                Event.request(evType, payload, PLUGIN_ID, corrId, ctx.missionId, replyTo), out);
            log(ctx.missionId, "-> task[" + task.id() + "] dispatched as " + evType);
            publishDagState(ctx, out);

        } catch (Exception e) {
            failTask(ctx, task, "Dispatch error: " + e.getMessage(), out);
        }
    }

    // ── Handle incoming results ───────────────────────────────────────────────

    private static void handleResult(Event ev, BufferedWriter out) {
        String corrId = ev.correlationId();
        if (corrId == null) return;

        String missionId = corrToMission.remove(corrId);
        if (missionId == null) return;

        DagContext ctx = missions.get(missionId);
        if (ctx == null) return;

        String taskId = ctx.correlations.remove(corrId);
        if (taskId == null) return;

        DagTask  task   = ctx.tasks.get(taskId);
        JsonNode output = parseOutput(ev.payload());

        if (isError(ev.payload())) {
            handleTaskError(ctx, task, ev.payload(), out);
        } else {
            ctx.states.put(taskId, TaskState.DONE);
            ctx.outputs.put(taskId, output);
            log(ctx.missionId, "ok task[" + taskId + "]");
            publishDagState(ctx, out);
            dispatchReady(ctx, out);
        }
    }

    // ── Handle kernel.error (sub-task timeout or no subscribers) ─────────────

    private static void handleKernelError(Event ev, BufferedWriter out) {
        String corrId = ev.correlationId();
        if (corrId == null) return;

        String missionId = corrToMission.remove(corrId);
        if (missionId == null) return;

        DagContext ctx = missions.get(missionId);
        if (ctx == null) return;

        String taskId = ctx.correlations.remove(corrId);
        if (taskId == null) return;

        DagTask task = ctx.tasks.get(taskId);
        log(ctx.missionId, "kernel.error for task[" + taskId + "]: " + ev.payload());
        failTask(ctx, task, "kernel.error: " + ev.payload(), out);
    }

    // ── Error handling with retry routing ────────────────────────────────────

    private static void handleTaskError(DagContext ctx, DagTask task,
            String rawPayload, BufferedWriter out) {
        RetryPolicy policy = task.onFailure();

        if (policy != null && policy.retryTask() != null) {
            int attempts = ctx.attempts.merge(task.id(), 1, Integer::sum);
            int max      = policy.maxAttempts() > 0 ? policy.maxAttempts() : 1;

            if (attempts <= max) {
                String  retryId   = policy.retryTask();
                DagTask retryTask = ctx.tasks.get(retryId);

                if (retryTask != null && ctx.states.get(retryId) == TaskState.PENDING) {
                    if (policy.passErrorAs() != null) {
                        JsonNode base      = retryTask.input() != null
                            ? retryTask.input() : Event.MAPPER.createObjectNode();
                        ObjectNode patched = base.deepCopy();
                        patched.put(policy.passErrorAs(), rawPayload);
                        ctx.inputOverrides.put(retryId, patched);
                    }
                    ctx.states.put(task.id(), TaskState.FAILED);
                    log(ctx.missionId, "fail task[" + task.id() + "] -> retry via task[" + retryId + "] (" + attempts + "/" + max + ")");
                    publishDagState(ctx, out);
                    dispatchReady(ctx, out);
                    return;
                }
            }
        }

        failTask(ctx, task, rawPayload, out);
    }

    private static void failTask(DagContext ctx, DagTask task, String reason, BufferedWriter out) {
        ctx.states.put(task.id(), TaskState.FAILED);
        log(ctx.missionId, "fail task[" + task.id() + "]: " + reason.substring(0, Math.min(80, reason.length())));

        publishDagState(ctx, out);

        ObjectNode body = Event.MAPPER.createObjectNode();
        body.put("failedTask", task.id());
        body.put("reason", reason);
        BasePlugin.publishSafe(
            Event.reply(ctx.originEvent, "workflow.dag.error", body.toString(), PLUGIN_ID), out);
        missions.remove(ctx.missionId);
    }

    // ── Completion ────────────────────────────────────────────────────────────

    private static void checkCompletion(DagContext ctx, BufferedWriter out) {
        boolean anyActive = ctx.states.values().stream()
            .anyMatch(s -> s == TaskState.PENDING || s == TaskState.RUNNING);
        if (anyActive) return;

        boolean anyFailed = ctx.states.containsValue(TaskState.FAILED);
        if (anyFailed) return; // failTask already published the error event

        long elapsed = System.currentTimeMillis() - ctx.startTime;
        log(ctx.missionId, "DAG complete in " + elapsed + "ms");

        ObjectNode result = Event.MAPPER.createObjectNode();
        ctx.outputs.forEach(result::set);

        BasePlugin.publishSafe(
            Event.reply(ctx.originEvent, "workflow.dag.result", result.toString(), PLUGIN_ID), out);
        missions.remove(ctx.missionId);
    }

    private static void publishDagState(DagContext ctx, BufferedWriter out) {
        ObjectNode trace = Event.MAPPER.createObjectNode();
        trace.put("missionId", ctx.missionId);
        trace.put("startTime", ctx.startTime);
        
        com.fasterxml.jackson.databind.node.ArrayNode tasksNode = trace.putArray("tasks");
        for (DagTask task : ctx.tasks.values()) {
            ObjectNode t = tasksNode.addObject();
            t.put("id", task.id());
            t.put("capability", task.capability());
            t.put("tool", task.tool());
            com.fasterxml.jackson.databind.node.ArrayNode deps = t.putArray("dependsOn");
            task.dependsOn().forEach(deps::add);
            t.put("state", ctx.states.get(task.id()).name());
        }

        BasePlugin.publishSafe(
            Event.reply(ctx.originEvent, "workflow.dag.state", trace.toString(), PLUGIN_ID), out);
    }

    // ── Static helpers (package-visible for unit tests) ───────────────────────

    static DagTask parseTask(JsonNode t) {
        String id         = t.path("id").asText(null);
        if (id == null || id.isBlank()) id = "t" + t.hashCode();
        String capability = t.has("capability") ? t.get("capability").asText() : null;
        String tool       = t.has("tool")       ? t.get("tool").asText()       : null;
        JsonNode input    = t.has("input")      ? t.get("input")               : Event.MAPPER.createObjectNode();

        List<String> deps = new ArrayList<>();
        if (t.has("depends_on")) t.get("depends_on").forEach(n -> deps.add(n.asText()));

        RetryPolicy policy = null;
        if (t.has("on_failure")) {
            JsonNode of = t.get("on_failure");
            policy = new RetryPolicy(
                of.path("retry_task").isMissingNode()    ? null : of.get("retry_task").asText(),
                of.path("pass_error_as").isMissingNode() ? null : of.get("pass_error_as").asText(),
                of.path("max_attempts").asInt(1)
            );
        }

        return new DagTask(id, capability, tool, input, List.copyOf(deps), policy);
    }

    static JsonNode resolveBindings(JsonNode node, Map<String, JsonNode> outputs) {
        if (node == null) return Event.MAPPER.createObjectNode();
        String raw = node.toString();
        if (!raw.contains("{{")) return node;

        Matcher m  = BINDING.matcher(raw);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String   taskId      = m.group(1);
            String   field       = m.group(2);
            JsonNode taskOutput  = outputs.get(taskId);
            String   replacement = (taskOutput != null && taskOutput.has(field))
                ? taskOutput.get(field).asText() : m.group(0);
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        try {
            return Event.MAPPER.readTree(sb.toString());
        } catch (Exception e) {
            return node;
        }
    }

    static boolean isError(String payload) {
        if (payload == null) return false;
        if (payload.startsWith("TOOL_") || payload.startsWith("ERROR:")) return true;
        try {
            JsonNode n = Event.MAPPER.readTree(payload);
            return "error".equals(n.path("status").asText());
        } catch (Exception e) {
            return false;
        }
    }

    static JsonNode parseOutput(String payload) {
        if (payload == null) return Event.MAPPER.createObjectNode();
        try {
            return Event.MAPPER.readTree(payload);
        } catch (Exception e) {
            ObjectNode n = Event.MAPPER.createObjectNode();
            n.put("raw", payload);
            return n;
        }
    }

    private static void publishError(Event origin, String reason, BufferedWriter out) {
        BasePlugin.publishSafe(Event.reply(origin, "workflow.dag.error", reason, PLUGIN_ID), out);
    }

    /** Maps legacy tool class name to capability event type via tools/<Name>.json. */
    private static String resolveToolCapability(String toolName) {
        try {
            java.nio.file.Path json = java.nio.file.Path.of("../../tools/" + toolName + ".json");
            if (!java.nio.file.Files.exists(json)) return "tool.invoke";
            JsonNode j    = Event.MAPPER.readTree(json.toFile());
            JsonNode caps = j.path("capabilities");
            if (!caps.isArray() || caps.isEmpty()) return "tool.invoke";
            String name = caps.get(0).path("name").asText("");
            return name.isBlank() ? "tool.invoke" : "capability." + name;
        } catch (Exception e) {
            return "tool.invoke";
        }
    }

    private static void log(String id, String detail) {
        System.out.printf("[DAG] [%s] %s%n", id.substring(0, Math.min(8, id.length())), detail);
    }
}
