///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//DESCRIPTION PluginManager — central lifecycle manager for all MK5 assets

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.*;

/**
 * PluginManager — single lifecycle authority for all MK5 assets.
 *
 * Responsibilities:
 *  - Boot persistent plugins and agents at startup (replaces Start.java discovery logic)
 *  - Lazy-spawn on-demand assets when their capability event arrives
 *  - Queue events received while an asset is spawning; re-publish after plugin.ready
 *  - Terminate idle lazy/on-demand assets after their idleTimeoutSeconds
 *  - Kill all child processes on JVM shutdown (no orphans)
 *  - Spawn watchdog: if plugin.ready not received within SPAWN_TIMEOUT_MS, drain queue with errors
 */
public class PluginManager {

    static final String PLUGIN_ID        = "plugin-manager";
    static final Path   ROOT             = Path.of("../..").toAbsolutePath().normalize();
    static final long   SPAWN_TIMEOUT_MS = 60_000; // 60 s — enough for JBang cold start + dep download
    static final String SOCKET    = Event.DEFAULT_SOCKET;

    // ── Asset state machine ───────────────────────────────────────────────────

    enum State { IDLE, SPAWNING, RUNNING }

    /** Metadata loaded from each asset's plugin.json. */
    record AssetMeta(
            String        id,
            String        lifecycle,
            boolean       isAgent,     // true  → spawn via Agent.java <skillsDir>
            Path          workDir,
            String        script,      // main .java file (infra plugins only)
            String        skillsDir,   // skills/<name>   (agents only)
            List<String>  capabilityEvents,
            int           idleTimeoutSeconds
    ) {}

    static final Map<String, AssetMeta>    assets       = new ConcurrentHashMap<>();
    static final Map<String, State>        states       = new ConcurrentHashMap<>();
    static final Map<String, List<String>> queues       = new ConcurrentHashMap<>();
    static final Map<String, Process>      processes    = new ConcurrentHashMap<>();
    static final Map<String, AtomicLong>   lastEvent    = new ConcurrentHashMap<>();
    /** agentId → origin agent.spawn event — waiting for plugin.ready to emit agent.ready. */
    static final Map<String, Event>        pendingSpawn = new ConcurrentHashMap<>();
    /** Shared writer — set once after kernel connection, used by spawn watchdog. */
    static volatile BufferedWriter         outRef       = null;

    // ── Entry point ───────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        log("Starting PluginManager...");

        // 1. Scan all assets
        List<AssetMeta> allAssets = scanAssets();
        log("Discovered " + allAssets.size() + " assets.");

        // 2. Index all assets by lifecycle
        List<AssetMeta> persistent = new ArrayList<>();
        for (AssetMeta meta : allAssets) {
            assets.put(meta.id(), meta);
            if ("persistent".equals(meta.lifecycle())) {
                states.put(meta.id(), State.SPAWNING);
                persistent.add(meta);
            } else {
                states.put(meta.id(), State.IDLE);
            }
        }

        // 3. Build dynamic subscriptions from lazy/on-demand assets
        List<String> subscribes = new ArrayList<>(List.of("plugin.ready", "agent.spawn", "agent.terminate", "tool.registered"));
        allAssets.stream()
                 .filter(m -> !"persistent".equals(m.lifecycle()))
                 .flatMap(m -> m.capabilityEvents().stream())
                 .distinct()
                 .forEach(subscribes::add);

        // 4. Start idle-timeout reaper (checks every 30 s)
        startIdleReaper();

