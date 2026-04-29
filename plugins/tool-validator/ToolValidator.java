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

/**
 * Choreography plugin — autonomous Coder→Tester pipeline.
 *
 * Receives capability.tool.validate, runs the create→test→fix→retest loop
 * up to MAX_ATTEMPTS times without involving the Orchestrator, then replies
 * with agent.result (status ok or error) so any caller gets a uniform result.
 */
public class ToolValidator {

    private static final String PLUGIN_ID    = "tool-validator";
    private static final String SOCKET       = Event.DEFAULT_SOCKET;
    static final         int    MAX_ATTEMPTS = 3;

    // correlationId of the outbound capability.* request → ValidationJob
    static final Map<String, ValidationJob> jobs = new ConcurrentHashMap<>();

    // ── Domain ────────────────────────────────────────────────────────────────

    enum Phase { CREATING, TESTING }

    static class ValidationJob {
        String      toolName;
        String      description;
        JsonNode    testInput;
        String      apiDocs;
        List<String> jbangDeps;
        Phase       phase    = Phase.CREATING;
        int         attempts = 0;
        Event       origin;
        long        startTime;
    }

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        System.out.println("[TOOL-VALIDATOR] Starting...");
        BasePlugin.run("plugin.json", SOCKET, (json, out) -> dispatch(json, out));
    }

    // ── Dispatcher ────────────────────────────────────────────────────────────

    private static void dispatch(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            switch (ev.type()) {
                case "capability.tool.validate" -> startValidation(ev, out);
                case "agent.result"             -> handleAgentResult(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[TOOL-VALIDATOR] Dispatch error: " + e.getMessage());
        }
    }

    // ── Start ─────────────────────────────────────────────────────────────────

    private static void startValidation(Event ev, BufferedWriter out) {
        try {
            JsonNode p = Event.MAPPER.readTree(ev.payload());

            ValidationJob job = new ValidationJob();
            job.toolName    = p.path("tool_name").asText();
            job.description = p.path("description").asText();
            job.testInput   = p.has("test_input") ? p.get("test_input") : Event.MAPPER.createObjectNode();
            job.apiDocs     = p.path("api_docs").isMissingNode() ? null : p.get("api_docs").asText();
            job.jbangDeps   = new ArrayList<>();
            if (p.has("jbang_deps")) p.get("jbang_deps").forEach(n -> job.jbangDeps.add(n.asText()));
            job.origin    = ev;
            job.startTime = System.currentTimeMillis();

            log(job.toolName, "validation started");
            dispatchCreate(job, null, out);

        } catch (Exception e) {
            log("?", "parse error: " + e.getMessage());
            publishResult(ev, "?", false,
                "Invalid tool.validate payload: " + e.getMessage(), 0, out);
        }
    }

    // ── Dispatch Coder ────────────────────────────────────────────────────────

    private static void dispatchCreate(ValidationJob job, String fixContext, BufferedWriter out) {
        job.phase = Phase.CREATING;
        job.attempts++;

        ObjectNode input = Event.MAPPER.createObjectNode();
        input.put("tool_name", job.toolName);
        input.put("description", fixContext != null
            ? "Fix errors in " + job.toolName + ". See fix_context for details."
            : job.description);
        if (fixContext  != null)   input.put("fix_context", fixContext);
        if (job.apiDocs != null)   input.put("api_docs",    job.apiDocs);
        if (!job.jbangDeps.isEmpty()) {
            var arr = input.putArray("jbang_deps");
            job.jbangDeps.forEach(arr::add);
        }

        String corrId = UUID.randomUUID().toString();
        jobs.put(corrId, job);

        log(job.toolName, "CREATING attempt=" + job.attempts
                + (fixContext != null ? " (fix)" : "") + " corr=" + corrId.substring(0, 8));
        BasePlugin.publishSafe(Event.request(
            "capability.tool.creation.java", input.toString(),
            PLUGIN_ID, corrId, null, "agent.result"), out);
    }

    // ── Dispatch Tester ───────────────────────────────────────────────────────

    private static void dispatchTest(ValidationJob job, BufferedWriter out) {
        job.phase = Phase.TESTING;

        ObjectNode input = Event.MAPPER.createObjectNode();
        input.put("tool_name", job.toolName);
        input.put("source",    "tools/" + job.toolName + ".java");
        input.set("test_input", job.testInput);

        String corrId = UUID.randomUUID().toString();
        jobs.put(corrId, job);

        log(job.toolName, "TESTING corr=" + corrId.substring(0, 8));
        BasePlugin.publishSafe(Event.request(
            "capability.code.testing", input.toString(),
            PLUGIN_ID, corrId, null, "agent.result"), out);
    }

    // ── Handle result ─────────────────────────────────────────────────────────

    private static void handleAgentResult(Event ev, BufferedWriter out) {
        String corrId = ev.correlationId();
        if (corrId == null) return;

        ValidationJob job = jobs.remove(corrId);
        if (job == null) return;  // not ours — discard

        switch (job.phase) {
            case CREATING -> {
                if (isAgentError(ev.payload())) {
                    log(job.toolName, "Coder failed — aborting");
                    publishResult(job.origin, job.toolName, false,
                        "Coder failed: " + ev.payload(), job.attempts, out);
                } else {
                    dispatchTest(job, out);
                }
            }
            case TESTING -> {
                JsonNode result = parseJson(ev.payload());
                if ("ok".equals(result.path("status").asText())) {
                    long elapsed = System.currentTimeMillis() - job.startTime;
                    log(job.toolName, "VALIDATED in " + elapsed + "ms (attempts=" + job.attempts + ")");
                    publishResult(job.origin, job.toolName, true, null, job.attempts, out);
                } else if (job.attempts < MAX_ATTEMPTS) {
                    String fix = result.path("fix").asText(ev.payload());
                    log(job.toolName, "test failed — retrying (" + job.attempts + "/" + MAX_ATTEMPTS + ")");
                    dispatchCreate(job, fix, out);
                } else {
                    log(job.toolName, "max attempts reached");
                    publishResult(job.origin, job.toolName, false,
                        "Tester failed after " + job.attempts + " attempts: " + ev.payload(),
                        job.attempts, out);
                }
            }
        }
    }

    // ── Publish result as agent.result ────────────────────────────────────────

    private static void publishResult(Event origin, String toolName, boolean ok,
            String reason, int attempts, BufferedWriter out) {
        ObjectNode body = Event.MAPPER.createObjectNode();
        body.put("status",    ok ? "ok" : "error");
        body.put("tool_name", toolName);
        body.put("attempts",  attempts);
        if (ok)     body.put("source", "tools/" + toolName + ".java");
        if (!ok)    body.put("reason", reason != null ? reason : "unknown");

        // Respond with agent.result so WorkflowEngine / Orchestrator handle it uniformly
        BasePlugin.publishSafe(Event.reply(origin, "agent.result", body.toString(), PLUGIN_ID), out);
    }

    // ── Static helpers (package-visible for unit tests) ───────────────────────

    static boolean isAgentError(String payload) {
        if (payload == null) return false;
        if (payload.startsWith("ERROR:") || payload.startsWith("TOOL_")) return true;
        try {
            return "error".equals(Event.MAPPER.readTree(payload).path("status").asText());
        } catch (Exception e) { return false; }
    }

    static JsonNode parseJson(String payload) {
        if (payload == null) return Event.MAPPER.createObjectNode();
        try { return Event.MAPPER.readTree(payload); }
        catch (Exception e) {
            ObjectNode n = Event.MAPPER.createObjectNode();
            n.put("raw", payload);
            return n;
        }
    }

    private static void log(String toolName, String detail) {
        System.out.printf("[TV] [%-20s] %s%n", toolName, detail);
    }
}
