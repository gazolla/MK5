///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS dev.langchain4j:langchain4j:0.36.2
//DEPS dev.langchain4j:langchain4j-open-ai:0.36.2
//DEPS org.slf4j:slf4j-nop:2.0.12
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java
//SOURCES ResponseParser.java
//SOURCES AgentFileWriter.java
//SOURCES SkillLoader.java

import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedWriter;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * Generic MK5 Agent — personality and behaviour defined entirely by the skills directory.
 *
 * Usage: jbang Agent.java <skillsDir>
 *   e.g. jbang Agent.java skills/assistant
 *        jbang Agent.java skills/orchestrator
 *
 * The skills directory must contain plugin.json plus one or more *.md skill files.
 * An optional AGENT_INSTANCE_ID env var overrides the id from plugin.json (for
 * spawning multiple instances of the same agent type).
 */
public class Agent {

    static final String SOCKET = Event.DEFAULT_SOCKET;

    // Retry policy for transient LLM errors (rate limit / 429 / 503).
    static final int    MAX_RETRIES       = 3;
    static final long[] RETRY_DELAYS_MS   = { 5_000, 15_000, 45_000 };

    static String               PLUGIN_ID;
    static Path                 SKILLS_DIR;
    static Event.PluginConfig   CONFIG;
    static ChatLanguageModel    model;

    static final Map<String, MissionContext>    activeMissions  = new ConcurrentHashMap<>();

