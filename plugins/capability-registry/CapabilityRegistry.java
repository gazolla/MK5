///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Maintains an index of agent capabilities.
 *
 * On startup: scans plugins/agent/skills for plugin.json files and indexes
 * every declared capability. This makes the registry immediately queryable
 * regardless of boot order — no race condition with plugin.register events.
 *
 * At runtime: updates the index when agents register (handles dynamic spawns).
 * Answers capability.query requests synchronously.
 */
public class CapabilityRegistry {

    static final String SOCKET     = Event.DEFAULT_SOCKET;
    // relative to plugins/capability-registry/ — resolves to MK5/plugins/agent/skills
    static final Path   SKILLS_DIR = Path.of("../../plugins/agent/skills");

    /** One entry per registered agent for a given capability. */
    record AgentRef(String agentId, String version, String description) {}

    // capability name → registered agents; CopyOnWriteArrayList entries for safe concurrent reads
    static final Map<String, List<AgentRef>> index = new HashMap<>();

    public static void main(String[] args) throws Exception {
        loadFromDisk(SKILLS_DIR);
        System.out.println("[CAP-REGISTRY] Ready — " + index.size() + " capability(ies) indexed.");
        BasePlugin.run("plugin.json", SOCKET, CapabilityRegistry::handle);
    }

    static void handle(String json, BufferedWriter out) throws Exception {
        Event ev = Event.MAPPER.readValue(json, Event.class);
        switch (ev.type()) {
            case "plugin.register" -> handleRegister(ev);
            case "capability.query" -> handleQuery(ev, out);
        }
    }

    // -------------------------------------------------------------------------
    // Handlers
    // -------------------------------------------------------------------------

    static void handleRegister(Event ev) {
        try {
            Event.PluginConfig cfg = Event.MAPPER.readValue(ev.payload(), Event.PluginConfig.class);
            if (cfg.capabilities() == null || cfg.capabilities().isEmpty()) return;
            for (var cap : cfg.capabilities()) {
                var list = index.computeIfAbsent(cap.name(), k -> new CopyOnWriteArrayList<>());
                list.removeIf(r -> r.agentId().equals(cfg.id())); // replace stale entry on re-register
                list.add(new AgentRef(cfg.id(), cfg.version(), cap.description()));
            }
            System.out.println("[CAP-REGISTRY] " + cfg.id()
                    + " registered " + cfg.capabilities().size() + " capability(ies)");
        } catch (Exception e) {
            System.err.println("[CAP-REGISTRY] Skipping register from " + ev.source() + ": " + e.getMessage());
        }
    }

    static void handleQuery(Event ev, BufferedWriter out) throws Exception {
        String capability = Event.MAPPER.readTree(ev.payload()).get("capability").asText();
        List<AgentRef> refs = index.getOrDefault(capability, List.of());

        ObjectNode response = Event.MAPPER.createObjectNode();
        response.put("capability", capability);
        ArrayNode agents = response.putArray("agents");
        for (var ref : refs)
            agents.addObject()
                  .put("agentId",     ref.agentId())
                  .put("version",     ref.version() != null ? ref.version() : "")
                  .put("description", ref.description());

        BasePlugin.publishSafe(
            Event.reply(ev, "capability.response", response.toString(), "capability-registry"), out);
        System.out.println("[CAP-REGISTRY] Query '" + capability + "' → " + refs.size() + " agent(s)");
    }

    // -------------------------------------------------------------------------
    // Disk bootstrap
    // -------------------------------------------------------------------------

    /** Scans skillsDir for plugin.json files and indexes every declared capability. */
    static void loadFromDisk(Path skillsDir) {
        if (!Files.exists(skillsDir)) {
            System.err.println("[CAP-REGISTRY] Skills dir not found: " + skillsDir.toAbsolutePath());
            return;
        }
        try (Stream<Path> dirs = Files.list(skillsDir)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path jsonFile = dir.resolve("plugin.json");
                if (!Files.exists(jsonFile)) return;
                try {
                    Event.PluginConfig cfg = Event.MAPPER.readValue(jsonFile.toFile(), Event.PluginConfig.class);
                    if (cfg.capabilities() == null) return;
                    for (var cap : cfg.capabilities())
                        index.computeIfAbsent(cap.name(), k -> new CopyOnWriteArrayList<>())
                             .add(new AgentRef(cfg.id(), cfg.version(), cap.description()));
                } catch (Exception e) {
                    System.err.println("[CAP-REGISTRY] Cannot read " + jsonFile + ": " + e.getMessage());
                }
            });
        } catch (Exception e) {
            System.err.println("[CAP-REGISTRY] Cannot scan " + skillsDir + ": " + e.getMessage());
        }
    }
}
