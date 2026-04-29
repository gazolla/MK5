// SkillLoader.java — included via //SOURCES in Agent.java (no JBang header needed)
// Loads skill .md files and discovers available agents, tools, and capabilities at runtime.
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.0
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.0
//SOURCES ../../shared/Event.java

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

class SkillLoader {

    /**
     * Result of resolving an [ACTION] call to a capability event + JSON payload.
     * Returned by resolveAction() for both native capability format and legacy tool
     * format.
     */
    record ActionResolution(String event, String payload) {
    }

    /** Loads all .md files from skillsDir, sorted alphabetically. */
    static List<String> loadAllSkills(Path skillsDir) {
        List<String> skills = new ArrayList<>();
        try (var stream = Files.list(skillsDir)) {
            stream.filter(p -> p.toString().endsWith(".md")).sorted().forEach(p -> {
                try {
                    skills.add(Files.readString(p));
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
        return skills;
    }

    /** Loads a single skill file by name from skillsDir. */
    static String loadSkill(Path skillsDir, String name) {
        try {
            return Files.readString(skillsDir.resolve(name));
        } catch (Exception e) {
            return "Analyze the results and proceed.";
        }
    }

    /**
     * Lists all sibling agent skills (directories under skills/) with their
     * descriptions.
     */
    static String loadAvailableAgents(String selfId) {
        StringBuilder sb = new StringBuilder();
        try (var stream = Files.list(Path.of("skills"))) {
            stream.filter(Files::isDirectory).sorted().forEach(p -> {
                Path cfg = p.resolve("plugin.json");
                if (!Files.exists(cfg))
                    return;
                try {
                    JsonNode j = Event.MAPPER.readTree(Files.readString(cfg));
                    String id = j.path("id").asText(p.getFileName().toString());
                    String desc = j.path("description").asText("");
                    if (id.equals(selfId))
                        return;
                    sb.append("\n  - ").append(id);
                    if (!desc.isBlank())
                        sb.append(": ").append(desc);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception e) {
            return "None";
        }
        return sb.isEmpty() ? "None" : sb.toString();
    }

    /**
     * Lists all ready tools from ../../tools/*.json.
     * Tools use "id" (new schema) or "name" (legacy) as the invocation name.
     * Derives input description from the first capability's required fields.
     * Annotates each tool with its capability event so agents know what to put in
     * [ACTION].
     */
    static String loadAvailableTools() {
        return loadAvailableTools(Path.of("../../tools"));
    }

    static String loadAvailableTools(Path toolsDir) {
        StringBuilder sb = new StringBuilder();
        try (var stream = Files.list(toolsDir)) {
            stream.filter(p -> p.toString().endsWith(".json")).sorted().forEach(p -> {
                try {
                    JsonNode j = Event.MAPPER.readTree(Files.readString(p));

                    String status = j.path("status").asText("ready");
                    if ("pending".equals(status))
                        return;

                    String name = j.has("name") ? j.get("name").asText()
                            : j.path("id").asText(p.getFileName().toString());
                    String desc = j.path("description").asText("");

                    JsonNode cap = j.path("capabilities").path(0);
                    String capName = cap.isMissingNode() ? "" : cap.path("name").asText("");

                    String inputHint = j.path("inputDescription").asText("");
                    if (inputHint.isBlank() && !cap.isMissingNode()) {
                        JsonNode req = cap.path("input").path("required");
                        if (!req.isMissingNode())
                            inputHint = "required: " + req;
                    }

                    sb.append("\n  - ").append(name);
                    if (!capName.isBlank())
                        sb.append(" [capability.").append(capName).append("]");
                    sb.append(": ").append(desc);
                    if (!inputHint.isBlank())
                        sb.append(" | Input: ").append(inputHint);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception e) {
            return "None";
        }
        return sb.toString();
    }

    /**
     * Discovers all capabilities from every plugin.json across plugins and tools.
     * Sources:
     * - ../../plugins/ ** /plugin.json (agents and system plugins)
     * - ../../tools/*.json (tool plugins — legacy flat layout)
     * Each plugin.json that declares a "capabilities" array contributes entries.
     * Exposes description, required inputs, optional inputs, and output fields
     * so agents can reason about data dependencies when building DAGs.
     */
    static String loadAvailableCapabilities() {
        StringBuilder sb = new StringBuilder();
        collectCapabilities(Path.of("../../plugins"), sb);
        collectToolCapabilities(Path.of("../../tools"), sb);
        return sb.isEmpty() ? "None" : sb.toString();
    }

    private static void collectCapabilities(Path root, StringBuilder sb) {
        try (var walk = Files.walk(root)) {
            walk.filter(p -> p.getFileName().toString().equals("plugin.json"))
                    .sorted()
                    .forEach(p -> {
                        try {
                            JsonNode j = Event.MAPPER.readTree(Files.readString(p));
                            JsonNode caps = j.path("capabilities");
                            if (caps.isMissingNode() || !caps.isArray())
                                return;
                            caps.forEach(cap -> appendCapability(cap, sb));
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
    }

    private static void collectToolCapabilities(Path toolsDir, StringBuilder sb) {
        try (var stream = Files.list(toolsDir)) {
            stream.filter(p -> p.toString().endsWith(".json")).sorted().forEach(p -> {
                try {
                    JsonNode j = Event.MAPPER.readTree(Files.readString(p));
                    if (!"tool".equals(j.path("type").asText()))
                        return;
                    if ("pending".equals(j.path("status").asText()))
                        return;
                    JsonNode caps = j.path("capabilities");
                    if (caps.isMissingNode() || !caps.isArray())
                        return;
                    caps.forEach(cap -> appendCapability(cap, sb));
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static void appendCapability(JsonNode cap, StringBuilder sb) {
        String name = cap.path("name").asText("");
        if (name.isBlank())
            return;

        String desc = cap.path("description").asText("");
        JsonNode required = cap.path("input").path("required");
        JsonNode optional = cap.path("input").path("optional");
        JsonNode outputs = cap.path("output");

        // Derive event type from capability name: "web.search" →
        // "capability.web.search"
        sb.append("\n  ").append(name).append("  [event: capability.").append(name).append("]");
        if (!desc.isBlank())
            sb.append("\n    description: ").append(desc);
        sb.append("\n    required: ").append(required.isMissingNode() ? "[]" : required.toString());
        if (!optional.isMissingNode())
            sb.append("\n    optional: ").append(optional.toString());
        if (!outputs.isMissingNode()) {
            List<String> outFields = new ArrayList<>();
            outputs.forEach(o -> outFields.add(o.asText()));
            if (!outFields.isEmpty())
                sb.append("\n    outputs:  ").append(outFields);
        }
        sb.append("\n");
    }

    /**
     * Returns the first required input field name for a tool (e.g. "query" for
     * SearchTool).
     * Used to wrap plain-text LLM output into proper JSON before dispatching
     * capability events.
     * Falls back to "input" for unknown tools.
     */
    static String toolRequiredField(String toolName) {
        return toolRequiredField(toolName, Path.of("../../tools"));
    }

    static String toolRequiredField(String toolName, Path toolsDir) {
        try {
            Path json = toolsDir.resolve(toolName + ".json");
            if (!Files.exists(json))
                return "input";
            JsonNode req = Event.MAPPER.readTree(json.toFile())
                    .path("capabilities").path(0).path("input").path("required");
            return (req.isArray() && req.size() > 0) ? req.get(0).asText("input") : "input";
        } catch (Exception e) {
            return "input";
        }
    }

    /**
     * Maps a legacy tool class name (e.g. "WeatherTool") to its capability event
     * type.
     * Reads tools/<toolName>.json from toolsDir and extracts capabilities[0].name.
     * Falls back to "tool.invoke" for unknown tools (backward compat).
     */
    static String toolCapabilityEvent(String toolName) {
        return toolCapabilityEvent(toolName, Path.of("../../tools"));
    }

    static String toolCapabilityEvent(String toolName, Path toolsDir) {
        try {
            Path json = toolsDir.resolve(toolName + ".json");
            if (!Files.exists(json))
                return "tool.invoke";
            JsonNode j = Event.MAPPER.readTree(json.toFile());
            JsonNode caps = j.path("capabilities");
            if (!caps.isArray() || caps.isEmpty())
                return "tool.invoke";
            String name = caps.get(0).path("name").asText("");
            return name.isBlank() ? "tool.invoke" : "capability." + name;
        } catch (Exception e) {
            return "tool.invoke";
        }
    }

    /**
     * Wraps a plain-text tool input into proper JSON using the tool's first
     * required field.
     * If input is already valid JSON (object or array), returns it unchanged.
     * Falls back to {"input": "<text>"} for unknown tools.
     */
    static String buildToolPayload(String toolName, String input) {
        return buildToolPayload(toolName, input, Path.of("../../tools"));
    }

    static String buildToolPayload(String toolName, String input, Path toolsDir) {
        if (input.isBlank())
            return "{}";
        String trimmed = input.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("["))
            return trimmed;
        String field = toolRequiredField(toolName, toolsDir);
        try {
            return Event.MAPPER.writeValueAsString(
                    Event.MAPPER.createObjectNode().put(field, input));
        } catch (Exception e) {
            return "{\"" + field + "\":\"" + input.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
        }
    }

    /**
     * Resolves an [ACTION] call node to a capability event name and JSON payload.
     *
     * Accepts two formats:
     * Phase 5 native: {"capability": "search.query", "input": {"query": "text"}}
     * Legacy: {"tool": "SearchTool", "input": "text"}
     *
     * Legacy inputs are wrapped using the tool's first required field (see
     * buildToolPayload).
     * Unknown legacy tools fall back to event "tool.invoke".
     */
    static ActionResolution resolveAction(JsonNode call) {
        return resolveAction(call, Path.of("../../tools"));
    }

    static ActionResolution resolveAction(JsonNode call, Path toolsDir) {
        if (call.has("capability")) {
            String capName = call.get("capability").asText();
            JsonNode inNode = call.path("input");
            String payload = (inNode.isObject() || inNode.isArray()) ? toJson(inNode) : "{}";
            return new ActionResolution("capability." + capName, payload);
        }
        String toolName = call.path("tool").asText("unknown");
        String toolInput = call.path("input").asText("");
        return new ActionResolution(
                toolCapabilityEvent(toolName, toolsDir),
                buildToolPayload(toolName, toolInput, toolsDir));
    }

    private static String toJson(JsonNode node) {
        try {
            return Event.MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            return "{}";
        }
    }

    /**
     * Builds a one-level project tree from root, skipping hidden dirs and logs/.
     */
    static String buildProjectTree(Path root) {
        StringBuilder sb = new StringBuilder();
        try (var top = Files.list(root)) {
            top.sorted().forEach(entry -> {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || name.equals("logs"))
                    return;
                if (Files.isDirectory(entry)) {
                    sb.append("  ").append(name).append("/");
                    try (var sub = Files.list(entry)) {
                        String children = sub.sorted()
                                .map(p -> p.getFileName().toString())
                                .filter(n -> !n.startsWith("."))
                                .limit(20)
                                .collect(Collectors.joining(", "));
                        if (!children.isBlank())
                            sb.append(" [").append(children).append("]");
                    } catch (Exception ignored) {
                    }
                    sb.append("\n");
                } else {
                    sb.append("  ").append(name).append("\n");
                }
            });
        } catch (Exception e) {
            return "  (unavailable)";
        }
        return sb.toString().stripTrailing();
    }
}