        // 5. Shutdown hook — kill all children
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log("Shutdown — killing " + processes.size() + " child process(es).");
            processes.values().forEach(Process::destroyForcibly);
        }));

        // 6. Connect FIRST, then boot persistent assets — so plugin.ready events are received
        var config = new Event.PluginConfig(PLUGIN_ID, subscribes, List.of(), "persistent",
                null, null, null, null, null, null);
        Event.connectAndRun(SOCKET, config, (in, out) -> {
            outRef = out;
            // Boot persistent assets after connection so plugin.ready arrives while subscribed
            Thread.ofVirtual().start(() -> {
                for (AssetMeta meta : persistent) {
                    spawnAsset(meta);
                    try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                }
            });

            String line;
            while ((line = in.readLine()) != null) {
                final String raw = line;
                Thread.ofVirtual().start(() -> handleEvent(raw, out));
            }
        });
    }

    // ── Event dispatch ────────────────────────────────────────────────────────

    static void handleEvent(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            switch (ev.type()) {
                case "plugin.ready"    -> onPluginReady(ev, out);
                case "agent.spawn"     -> onAgentSpawn(ev, out);
                case "agent.terminate" -> onAgentTerminate(ev);
                case "tool.registered" -> onToolRegistered(ev, out);
                default -> { if (ev.type().startsWith("capability.")) onCapabilityEvent(json, ev, out); }
            }
        } catch (Exception e) {
            System.err.println("[PM] handleEvent error: " + e.getMessage());
        }
    }

    // ── plugin.ready ──────────────────────────────────────────────────────────

    static void onPluginReady(Event ev, BufferedWriter out) {
        String id = ev.payload();
        State prev = states.put(id, State.RUNNING);
        log("Ready: " + id + " (was " + prev + ")");

        // Emit agent.ready if this was an explicit agent.spawn request
        Event origin = pendingSpawn.remove(id);
        if (origin != null && out != null) {
            String readyPayload = "{\"agentId\":\"" + id + "\"}";
            BasePlugin.publishSafe(Event.reply(origin, "agent.ready", readyPayload, PLUGIN_ID), out);
            log("agent.ready → " + id);
        }

        if (prev != State.SPAWNING) return;

        List<String> queued = queues.remove(id);
        if (queued == null || queued.isEmpty()) return;
        log("Flushing " + queued.size() + " queued event(s) for " + id);
        for (String raw : queued) {
            try {
                Event original = Event.MAPPER.readValue(raw, Event.class);
                BasePlugin.publishSafe(original, out);
            } catch (Exception e) {
                System.err.println("[PM] Flush error: " + e.getMessage());
            }
        }
    }

    // ── agent.spawn / agent.terminate ─────────────────────────────────────────

    static void onAgentSpawn(Event ev, BufferedWriter out) {
        try {
            JsonNode payload   = Event.MAPPER.readTree(ev.payload());
            String   agentType = payload.path("agentType").asText("coder");
            String   agentId   = agentType + "-" + System.currentTimeMillis();
            String   skillsDir = "skills/" + agentType;

            AssetMeta meta = new AssetMeta(agentId, "on-demand", true,
                    ROOT.resolve("plugins/agent"), null, skillsDir, List.of(), 300);

            assets.put(agentId, meta);
            states.put(agentId, State.SPAWNING);
            pendingSpawn.put(agentId, ev);

            spawnAsset(meta);
            log("Explicit spawn requested: " + agentId);
        } catch (Exception e) {
            System.err.println("[PM] agent.spawn error: " + e.getMessage());
        }
    }

    static void onAgentTerminate(Event ev) {
        try {
            JsonNode payload = Event.MAPPER.readTree(ev.payload());
            String   agentId = payload.path("agentId").asText("");
            terminateAsset(agentId);
        } catch (Exception e) {
            System.err.println("[PM] agent.terminate error: " + e.getMessage());
        }
    }

    // ── tool.registered → dynamic registration ────────────────────────────────

    static void onToolRegistered(Event ev, BufferedWriter out) {
        onToolRegistered(ev, out, ROOT.resolve("tools"));
    }

    /** Testable overload — accepts explicit toolsDir so tests can pass MK5_ROOT/tools directly. */
    static void onToolRegistered(Event ev, BufferedWriter out, Path toolsDir) {
        try {
            JsonNode payload = Event.MAPPER.readTree(ev.payload());
            String   toolId  = payload.path("toolId").asText("");
            if (toolId.isBlank() || assets.containsKey(toolId)) {
                log("tool.registered: skipping '" + toolId + "' (blank or already registered)");
                return;
            }

            // Rescan tools/ to load the new AssetMeta from disk
            List<AssetMeta> found = new ArrayList<>();
            scanTools(toolsDir, found);
            AssetMeta meta = found.stream().filter(m -> m.id().equals(toolId)).findFirst().orElse(null);
            if (meta == null) {
                log("tool.registered: JSON not found in tools/ for id=" + toolId);
                return;
            }

            assets.put(meta.id(), meta);
            states.put(meta.id(), State.IDLE);
            log("Dynamically registered: " + toolId + " caps=" + meta.capabilityEvents());

            // Re-register with kernel to add new capability subscriptions.
            // Kernel.register() is now additive — only new events are subscribed; no duplicates.
            if (!meta.capabilityEvents().isEmpty() && out != null) {
                var reRegConfig = new Event.PluginConfig(PLUGIN_ID, meta.capabilityEvents(), List.of());
                BasePlugin.publishSafe(
                        Event.of("plugin.register", Event.MAPPER.writeValueAsString(reRegConfig), PLUGIN_ID), out);
                log("Kernel re-registration sent for: " + meta.capabilityEvents());
            }
        } catch (Exception e) {
            System.err.println("[PM] onToolRegistered error: " + e.getMessage());
        }
    }

    // ── capability.* events → lazy spawn ─────────────────────────────────────

    static void onCapabilityEvent(String json, Event ev, BufferedWriter out) {
        for (AssetMeta meta : assets.values()) {
            if (!meta.capabilityEvents().contains(ev.type())) continue;

            lastEvent.computeIfAbsent(meta.id(), k -> new AtomicLong()).set(System.currentTimeMillis());

            State state = states.getOrDefault(meta.id(), State.IDLE);
            switch (state) {
                case RUNNING  -> { /* handler subscribed and will receive directly */ }
                case SPAWNING -> enqueue(meta.id(), json);
                case IDLE     -> {
                    states.put(meta.id(), State.SPAWNING);
                    enqueue(meta.id(), json);
                    spawnAsset(meta);
                    watchSpawn(meta.id(), out);
                }
            }
            return;
        }
    }

    // ── Spawn ─────────────────────────────────────────────────────────────────

    static void spawnAsset(AssetMeta meta) {
        try {
            ProcessBuilder pb;
            if (meta.isAgent()) {
                pb = new ProcessBuilder("jbang", "Agent.java", meta.skillsDir())
                        .directory(ROOT.resolve("plugins/agent").toFile());
            } else {
                pb = new ProcessBuilder("jbang", meta.script())
                        .directory(meta.workDir().toFile());
            }
            File logFile = ROOT.resolve("logs/" + meta.id() + ".log").toFile();
            pb.redirectOutput(logFile).redirectError(logFile);
            passEnvIfSet(pb, "NVIDIA_API_KEY");
            passEnvIfSet(pb, "BRAVE_API_KEY");

            Process p = pb.start();
            processes.put(meta.id(), p);
            log("Spawned " + meta.id() + " (pid " + p.pid() + ")");

            p.onExit().thenRun(() -> {
                processes.remove(meta.id());
                states.put(meta.id(), "persistent".equals(meta.lifecycle()) ? State.IDLE : State.IDLE);
                log("Process exited: " + meta.id());
            });
        } catch (Exception e) {
            System.err.println("[PM] Spawn failed for " + meta.id() + ": " + e.getMessage());
            states.put(meta.id(), State.IDLE);
        }
    }

    // ── Spawn watchdog ────────────────────────────────────────────────────────

    /**
     * Waits SPAWN_TIMEOUT_MS after a spawn attempt. If the asset is still SPAWNING
     * (plugin.ready never arrived), kills the process, drains the queue, and sends
     * a tool.result error for each queued event so callers get an explicit failure
     * instead of a silent correlation timeout.
     */
    static void watchSpawn(String id, BufferedWriter out) {
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(SPAWN_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (states.getOrDefault(id, State.IDLE) != State.SPAWNING) return;

            log("Spawn timeout for '" + id + "' — draining queue with errors");
            states.put(id, State.IDLE);

            Process p = processes.remove(id);
            if (p != null && p.isAlive()) p.destroyForcibly();

            List<String> queued = queues.remove(id);
            if (queued == null || queued.isEmpty()) return;

            BufferedWriter writer = out != null ? out : outRef;
            if (writer == null) return;

            for (String raw : queued) {
                try {
                    Event original = Event.MAPPER.readValue(raw, Event.class);
                    String errorPayload = "{\"status\":\"error\",\"message\":\"TOOL_SPAWN_TIMEOUT: "
                            + id + " did not start within " + (SPAWN_TIMEOUT_MS / 1000) + "s\"}";
                    String replyType = original.replyTo() != null ? original.replyTo() : "tool.result";
                    BasePlugin.publishSafe(
                        Event.reply(original, replyType, errorPayload, PLUGIN_ID), writer);
                    log("Sent spawn-timeout error for corr=" +
                            (original.correlationId() != null
                                ? original.correlationId().substring(0, 8) : "?"));
                } catch (Exception e) {
                    System.err.println("[PM] watchSpawn drain error: " + e.getMessage());
                }
            }
        });
    }

    // ── Idle reaper ───────────────────────────────────────────────────────────

    static void startIdleReaper() {
        Thread.ofVirtual().start(() -> {
            while (true) {
                try {
                    Thread.sleep(30_000);
                    long now = System.currentTimeMillis();
                    for (AssetMeta meta : assets.values()) {
                        if ("persistent".equals(meta.lifecycle())) continue;
                        if (meta.idleTimeoutSeconds() <= 0) continue;
                        if (states.getOrDefault(meta.id(), State.IDLE) != State.RUNNING) continue;
                        long last = lastEvent.getOrDefault(meta.id(), new AtomicLong(now)).get();
                        if (now - last > meta.idleTimeoutSeconds() * 1000L) {
                            terminateAsset(meta.id());
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        });
    }

    static void terminateAsset(String id) {
        Process p = processes.remove(id);
        if (p != null) {
            p.destroyForcibly();
            log("Terminated idle asset: " + id);
        }
        states.put(id, State.IDLE);
    }

    // ── Asset discovery ───────────────────────────────────────────────────────

    /**
     * Scans plugins/ (infrastructure) and plugins/agent/skills/ (agents).
     * Returns AssetMeta for every directory that has a plugin.json.
     * Excludes: agent/, console/, pluginmanager/ (these are managed specially).
     */
    static List<AssetMeta> scanAssets() {
        return scanAssets(ROOT);
    }

    static List<AssetMeta> scanAssets(Path root) {
        List<AssetMeta> result = new ArrayList<>();
        Set<String> excluded = Set.of("agent", "console", "pluginmanager");

        // Infrastructure plugins
        scanDirectory(root.resolve("plugins"), false, excluded, result);

        // Agent skills
        Path skillsDir = root.resolve("plugins/agent/skills");
        if (Files.exists(skillsDir)) {
            scanDirectory(skillsDir, true, Set.of(), result);
        }

        // Tools (on-demand plugins in tools/)
        scanTools(root.resolve("tools"), result);

        return result;
    }

    private static void scanTools(Path toolsDir, List<AssetMeta> result) {
        if (!Files.exists(toolsDir)) return;
        try (Stream<Path> paths = Files.list(toolsDir)) {
            paths.filter(p -> p.toString().endsWith(".json")).forEach(jsonPath -> {
                try {
                    JsonNode cfg = Event.MAPPER.readTree(jsonPath.toFile());
                    if (!"tool".equals(cfg.path("type").asText())) return;
                    if ("pending".equals(cfg.path("status").asText())) return;

                    String id        = cfg.path("id").asText("");
                    String lifecycle = cfg.path("lifecycle").asText("on-demand");
                    int    idle      = cfg.path("idleTimeoutSeconds").asInt(300);
                    String file      = cfg.path("file").asText("");
                    if (id.isBlank() || file.isBlank()) return;

                    List<String> capEvents = new ArrayList<>();
                    JsonNode caps = cfg.path("capabilities");
                    if (caps.isArray()) caps.forEach(cap -> {
                        String name = cap.path("name").asText("");
                        if (!name.isBlank()) capEvents.add("capability." + name);
                    });

                    result.add(new AssetMeta(id, lifecycle, false, toolsDir, file, null, capEvents, idle));
                } catch (Exception e) {
                    System.err.println("[PM] scanTools error in " + jsonPath + ": " + e.getMessage());
                }
            });
        } catch (Exception e) {
            System.err.println("[PM] scanTools error: " + e.getMessage());
        }
    }

    private static void scanDirectory(Path dir, boolean isAgent, Set<String> excluded,
                                      List<AssetMeta> result) {
        try (Stream<Path> paths = Files.list(dir)) {
            paths.filter(Files::isDirectory)
                 .filter(p -> !excluded.contains(p.getFileName().toString()))
                 .forEach(p -> {
                     Path jsonPath = p.resolve("plugin.json");
                     if (!Files.exists(jsonPath)) return;
                     try {
                         AssetMeta meta = loadAssetMeta(p, jsonPath, isAgent);
                         if (meta != null) result.add(meta);
                     } catch (Exception e) {
                         System.err.println("[PM] Scan error in " + p + ": " + e.getMessage());
                     }
                 });
        } catch (Exception e) {
            System.err.println("[PM] scanDirectory error: " + e.getMessage());
        }
    }

    private static AssetMeta loadAssetMeta(Path dir, Path jsonPath, boolean isAgent) throws Exception {
        JsonNode cfg = Event.MAPPER.readTree(jsonPath.toFile());
        String id        = cfg.path("id").asText(dir.getFileName().toString());
        String lifecycle = cfg.path("lifecycle").asText(isAgent ? "lazy" : "persistent");

        // Capability events: derived from capabilities[].name
        List<String> capEvents = new ArrayList<>();
        JsonNode caps = cfg.path("capabilities");
        if (caps.isArray()) {
            caps.forEach(cap -> {
                String name = cap.path("name").asText("");
                if (!name.isBlank()) capEvents.add("capability." + name);
            });
        }
        // Also collect from subscribes[] entries starting with "capability."
        JsonNode subs = cfg.path("subscribes");
        if (subs.isArray()) {
            subs.forEach(s -> {
                String ev = s.asText("");
                if (ev.startsWith("capability.") && !capEvents.contains(ev)) capEvents.add(ev);
            });
        }

        int idleTimeout = cfg.path("idleTimeoutSeconds").asInt(300);

        String script     = null;
        String skillsDir  = null;
        Path   workDir    = dir;

        if (isAgent) {
            skillsDir = "skills/" + dir.getFileName().toString();
        } else {
            // Find the main .java file
            try (Stream<Path> files = Files.list(dir)) {
                Path javaFile = files.filter(f -> f.toString().endsWith(".java")).findFirst().orElse(null);
                if (javaFile != null) script = javaFile.getFileName().toString();
            }
            if (script == null) return null;
        }

        return new AssetMeta(id, lifecycle, isAgent, workDir, script, skillsDir, capEvents, idleTimeout);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static void enqueue(String id, String json) {
        queues.computeIfAbsent(id, k -> Collections.synchronizedList(new ArrayList<>())).add(json);
    }

    static void passEnvIfSet(ProcessBuilder pb, String key) {
        String val = System.getenv(key);
        if (val != null) pb.environment().put(key, val);
    }

    static void log(String msg) {
        System.out.println("[PM] " + msg);
    }
}
