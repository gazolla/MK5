// AgentFileWriter.java — included via //SOURCES in Agent.java (no JBang header needed)
// Parses [FILE path]content[/FILE] blocks from LLM responses and writes them to disk.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class AgentFileWriter {

    private static final Pattern FILE_PATTERN =
            Pattern.compile("\\[FILE ([^\\]]+)\\](.*?)\\[/FILE\\]", Pattern.DOTALL);

    /**
     * Finds all [FILE path]content[/FILE] blocks in text and writes them to the
     * filesystem (relative to the project root two levels above the CWD).
     *
     * @return list of written paths, or error strings starting with "ERROR:" on failure
     */
    static List<String> writeFileTags(String text, String pluginId) {
        List<String> written = new ArrayList<>();
        Set<String>  seen    = new HashSet<>();
        Path root = Path.of("../..").toAbsolutePath().normalize();
        Matcher m = FILE_PATTERN.matcher(text);

        while (m.find()) {
            String filePath = m.group(1).trim();
            String content  = m.group(2);

            // Strip one leading newline that separators typically add
            if (content.startsWith("\r\n")) content = content.substring(2);
            else if (content.startsWith("\n")) content = content.substring(1);

            // If content is a single long line with literal \n sequences, unescape them
            if (!content.contains("\n") && content.contains("\\n"))
                content = content.replace("\\n", "\n").replace("\\t", "\t");

            // Reject placeholder stubs — LLM wrote "..." instead of real code
            String trimmed = content.strip();
            if (trimmed.equals("...") || trimmed.isEmpty() || trimmed.length() < 20) {
                System.err.println("[AGENT:" + pluginId + "] Rejected stub for: " + filePath);
                written.add("ERROR: stub content for " + filePath + " — rewrite with COMPLETE code, no placeholders");
                continue;
            }

            // Auto-fix collapsed JBang directives — each directive must be on its own line
            if (filePath.endsWith(".java")) {
                content = content.stripLeading();
                content = content.replaceAll(
                    "(?<=[^\\n])(///|//(?:JAVA|DEPS|DESCRIPTION|SOURCES?|FILES?)\\b)", "\n$1");
                content = content.replaceAll("(?<=[^\\n])(import )", "\n$1");
                content = content.replaceAll("(?<=[^\\n])(public (?:class|interface|enum|record))", "\n\n$1");
                long lines = content.chars().filter(c -> c == '\n').count();
                System.out.println("[AGENT:" + pluginId + "] Java formatted: " + lines + " lines for " + filePath);
            }

            // Skip duplicate writes — keep the first valid version
            if (seen.contains(filePath)) {
                System.err.println("[AGENT:" + pluginId + "] Skipped duplicate write for: " + filePath);
                continue;
            }

            // Security: reject paths that escape the project root
            Path target = root.resolve(filePath).normalize();
            if (!target.startsWith(root)) {
                System.err.println("[AGENT:" + pluginId + "] Rejected path: " + filePath);
                continue;
            }

            try {
                Files.createDirectories(target.getParent());
                Files.writeString(target, content);
                seen.add(filePath);
                written.add(filePath);
                System.out.println("[AGENT:" + pluginId + "] Wrote: " + filePath);
            } catch (Exception e) {
                System.err.println("[AGENT:" + pluginId + "] Write error " + filePath + ": " + e.getMessage());
            }
        }
        return written;
    }

    /**
     * For each path in written matching "tools/*.json" with type "tool",
     * builds a JSON payload string for a tool.registered event.
     * Returns one payload per newly discovered tool; ignores errors and non-tool paths.
     */
    static List<String> buildToolRegisteredPayloads(List<String> written, Path root) {
        List<String> payloads = new ArrayList<>();
        for (String path : written) {
            if (path.startsWith("ERROR:") || !path.startsWith("tools/") || !path.endsWith(".json")) continue;
            try {
                JsonNode cfg = Event.MAPPER.readTree(root.resolve(path).toFile());
                if (!"tool".equals(cfg.path("type").asText())) continue;
                String toolId = cfg.path("id").asText("");
                if (toolId.isBlank()) continue;

                String file = cfg.path("file").asText("");
                List<String> caps = new ArrayList<>();
                JsonNode capsNode = cfg.path("capabilities");
                if (capsNode.isArray()) {
                    capsNode.forEach(cap -> {
                        String name = cap.path("name").asText("");
                        if (!name.isBlank()) caps.add("capability." + name);
                    });
                }

                ObjectNode payload = Event.MAPPER.createObjectNode();
                payload.put("toolId", toolId);
                payload.put("file", file);
                payload.set("capabilityEvents", Event.MAPPER.valueToTree(caps));
                payloads.add(Event.MAPPER.writeValueAsString(payload));
            } catch (Exception e) {
                System.err.println("[AgentFileWriter] buildToolRegisteredPayloads error: " + e.getMessage());
            }
        }
        return payloads;
    }
}
