// shared/ToolPlugin.java — included via //SOURCES in tool plugins (no JBang header)
// Base class that converts any tool into a proper kernel plugin.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedWriter;
import java.util.List;

/**
 * ToolPlugin — eliminates the boilerplate for tools that connect to the kernel.
 *
 * Each tool extends this class, overrides execute(), and calls start() from main().
 * The tool connects to the kernel, subscribes to its capability event, and publishes
 * tool.result in response. Errors are caught and published as {"status":"error","message":"..."}.
 *
 * Socket path default: ../kernel/kernel.sock
 * (tools/ is one level below MK5 root, unlike plugins/ which is two levels)
 */
abstract class ToolPlugin {

    private static final String SOCKET =
            System.getProperty("mk5.socket", "../kernel/kernel.sock");

    private final String id;
    private final String capabilityEvent;

    protected ToolPlugin(String id, String capabilityEvent) {
        this.id             = id;
        this.capabilityEvent = capabilityEvent;
    }

    /**
     * Tool business logic.
     * Receives the parsed input JSON from the capability event payload.
     * Returns either a JsonNode (serialized to JSON) or a String (sent as-is).
     */
    protected abstract Object execute(JsonNode input) throws Exception;

    /** Connects to the kernel and processes incoming capability events. */
    final void start() throws Exception {
        var config = new Event.PluginConfig(id,
                List.of(capabilityEvent), List.of("tool.result"), "on-demand",
                null, null, null, null, null, null);
        Event.connectAndRun(SOCKET, config, (in, out) -> {
            String line;
            while ((line = in.readLine()) != null) {
                final String raw = line;
                Thread.ofVirtual().start(() -> handle(raw, out));
            }
        });
    }

    private void handle(String json, BufferedWriter out) {
        Event ev;
        try { ev = Event.MAPPER.readValue(json, Event.class); }
        catch (Exception e) { return; }
        if (!capabilityEvent.equals(ev.type())) return;

        try {
            JsonNode input = (ev.payload() != null && !ev.payload().isBlank())
                    ? Event.MAPPER.readTree(ev.payload())
                    : Event.MAPPER.createObjectNode();

            Object output = execute(input);
            String result = (output instanceof String s)
                    ? s
                    : Event.MAPPER.writeValueAsString(output);

            System.out.println("[" + id.toUpperCase() + "] " + result.substring(0, Math.min(80, result.length())));
            BasePlugin.publishSafe(Event.reply(ev, "tool.result", result, id), out);

        } catch (Exception e) {
            ObjectNode err = Event.MAPPER.createObjectNode();
            err.put("status",  "error");
            err.put("message", e.getMessage() != null ? e.getMessage() : "unknown");
            String msg;
            try { msg = Event.MAPPER.writeValueAsString(err); }
            catch (Exception ex) { msg = "{\"status\":\"error\",\"message\":\"serialization failed\"}"; }
            System.err.println("[" + id.toUpperCase() + "] TOOL_ERROR: " + e.getMessage());
            BasePlugin.publishSafe(Event.reply(ev, "tool.result", msg, id), out);
        }
    }
}
