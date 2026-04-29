///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS dev.langchain4j:langchain4j:0.36.2
//DEPS dev.langchain4j:langchain4j-open-ai:0.36.2
//DEPS org.slf4j:slf4j-nop:2.0.12
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;

import java.io.BufferedWriter;
import java.util.*;
import java.util.concurrent.*;

public class WorkflowRunner {

    private static final String SOCKET    = Event.DEFAULT_SOCKET;
    private static final String PLUGIN_ID = "workflow-runner";

    // Active workflows keyed by correlationId of the workflow.invoke
    private static final Map<String, WorkflowContext> active = new ConcurrentHashMap<>();

    // Parallel sub-steps keyed by sub-correlationId ("wfId:p:N")
    private static final Map<String, WorkflowContext> parallelPending = new ConcurrentHashMap<>();

    private static final java.nio.file.Path TOOLS_DIR = java.nio.file.Path.of("../../tools");

    private static ChatLanguageModel model;

    // ── States ───────────────────────────────────────────────────────────────

    enum State { LOADING, EXECUTING, AWAITING, CHECKING, RETRYING, DONE, FAILED }

    // ── Estruturas de dados ───────────────────────────────────────────────────

    record Step(
        String       id,
        String       type,           // tool | llm | parallel | branch
        String       tool,
        String       input,          // template com {vars} e {result}
        List<String> inputs,         // para type=parallel
        String       prompt,         // para type=llm
        String       condition,      // para type=branch  ex: "contains:http"
        String       onTrue,
        String       onFalse,
        int          retries,
        int          timeoutSeconds
    ) {}

    static class WorkflowContext {
        String              id;               // correlationId do workflow.invoke
        State               state = State.LOADING;
        List<Step>          steps;
        Map<String, Integer> stepIndex;       // id → index
        int                 currentStep = 0;
        String              lastResult  = "";
        Map<String, String> vars;
        int                 retryCount  = 0;
        boolean             branchTaken = false; // true after a branch jump — step is terminal
        // parallel
        Map<String, String> parallelResults;
        int                 parallelExpected = 0;
        // origem
        Event               originEvent;
        long                startTime;
    }

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        System.out.println("[WORKFLOW] Starting WorkflowRunner...");

        model = OpenAiChatModel.builder()
                .apiKey(System.getenv("NVIDIA_API_KEY"))
                .baseUrl("https://integrate.api.nvidia.com/v1")
                .modelName("meta/llama-3.1-8b-instruct")
                .temperature(0.0)
                .timeout(java.time.Duration.ofSeconds(60))
                .build();

