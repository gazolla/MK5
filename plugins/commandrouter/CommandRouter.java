///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import java.io.BufferedWriter;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * CommandRouter — translates slash commands into kernel events.
 *
 * Receives: command.request  {"command": "/tool", "args": "ToolName input"}
 * Publishes the appropriate target event, then forwards the result back
 * as command.result (keyed by sessionId) so Console and Telegram can display it.
 *
 * Supported commands:
 *   /tool <ToolName> [input]    — execute an existing tool via its capability event
 *   /workflow <name> [input]    — execute a workflow via workflow.execute
 *   /tool-creator <description> — create a new tool via Orchestrator+Coder
 *   /workflow-creator <desc>    — create a new workflow via Orchestrator+Coder
 *   /plugin-creator <desc>      — create a new MK5 plugin via Orchestrator+Coder
 *   /agent-creator <desc>       — create a new MK5 agent via Orchestrator+Coder
 */
public class CommandRouter {

    private static final String SOCKET    = Event.DEFAULT_SOCKET;
    private static final String PLUGIN_ID = "command-router";

    // correlationId → sessionId — used to route the result back to the right user
    private static final Map<String, String> pending = new ConcurrentHashMap<>();

    private static final Path TOOLS_DIR = Path.of("../../tools");

    /** Maps a tool name to its capability event by reading tools/<name>.json. */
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

    public static void main(String[] args) throws Exception {
        System.out.println("[COMMAND-ROUTER] Starting...");
        BasePlugin.run("plugin.json", SOCKET, (json, out) -> handleEvent(json, out));
    }

    private static void handleEvent(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            if ("command.request".equals(ev.type())) {
                route(ev, out);
            } else if ("kernel.error".equals(ev.type())) {
                handleKernelError(ev, out);
            } else {
                forwardResult(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[COMMAND-ROUTER] Error: " + e.getMessage());
        }
    }

    private static void handleKernelError(Event ev, BufferedWriter out) throws Exception {
        String corrId    = ev.correlationId();
        if (corrId == null) return;
        String sessionId = pending.remove(corrId);
        if (sessionId == null) return;

        String msg = ev.payload() != null ? ev.payload() : "Unknown kernel error";
        System.err.println("[COMMAND-ROUTER] Kernel error: " + msg);

        if (msg.contains("No subscribers")) {
            BasePlugin.publishSafe(Event.withSession("command.result",
                    "System not ready yet — the required agent is still starting. Please retry in a few seconds.",
                    PLUGIN_ID, sessionId), out);
        } else {
            BasePlugin.publishSafe(Event.withSession("command.result", "Error: " + msg, PLUGIN_ID, sessionId), out);
        }
    }

    // ── Routing ───────────────────────────────────────────────────────────────

    private static void route(Event ev, BufferedWriter out) throws Exception {
        JsonNode body    = Event.MAPPER.readTree(ev.payload());
        String command   = body.has("command") ? body.get("command").asText().toLowerCase() : "";
        String args      = body.has("args")    ? body.get("args").asText().trim()           : "";
        String sessionId = ev.sessionId();

        String corrId = UUID.randomUUID().toString();
        pending.put(corrId, sessionId);

        System.out.printf("[COMMAND-ROUTER] %s | args=%s%n",
                command, args.substring(0, Math.min(80, args.length())));

        switch (command) {

            case "/tool" -> {
                String[] parts   = args.split("\\s+", 2);
                String toolName  = parts[0];
                String toolInput = parts.length > 1 ? parts[1] : "";
                String eventType = resolveToolEvent(toolName);
                String payload   = resolveToolPayload(toolName, toolInput);
                BasePlugin.publishSafe(Event.request(eventType, payload, PLUGIN_ID, corrId, null, "tool.result"), out);
            }

            case "/workflow" -> {
                String[] parts   = args.split("\\s+", 2);
                String wfName    = parts[0];
                String wfInput   = parts.length > 1 ? parts[1] : "{}";
                String payload   = Event.MAPPER.writeValueAsString(
                        Map.of("name", wfName, "input", wfInput));
                BasePlugin.publishSafe(Event.request("workflow.execute", payload, PLUGIN_ID, corrId, null, "workflow.result"), out);
            }

            case "/tool-creator" -> {
                String task = Event.MAPPER.writeValueAsString(Map.of(
                        "task", "Create a tool: " + args,
                        "context", "Explicit /tool-creator command. Build the Java tool and its JSON metadata in tools/."));
                BasePlugin.publishSafe(Event.request("orchestration.request", task, PLUGIN_ID, corrId, null, "orchestration.result"), out);
            }

            case "/workflow-creator" -> {
                String task = Event.MAPPER.writeValueAsString(Map.of(
                        "task", "Create a workflow: " + args,
                        "context", "Explicit /workflow-creator command. Define the workflow steps and save the definition."));
                BasePlugin.publishSafe(Event.request("orchestration.request", task, PLUGIN_ID, corrId, null, "orchestration.result"), out);
            }

            case "/plugin-creator" -> {
                String task = Event.MAPPER.writeValueAsString(Map.of(
                        "task", "Create a MK5 plugin: " + args,
                        "context", "Explicit /plugin-creator command. A plugin is a JBang Java file that connects to the kernel via UDS, "
                                 + "has plugin.json with subscribes/publishes, and lives in plugins/<name>/."));
                BasePlugin.publishSafe(Event.request("orchestration.request", task, PLUGIN_ID, corrId, null, "orchestration.result"), out);
            }

            case "/agent-creator" -> {
                String task = Event.MAPPER.writeValueAsString(Map.of(
                        "task", "Create a MK5 agent: " + args,
                        "context", "Explicit /agent-creator command. An agent is defined by a skills/ directory containing "
                                 + "persona.md (identity), routing.md (behaviour), and plugin.json (lifecycle/model/subscriptions). "
                                 + "It runs via: jbang Agent.java skills/<name>"));
                BasePlugin.publishSafe(Event.request("orchestration.request", task, PLUGIN_ID, corrId, null, "orchestration.result"), out);
            }

            default -> {
                pending.remove(corrId);
                System.err.println("[COMMAND-ROUTER] Unknown command: " + command);
            }
        }
    }

    // ── Result forwarding ─────────────────────────────────────────────────────

    private static void forwardResult(Event ev, BufferedWriter out) throws Exception {
        String corrId = ev.correlationId();
        if (corrId == null) return;

        String sessionId = pending.remove(corrId);
        if (sessionId == null) return;

        System.out.println("[COMMAND-ROUTER] Result → session=" + sessionId);
        BasePlugin.publishSafe(Event.withSession("command.result", ev.payload(), PLUGIN_ID, sessionId), out);
    }

}