    // Bounded LRU session cache — evicts least-recently-used sessions first.
    // Never evicts a session that still has an active mission (memory is still in use).
    static final int MAX_SESSIONS = 1_000;
    static final Map<String, List<ChatMessage>> sessionMemories =
            Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true /* accessOrder = LRU */) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, List<ChatMessage>> eldest) {
                        if (size() <= MAX_SESSIONS) return false;
                        // Never evict a session whose memory is still referenced by a live mission
                        boolean inUse = activeMissions.values().stream()
                                .anyMatch(m -> m.memory == eldest.getValue());
                        return !inUse;
                    }
                }
            );

    // Sessions idle longer than this are eligible for eviction by the sweeper.
    static final long SESSION_IDLE_MS = 30 * 60 * 1_000L; // 30 minutes
    static final Map<String, Long> sessionLastAccess = new ConcurrentHashMap<>();

    // Shared writer — set once after UDS connection; used by logState() to publish agent.log events.
    static volatile BufferedWriter globalOut;

    // ── FSM ──────────────────────────────────────────────────────────────────

    enum State { IDLE, PLANNING, DISPATCHING, DELEGATING, DAGGING, TASKING, SPAWNING, AWAITING, EVALUATING, FINALIZING }

    static class MissionContext {
        String id;
        State  state = State.IDLE;
        List<ChatMessage> memory;
        int    roundCount  = 0;
        int    retryCount  = 0;   // transient error retries (rate limit / 503)
        int    maxRounds;
        Event  originEvent;
        long   startTime;
        List<String>         executedQueries  = new ArrayList<>();
        Map<String, Integer> delegationCounts = new HashMap<>();
    }

    // ── Entry point ───────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        String skillsDir = args.length > 0 ? args[0] : "skills/assistant";
        SKILLS_DIR = Path.of(skillsDir);

        CONFIG    = Event.loadConfig(skillsDir + "/plugin.json");
        PLUGIN_ID = resolvePluginId(CONFIG.id());

        System.out.println("[AGENT:" + PLUGIN_ID + "] Starting from " + skillsDir + "...");

        model = OpenAiChatModel.builder()
                .apiKey(System.getenv(CONFIG.apiKeyOrDefault()))
                .baseUrl(CONFIG.baseUrlOrDefault())
                .modelName(CONFIG.modelOrDefault())
                .temperature(CONFIG.temperatureOrDefault())
                .timeout(java.time.Duration.ofSeconds(60))
                .build();

        // Build runtime config — may use an overridden id for spawned instances
        Event.PluginConfig runtimeConfig = PLUGIN_ID.equals(CONFIG.id()) ? CONFIG
                : new Event.PluginConfig(PLUGIN_ID, CONFIG.subscribes(), CONFIG.publishes(),
                        CONFIG.lifecycle(), CONFIG.model(), CONFIG.maxRounds(), CONFIG.maxDelegations(),
                        CONFIG.idleTimeoutSeconds(), CONFIG.baseUrl(), CONFIG.apiKey(),
                        CONFIG.version(), CONFIG.role(), CONFIG.temperature(), CONFIG.maxTokens(),
                        CONFIG.capabilities());

        startSessionSweeper();

        Event.connectAndRun(SOCKET, runtimeConfig, (in, out) -> {
            globalOut = out;
            var executor = Executors.newVirtualThreadPerTaskExecutor();
            String line;
            while ((line = in.readLine()) != null) {
                final String json = line;
                executor.submit(() -> handleIncomingEvent(json, out));
            }
        });
    }

    /** AGENT_INSTANCE_ID env var overrides plugin.json id (set by PluginManager on spawn). */
    static String resolvePluginId(String configId) {
        String envId = System.getenv("AGENT_INSTANCE_ID");
        return (envId != null && !envId.isBlank()) ? envId : configId;
    }

    // ── Event dispatch ────────────────────────────────────────────────────────

    static void handleIncomingEvent(String json, BufferedWriter out) {
        try {
            Event ev = Event.MAPPER.readValue(json, Event.class);
            if (ev.correlationId() != null && activeMissions.containsKey(ev.correlationId())) {
                resumeExistingMission(ev, out);
            } else if (isResponseEvent(ev.type())) {
                // Response event with no matching mission — belongs to another agent, discard.
            } else {
                startNewMission(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[AGENT:" + PLUGIN_ID + "] Event error: " + e.getMessage());
        }
    }

    /** Response events only make sense as continuations of an existing mission. */
    static boolean isResponseEvent(String type) {
        return type.endsWith(".result") || type.endsWith(".error");
    }

    /** Evicts sessions idle longer than SESSION_IDLE_MS; runs every 5 minutes. */
    static void startSessionSweeper() {
        Thread.ofVirtual().start(() -> {
            while (true) {
                try { Thread.sleep(5 * 60 * 1_000L); } catch (InterruptedException e) { return; }
                long cutoff = System.currentTimeMillis() - SESSION_IDLE_MS;
                sessionLastAccess.entrySet().removeIf(e -> {
                    if (e.getValue() > cutoff) return false;
                    // Skip sessions still referenced by an active mission
                    List<ChatMessage> mem = sessionMemories.get(e.getKey());
                    boolean inUse = mem != null && activeMissions.values().stream()
                            .anyMatch(m -> m.memory == mem);
                    if (inUse) return false;
                    sessionMemories.remove(e.getKey());
                    System.out.println("[AGENT:" + PLUGIN_ID + "] Evicted idle session: " + e.getKey());
                    return true;
                });
            }
        });
    }

    static void startNewMission(Event ev, BufferedWriter out) {
        // Use correlationId as session key for agent-to-agent tasks (no sessionId).
        // This isolates each delegated task's memory so history doesn't accumulate across unrelated missions.
        String sessionId = ev.sessionId() != null     ? ev.sessionId()
                         : ev.correlationId() != null  ? ev.correlationId()
                         : UUID.randomUUID().toString();
        sessionLastAccess.put(sessionId, System.currentTimeMillis());
        List<ChatMessage> history = sessionMemories.computeIfAbsent(sessionId, k -> new ArrayList<>());

        MissionContext ctx = new MissionContext();
        ctx.id          = UUID.randomUUID().toString().substring(0, 8);
        ctx.originEvent = ev;
        ctx.memory      = history;
        ctx.maxRounds   = CONFIG.maxRoundsOrDefault();
        ctx.state       = State.PLANNING;
        ctx.startTime   = System.currentTimeMillis();

        if (history.isEmpty()) injectIdentity(ctx);

        ctx.memory.add(UserMessage.from(ev.payload()));
        activeMissions.put(ctx.id, ctx);

        logState(ctx.id, State.IDLE, "New mission for session=" + sessionId);
        executeStateMachine(ctx, out);
    }

    static void resumeExistingMission(Event ev, BufferedWriter out) {
        MissionContext ctx = activeMissions.get(ev.correlationId());
        if (ctx == null) return;

        // Refresh idle timer so long-running sessions aren't swept mid-conversation
        if (ctx.originEvent != null) {
            String sid = ctx.originEvent.sessionId() != null
                    ? ctx.originEvent.sessionId() : ev.correlationId();
            if (sid != null) sessionLastAccess.put(sid, System.currentTimeMillis());
        }

        String evType   = ev.type();
        boolean isError = evType.endsWith(".error");
        logState(ctx.id, State.AWAITING, evType + (isError ? " [ERROR]" : " received"));

        // Track inter-agent delegation responses for circuit breaker
        if ("agent.result".equals(evType) || "orchestration.result".equals(evType)) {
            int count = ctx.delegationCounts.merge(evType, 1, Integer::sum);
            logState(ctx.id, State.AWAITING, "Delegation [" + evType + "]: " + count + "/" + CONFIG.maxDelegationsOrDefault());
        }

        // After orchestration completes, the environment may have changed — allow re-dispatch
        if ("orchestration.result".equals(evType)) {
            ctx.executedQueries.clear();
        }

        // A failed tool call should be retryable after a fix — remove it from the executed set
        if ("tool.result".equals(evType) && isToolError(ev.payload())) {
            ctx.executedQueries.clear();
        }

        ctx.memory.add(UserMessage.from((isError ? "ERROR: " : "OBSERVATION: ") + ev.payload()));
        ctx.state = State.EVALUATING;
        executeStateMachine(ctx, out);
    }

    // ── State machine ─────────────────────────────────────────────────────────

    static void executeStateMachine(MissionContext ctx, BufferedWriter out) {
        try {
            while (ctx.state != State.AWAITING && ctx.state != State.FINALIZING) {
                switch (ctx.state) {

                    case PLANNING -> {
                        logState(ctx.id, ctx.state, "Calling " + CONFIG.modelOrDefault() + "...");
                        long t0 = System.currentTimeMillis();

                        AiMessage response = model.generate(ctx.memory).content();
                        ctx.memory.add(response);

                        String text = response.text();
                        logState(ctx.id, ctx.state, "Response in " + (System.currentTimeMillis() - t0) + "ms");

                        if (text.contains("[THOUGHT]"))
                            System.out.println("      [THOUGHT] " + ResponseParser.extractTag(text, "THOUGHT"));

                        // [FILE path]content[/FILE] — write files directly, no JSON escaping needed
                        List<String> written = AgentFileWriter.writeFileTags(text, PLUGIN_ID);
                        boolean fileErrors = false;
                        if (!written.isEmpty()) {
                            fileErrors = written.stream().anyMatch(w -> w.startsWith("ERROR"));
                            String observation = "FILES WRITTEN: " + String.join(", ", written);
                            ctx.memory.add(UserMessage.from(observation));
                            logState(ctx.id, ctx.state, observation);
                            // Clear duplicate-query guard after valid rewrites so the tool can be re-tested
                            if (!fileErrors) ctx.executedQueries.clear();
                        }

                        // Notify PluginManager about any new tool plugins written to tools/
                        if (!written.isEmpty() && !fileErrors) {
                            Path root = Path.of("../..").toAbsolutePath().normalize();
                            for (String evPayload : AgentFileWriter.buildToolRegisteredPayloads(written, root)) {
                                try {
                                    publish(Event.of("tool.registered", evPayload, PLUGIN_ID), out);
                                    logState(ctx.id, ctx.state, "tool.registered: "
                                            + Event.MAPPER.readTree(evPayload).path("toolId").asText());
                                } catch (Exception ignored) {}
                            }
                        }

                        // If file writes had errors, go back to PLANNING — ignore any [ACTION]/[TASK]/[DELEGATE]
                        // in the same response so the LLM fixes the file before dispatching anything.
                        if      (fileErrors)                   ctx.state = State.PLANNING;
                        else if (text.contains("[DELEGATE]")) ctx.state = State.DELEGATING;
                        else if (text.contains("[DAG]"))      ctx.state = State.DAGGING;
                        else if (text.contains("[TASK]"))     ctx.state = State.TASKING;
                        else if (text.contains("[SPAWN]"))    ctx.state = State.SPAWNING;
                        else if (text.contains("[ACTION]"))   ctx.state = State.DISPATCHING;
                        else if (!written.isEmpty())          ctx.state = State.PLANNING;
                        else                                  ctx.state = State.FINALIZING;
                    }

                    case DISPATCHING -> {
                        String raw        = ResponseParser.getMessageText(ctx.memory.getLast());
                        String actionJson = ResponseParser.extractActionJson(raw);
                        JsonNode call     = Event.MAPPER.readTree(actionJson);

                        if (actionJson.contains("description")) {
                            // Code generation request (create tool, refactor)
                            if (ctx.executedQueries.contains(actionJson)) {
                                logState(ctx.id, ctx.state, "Duplicate code request — forcing finalize");
                                ctx.state = State.FINALIZING;
                                break;
                            }
                            ctx.executedQueries.add(actionJson);
                            logState(ctx.id, ctx.state, "Code request");
                            publish(Event.request("code.request", actionJson,
                                    PLUGIN_ID, ctx.id, ctx.id, "code.result"), out);
                        } else {
                            // Tool invocation — resolves both native capability and legacy tool formats
                            SkillLoader.ActionResolution res = SkillLoader.resolveAction(call);
                            String queryKey = res.event() + ":" + res.payload();
                            if (ctx.executedQueries.contains(queryKey)) {
                                logState(ctx.id, ctx.state, "Duplicate query — forcing finalize");
                                ctx.state = State.FINALIZING;
                                break;
                            }
                            ctx.executedQueries.add(queryKey);
                            String label = call.has("capability")
                                    ? "Capability: " + call.get("capability").asText()
                                    : "Tool: "       + call.path("tool").asText("unknown");
                            logState(ctx.id, ctx.state, label);
                            publish(Event.request(res.event(), res.payload(),
                                    PLUGIN_ID, ctx.id, ctx.id, "tool.result"), out);
                        }

                        ctx.state = State.AWAITING;
                    }

                    case DELEGATING -> {
                        String raw          = ResponseParser.getMessageText(ctx.memory.getLast());
                        String delegateJson = ResponseParser.trimToJson(ResponseParser.extractTagRaw(raw, "DELEGATE"));

                        JsonNode delegateNode = validateJson(ctx, "DELEGATE", delegateJson, "task");
                        if (delegateNode == null) break;

                        logState(ctx.id, ctx.state, "→ orchestration.request");
                        publish(Event.request(
                                "orchestration.request", delegateJson,
                                PLUGIN_ID, ctx.id, null, "orchestration.result"), out);

                        ctx.state = State.AWAITING;
                    }

                    case DAGGING -> {
                        String raw     = ResponseParser.getMessageText(ctx.memory.getLast());
                        String dagJson = ResponseParser.trimToJson(ResponseParser.extractTagRaw(raw, "DAG"));

                        JsonNode dagNode = validateJson(ctx, "DAG", dagJson, "tasks");
                        if (dagNode == null) break;

                        int taskCount = dagNode.get("tasks").size();
                        logState(ctx.id, ctx.state, "→ workflow.dag (" + taskCount + " tasks)");
                        publish(Event.request("workflow.dag", dagJson, PLUGIN_ID, ctx.id, ctx.id, "workflow.dag.result"), out);
                        ctx.state = State.AWAITING;
                    }

                    case TASKING -> {
                        String raw      = ResponseParser.getMessageText(ctx.memory.getLast());
                        String taskJson = ResponseParser.trimToJson(ResponseParser.extractTagRaw(raw, "TASK"));

                        // Validate JSON is parseable (no required-fields check at this stage)
                        JsonNode node = validateJson(ctx, "TASK", taskJson);
                        if (node == null) break;

                        String evType, payload;
                        if (node.has("capability")) {
                            // Capability-based routing — decoupled from agent names
                            evType  = "capability." + node.get("capability").asText();
                            payload = node.has("input") ? node.get("input").toString() : "{}";
                        } else if (node.has("agent") && node.has("task")) {
                            // Legacy agent-name routing — backward compatible
                            evType  = node.get("agent").asText() + ".task";
                            payload = node.get("task").asText();
                        } else {
                            ctx.memory.add(UserMessage.from(
                                    "ERROR: [TASK] JSON must have either 'capability' or both 'agent'+'task'. Got: "
                                    + taskJson + " — rewrite [TASK] with valid JSON."));
                            ctx.state = State.PLANNING;
                            break;
                        }

                        logState(ctx.id, ctx.state, "→ " + evType);
                        publish(Event.request(evType, payload, PLUGIN_ID, ctx.id, null, "agent.result"), out);
                        ctx.state = State.AWAITING;
                    }

                    case SPAWNING -> {
                        String raw       = ResponseParser.getMessageText(ctx.memory.getLast());
                        String spawnJson = ResponseParser.trimToJson(ResponseParser.extractTagRaw(raw, "SPAWN"));

                        JsonNode node = validateJson(ctx, "SPAWN", spawnJson, "agentType");
                        if (node == null) break;

                        logState(ctx.id, ctx.state, "→ agent.spawn");
                        publish(Event.request("agent.spawn", spawnJson, PLUGIN_ID, ctx.id, null, "agent.ready"), out);

                        ctx.state = State.AWAITING;
                    }

                    case EVALUATING -> {
                        // Circuit breaker — prevents infinite inter-agent delegation loops
                        boolean circuitOpen = ctx.delegationCounts.values().stream()
                                .anyMatch(c -> c >= CONFIG.maxDelegationsOrDefault());
                        if (circuitOpen) {
                            String tripped = ctx.delegationCounts.entrySet().stream()
                                    .filter(e -> e.getValue() >= CONFIG.maxDelegationsOrDefault())
                                    .map(e -> e.getKey() + "=" + e.getValue())
                                    .findFirst().orElse("unknown");
                            logState(ctx.id, ctx.state, "Circuit breaker tripped: " + tripped);
                            ctx.memory.add(UserMessage.from(
                                "SYSTEM: Circuit breaker triggered. Delegation limit (" + CONFIG.maxDelegationsOrDefault() +
                                ") reached for: " + tripped + ". Write [ANSWER] summarizing: " +
                                "(1) what was accomplished, (2) what failed, (3) why the loop occurred."));
                            ctx.state = State.FINALIZING;
                            break;
                        }

                        logState(ctx.id, ctx.state, "Round " + ctx.roundCount + "/" + ctx.maxRounds);
                        if (ctx.roundCount++ >= ctx.maxRounds) {
                            logState(ctx.id, ctx.state, "Round limit reached.");
                            ctx.memory.add(UserMessage.from(
                                "SYSTEM: Round limit reached (" + ctx.maxRounds + " rounds). " +
                                "Write [ANSWER] summarizing: (1) what was accomplished, " +
                                "(2) what failed or is incomplete, (3) why. Be specific and honest."));
                            ctx.state = State.FINALIZING;
                        } else {
                            // judgment.md is already loaded as a SystemMessage in injectIdentity()
                            // — only inject the dynamic context that changes each round.
                            String queries = ctx.executedQueries.isEmpty() ? "none"
                                    : String.join(", ", ctx.executedQueries.stream()
                                            .map(q -> "\"" + q + "\"").toList());
                            String dynamicContext =
                                    "CURRENT AVAILABLE TOOLS (live):"        + SkillLoader.loadAvailableTools()
                                    + "\n\nCURRENT AVAILABLE AGENTS (live):" + SkillLoader.loadAvailableAgents(PLUGIN_ID)
                                    + "\n\nCURRENT AVAILABLE CAPABILITIES:"  + SkillLoader.loadAvailableCapabilities()
                                    + "\n\nQueries already executed: " + queries
                                    + "\nDo NOT repeat any of these queries.";
                            ctx.memory.add(UserMessage.from(dynamicContext));
                            ctx.state = State.PLANNING;
                        }
                    }
                }
            }

            if (ctx.state == State.FINALIZING) finalizeAndReply(ctx, out);

        } catch (Exception e) {
            if (isTransientError(e) && ctx.retryCount < MAX_RETRIES) {
                long delay = RETRY_DELAYS_MS[ctx.retryCount++];
                logState(ctx.id, ctx.state, "Transient error (" + e.getMessage()
                        + ") — retry " + ctx.retryCount + "/" + MAX_RETRIES
                        + " in " + (delay / 1_000) + "s");
                try { Thread.sleep(delay); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                executeStateMachine(ctx, out);   // re-enter FSM; depth ≤ MAX_RETRIES
            } else {
                handleFatalError(ctx, e, out);
            }
        }
    }

    /** Returns true for transient API errors that are safe to retry (rate limit, overload). */
    static boolean isTransientError(Exception e) {
        if (e == null || e.getMessage() == null) return false;
        String msg = e.getMessage().toLowerCase();
        return msg.contains("429")
            || msg.contains("rate limit")
            || msg.contains("too many requests")
            || msg.contains("503")
            || msg.contains("service unavailable")
            || msg.contains("overloaded");
    }

    // ── Finalize ──────────────────────────────────────────────────────────────

    static void finalizeAndReply(MissionContext ctx, BufferedWriter out) throws Exception {
        logState(ctx.id, ctx.state, "Sending answer...");

        if (ctx.memory.getLast() instanceof UserMessage) {
            ctx.memory.add(UserMessage.from(
                    "Based on all information gathered, write your final [ANSWER] to the request. Be concise."));
            ctx.memory.add(model.generate(ctx.memory).content());
        }

        String raw       = ResponseParser.getMessageText(ctx.memory.getLast());
        String answer    = ResponseParser.extractAnswer(raw);
        String replyType = ctx.originEvent.replyTo() != null
                ? ctx.originEvent.replyTo() : "chat.response";

        publish(Event.reply(ctx.originEvent, replyType, answer, PLUGIN_ID), out);
        ctx.memory.add(AiMessage.from(answer));

        long elapsed = System.currentTimeMillis() - ctx.startTime;
        logState(ctx.id, State.FINALIZING, "Done in " + elapsed + "ms → " + replyType);

        activeMissions.remove(ctx.id);

        // Ephemeral agents exit after completing their task
        if ("ephemeral".equals(CONFIG.lifecycleOrDefault()) && activeMissions.isEmpty()) {
            System.out.println("[AGENT:" + PLUGIN_ID + "] Ephemeral — task done, exiting.");
            System.exit(0);
        }
    }

    // ── Identity injection ────────────────────────────────────────────────────

    static void injectIdentity(MissionContext ctx) {
        SkillLoader.loadAllSkills(SKILLS_DIR).forEach(content -> ctx.memory.add(SystemMessage.from(content)));

        String now = java.time.format.DateTimeFormatter.ofPattern("EEEE, dd/MM/yyyy HH:mm")
                .format(java.time.LocalDateTime.now());
        Path   root        = Path.of("../..").toAbsolutePath().normalize();
        String projectRoot = root.toString();

        String identity = String.format("""
                === SYSTEM IDENTITY & CONTEXT ===
                - AGENT: %s | DATE: %s | LOCATION: Brasília, DF, Brazil
                - ARCHITECTURE: MK5 MicroKernel
                - PROJECT ROOT: %s
                - FILESYSTEM SANDBOX: %s (FileSystemTool — full project access, read and write)
                - PROJECT STRUCTURE:
                %s
                - AVAILABLE TOOLS:%s
                - AVAILABLE AGENTS:%s
                - AVAILABLE CAPABILITIES:
                %s
                NOTE: Read each tool's Input description carefully before invoking it.
                NOTE: Maintain conversation continuity.
                """,
                PLUGIN_ID, now, projectRoot, projectRoot,
                SkillLoader.buildProjectTree(root),
                SkillLoader.loadAvailableTools(),
                SkillLoader.loadAvailableAgents(PLUGIN_ID),
                SkillLoader.loadAvailableCapabilities());

        ctx.memory.add(SystemMessage.from(identity));
    }

    // ── Logging ───────────────────────────────────────────────────────────────

    static void logState(String id, State state, String detail) {
        System.out.printf("[%s][%s] %-11s | %s%n", PLUGIN_ID, id, state, detail);

        BufferedWriter out = globalOut;
        if (out != null) {
            try {
                ObjectNode node = Event.MAPPER.createObjectNode();
                node.put("agentId",   PLUGIN_ID);
                node.put("missionId", id);
                node.put("state",     state.name());
                node.put("detail",    detail);
                publish(Event.of("agent.log", Event.MAPPER.writeValueAsString(node), PLUGIN_ID), out);
            } catch (Exception ignored) {}
        }
    }

    // ── Error handling ────────────────────────────────────────────────────────

    static void handleFatalError(MissionContext ctx, Exception e, BufferedWriter out) {
        try {
            logState(ctx.id, State.IDLE, "FATAL: " + e.getMessage());
            String replyType = ctx.originEvent.replyTo() != null
                    ? ctx.originEvent.replyTo() : "chat.response";
            publish(Event.reply(ctx.originEvent, replyType, "Error: " + e.getMessage(), PLUGIN_ID), out);
            activeMissions.remove(ctx.id);
        } catch (Exception ignored) {}
    }

    // ── Error detection ───────────────────────────────────────────────────────

    private static boolean isToolError(String payload) {
        if (payload == null || payload.isBlank()) return false;
        try { return "error".equals(Event.MAPPER.readTree(payload).path("status").asText()); }
        catch (Exception e) { return false; }
    }

    // ── JSON validation helper ────────────────────────────────────────────────

    /**
     * Parses json and checks that every required field is present.
     * On any failure: logs the error, injects an ERROR message into ctx.memory
     * so the LLM can self-correct, sets ctx.state = PLANNING, and returns null.
     * On success: returns the parsed JsonNode so the caller can proceed.
     */
    static JsonNode validateJson(MissionContext ctx, String label,
                                  String json, String... required) {
        JsonNode node;
        try {
            node = Event.MAPPER.readTree(json);
        } catch (Exception parseEx) {
            String err = label + " JSON malformed: " + parseEx.getMessage() + ". Got: " + json;
            logState(ctx.id, ctx.state, "Validation failed: " + err);
            ctx.memory.add(UserMessage.from("ERROR: " + err + ". Rewrite [" + label + "] with valid JSON."));
            ctx.state = State.PLANNING;
            return null;
        }
        for (String field : required) {
            if (!node.has(field)) {
                String err = label + " JSON missing required field '" + field + "'. Got: " + json;
                logState(ctx.id, ctx.state, "Validation failed: " + err);
                ctx.memory.add(UserMessage.from("ERROR: " + err + ". '" + field + "' is required."));
                ctx.state = State.PLANNING;
                return null;
            }
        }
        return node;
    }

    // ── Publish — delegates to BasePlugin ────────────────────────────────────

    static void publish(Event e, BufferedWriter out) throws Exception {
        BasePlugin.publish(e, out);
    }
}