        BasePlugin.run("plugin.json", SOCKET, (json, out) -> dispatch(json, out));
    }

    // ── Dispatcher principal ──────────────────────────────────────────────────

    private static void dispatch(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            switch (ev.type()) {
                case "workflow.invoke" -> startWorkflow(ev, out);
                case "tool.result"     -> handleToolResult(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[WORKFLOW] Dispatch error: " + e.getMessage());
        }
    }

    // ── LOADING: parse and initialize ────────────────────────────────────────

    private static void startWorkflow(Event ev, BufferedWriter out) {
        WorkflowContext ctx = new WorkflowContext();
        ctx.id          = ev.correlationId() != null ? ev.correlationId() : UUID.randomUUID().toString();
        ctx.originEvent = ev;
        ctx.startTime   = System.currentTimeMillis();

        try {
            JsonNode payload = Event.MAPPER.readTree(ev.payload());
            ctx.vars     = parseVars(payload);
            ctx.steps    = parseSteps(payload);
            ctx.stepIndex = buildStepIndex(ctx.steps);
            ctx.state    = State.EXECUTING;

            log(ctx.id, State.LOADING, "Workflow iniciado com " + ctx.steps.size() + " steps");
            active.put(ctx.id, ctx);
            executeCurrentStep(ctx, out);

        } catch (Exception e) {
            log(ctx.id, State.FAILED, "Payload inválido: " + e.getMessage());
            publishError(ev, "Invalid workflow payload: " + e.getMessage(), out);
        }
    }

    // ── EXECUTING: executa o step atual ──────────────────────────────────────

    private static void executeCurrentStep(WorkflowContext ctx, BufferedWriter out) {
        if (ctx.currentStep >= ctx.steps.size()) {
            transition(ctx, State.DONE, out);
            return;
        }

        Step step = ctx.steps.get(ctx.currentStep);
        log(ctx.id, State.EXECUTING, "Step [" + step.id() + "] type=" + step.type());

        try {
            switch (step.type()) {
                case "tool"     -> executeTool(ctx, step, out);
                case "llm"      -> executeLlm(ctx, step, out);
                case "parallel" -> executeParallel(ctx, step, out);
                case "branch"   -> executeBranch(ctx, step, out);
                default         -> fail(ctx, "Unknown step type: " + step.type(), out);
            }
        } catch (Exception e) {
            fail(ctx, e.getMessage(), out);
        }
    }

    // tool — async via capability event / tool.result
    private static void executeTool(WorkflowContext ctx, Step step, BufferedWriter out) {
        String input     = interpolate(step.input(), ctx);
        String eventType = resolveToolEvent(step.tool());
        String payload   = resolveToolPayload(step.tool(), input);

        ctx.state = State.AWAITING;
        BasePlugin.publishSafe(Event.request(eventType, payload, PLUGIN_ID,
                ctx.id, ctx.id, "tool.result"), out);

        log(ctx.id, State.AWAITING, step.tool() + " → " + eventType + " invoked, awaiting result...");
    }

    // llm — synchronous in virtual thread
    private static void executeLlm(WorkflowContext ctx, Step step, BufferedWriter out) {
        String prompt = interpolate(step.prompt(), ctx);
        log(ctx.id, State.EXECUTING, "LLM step: " + prompt.substring(0, Math.min(60, prompt.length())) + "...");

        String result = model.generate(UserMessage.from(prompt)).content().text();
        ctx.lastResult = result;
        ctx.vars.put("result", result);
        ctx.state = State.CHECKING;
        check(ctx, out);
    }

    // parallel — N capability events with sub-correlationIds
    private static void executeParallel(WorkflowContext ctx, Step step, BufferedWriter out) {
        List<String> inputs   = step.inputs().stream().map(i -> interpolate(i, ctx)).toList();
        String eventType      = resolveToolEvent(step.tool());

        ctx.parallelExpected = inputs.size();
        ctx.parallelResults  = new ConcurrentHashMap<>();
        ctx.state = State.AWAITING;

        for (int i = 0; i < inputs.size(); i++) {
            String subId  = ctx.id + ":p:" + i;
            String payload = resolveToolPayload(step.tool(), inputs.get(i));
            parallelPending.put(subId, ctx);
            BasePlugin.publishSafe(Event.request(eventType, payload, PLUGIN_ID,
                    subId, ctx.id, "tool.result"), out);
        }

        log(ctx.id, State.AWAITING, "Parallel: " + inputs.size() + "x " + step.tool() + " → " + eventType);
    }

    // branch — conditional jump by step id (synchronous)
    private static void executeBranch(WorkflowContext ctx, Step step, BufferedWriter out) {
        boolean cond = evaluate(step.condition(), ctx.lastResult);
        String nextId = cond ? step.onTrue() : step.onFalse();

        log(ctx.id, State.EXECUTING, "Branch [" + step.id() + "] condition=" + cond + " → " + nextId);

        if (nextId == null || !ctx.stepIndex.containsKey(nextId)) {
            fail(ctx, "Branch target not found: " + nextId, out);
            return;
        }

        ctx.currentStep = ctx.stepIndex.get(nextId);
        ctx.branchTaken = true; // after this step completes, the workflow is done
        executeCurrentStep(ctx, out);
    }

    // ── AWAITING: recebe tool.result ──────────────────────────────────────────

    private static void handleToolResult(Event ev, BufferedWriter out) {
        String corrId = ev.correlationId();
        if (corrId == null) return;

        // resultado de step paralelo
        if (corrId.contains(":p:")) {
            WorkflowContext ctx = parallelPending.remove(corrId);
            if (ctx == null) return;

            ctx.parallelResults.put(corrId, ev.payload());
            log(ctx.id, State.AWAITING, "Parallel result [" + corrId + "] recebido (" +
                    ctx.parallelResults.size() + "/" + ctx.parallelExpected + ")");

            if (ctx.parallelResults.size() == ctx.parallelExpected) {
                ctx.lastResult = joinParallel(ctx.parallelResults);
                ctx.vars.put("result", ctx.lastResult);
                ctx.state = State.CHECKING;
                check(ctx, out);
            }
            return;
        }

        // result for a simple (non-parallel) step
        WorkflowContext ctx = active.get(corrId);
        if (ctx == null || ctx.state != State.AWAITING) return;

        log(ctx.id, State.AWAITING, "tool.result received");
        ctx.lastResult = ev.payload();
        ctx.vars.put("result", ctx.lastResult);
        ctx.state = State.CHECKING;
        check(ctx, out);
    }

    // ── CHECKING: evaluate result, retry, or advance ─────────────────────────

    private static boolean isToolError(String payload) {
        if (payload == null) return false;
        try { return "error".equals(Event.MAPPER.readTree(payload).path("status").asText()); }
        catch (Exception e) { return false; }
    }

    private static void check(WorkflowContext ctx, BufferedWriter out) {
        Step step = ctx.steps.get(ctx.currentStep);
        boolean isError = isToolError(ctx.lastResult);

        if (isError) {
            if (ctx.retryCount < step.retries()) {
                ctx.retryCount++;
                ctx.state = State.RETRYING;
                log(ctx.id, State.RETRYING, "Retry " + ctx.retryCount + "/" + step.retries());
                executeCurrentStep(ctx, out);
            } else {
                fail(ctx, "Step [" + step.id() + "] failed: " + ctx.lastResult, out);
            }
            return;
        }

        ctx.retryCount = 0;

        // A branch target step is always terminal — no sequential continuation
        if (ctx.branchTaken) {
            transition(ctx, State.DONE, out);
            return;
        }

        ctx.currentStep++;

        if (ctx.currentStep >= ctx.steps.size()) {
            transition(ctx, State.DONE, out);
        } else {
            ctx.state = State.EXECUTING;
            executeCurrentStep(ctx, out);
        }
    }

    // ── Terminal transitions ──────────────────────────────────────────────────

    private static void transition(WorkflowContext ctx, State next, BufferedWriter out) {
        ctx.state = next;
        long elapsed = System.currentTimeMillis() - ctx.startTime;

        if (next == State.DONE) {
            log(ctx.id, State.DONE, "Completed in " + elapsed + "ms");
            BasePlugin.publishSafe(Event.reply(ctx.originEvent, "workflow.result", ctx.lastResult, PLUGIN_ID), out);
        }

        active.remove(ctx.id);
    }

    private static void fail(WorkflowContext ctx, String reason, BufferedWriter out) {
        ctx.state = State.FAILED;
        log(ctx.id, State.FAILED, reason);
        publishError(ctx.originEvent, reason, out);
        active.remove(ctx.id);
    }

    // ── Tool capability resolution ────────────────────────────────────────────

    /** Maps a tool name to its capability event by reading its JSON descriptor. */
    private static String resolveToolEvent(String toolName) {
        try {
            JsonNode j = Event.MAPPER.readTree(TOOLS_DIR.resolve(toolName + ".json").toFile());
            JsonNode caps = j.path("capabilities");
            if (!caps.isArray() || caps.isEmpty()) return "tool.invoke";
            String name = caps.get(0).path("name").asText("");
            return name.isBlank() ? "tool.invoke" : "capability." + name;
        } catch (Exception e) { return "tool.invoke"; }
    }

    /** Wraps plain-text input into proper JSON using the tool's first required field. */
    private static String resolveToolPayload(String toolName, String input) {
        String trimmed = input.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) return trimmed;
        try {
            JsonNode req = Event.MAPPER.readTree(TOOLS_DIR.resolve(toolName + ".json").toFile())
                    .path("capabilities").path(0).path("input").path("required");
            String field = (req.isArray() && req.size() > 0) ? req.get(0).asText("input") : "input";
            return Event.MAPPER.writeValueAsString(Event.MAPPER.createObjectNode().put(field, input));
        } catch (Exception e) {
            return "{\"input\":\"" + input.replace("\"", "\\\"") + "\"}";
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static boolean evaluate(String condition, String value) {
        if (condition == null || condition.isBlank()) return true;
        if (condition.startsWith("contains:"))  return value.contains(condition.substring(9));
        if (condition.startsWith("startsWith:")) return value.startsWith(condition.substring(11));
        if (condition.equals("empty"))          return value.isBlank();
        if (condition.equals("notEmpty"))       return !value.isBlank();
        return false;
    }

    private static String interpolate(String template, WorkflowContext ctx) {
        if (template == null) return "";
        String out = template.replace("{result}", ctx.lastResult);
        for (var e : ctx.vars.entrySet()) {
            out = out.replace("{" + e.getKey() + "}", e.getValue());
        }
        return out;
    }

    private static String joinParallel(Map<String, String> results) {
        return results.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .reduce("", (a, b) -> a.isBlank() ? b : a + "\n" + b);
    }

    private static Map<String, String> parseVars(JsonNode payload) {
        Map<String, String> vars = new HashMap<>();
        if (payload.has("vars")) {
            payload.get("vars").fields().forEachRemaining(e -> vars.put(e.getKey(), e.getValue().asText()));
        }
        return vars;
    }

    private static List<Step> parseSteps(JsonNode payload) {
        List<Step> steps = new ArrayList<>();
        for (JsonNode s : payload.get("steps")) {
            List<String> inputs = new ArrayList<>();
            if (s.has("inputs")) s.get("inputs").forEach(n -> inputs.add(n.asText()));

            steps.add(new Step(
                s.has("id")             ? s.get("id").asText()             : "s" + steps.size(),
                s.has("type")           ? s.get("type").asText()           : "tool",
                s.has("tool")           ? s.get("tool").asText()           : null,
                s.has("input")          ? s.get("input").asText()          : null,
                inputs,
                s.has("prompt")         ? s.get("prompt").asText()         : null,
                s.has("condition")      ? s.get("condition").asText()      : null,
                s.has("onTrue")         ? s.get("onTrue").asText()         : null,
                s.has("onFalse")        ? s.get("onFalse").asText()        : null,
                s.has("retries")        ? s.get("retries").asInt()         : 0,
                s.has("timeoutSeconds") ? s.get("timeoutSeconds").asInt()  : 30
            ));
        }
        return steps;
    }

    private static Map<String, Integer> buildStepIndex(List<Step> steps) {
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < steps.size(); i++) index.put(steps.get(i).id(), i);
        return index;
    }

    private static void publishError(Event origin, String reason, BufferedWriter out) {
        BasePlugin.publishSafe(Event.reply(origin, "workflow.error", reason, PLUGIN_ID), out);
    }

    private static void log(String id, State state, String detail) {
        System.out.printf("[WF] [%s] %-9s | %s%n", id.substring(0, Math.min(8, id.length())), state, detail);
    }
}
