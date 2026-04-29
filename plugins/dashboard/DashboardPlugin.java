///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * DashboardPlugin — real-time MK5 monitoring via HTTP + Server-Sent Events.
 * Open http://localhost:8080 in any browser after starting the system.
 */
public class DashboardPlugin {

    private static final String SOCKET = Event.DEFAULT_SOCKET;
    private static final int    PORT   = 8080;

    // ── Metrics ───────────────────────────────────────────────────────────────

    private static final long START_TIME = System.currentTimeMillis();
    private static final AtomicLong totalEvents  = new AtomicLong();
    private static final AtomicLong errorCount   = new AtomicLong();
    private static final AtomicReference<String> lastActivity = new AtomicReference<>("Waiting for events...");

    private static final ConcurrentHashMap<String, AtomicLong> toolCounts     = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long>       activeSessions = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long>       promptTimes    = new ConcurrentHashMap<>();
    private static final ConcurrentLinkedDeque<Long>           eventTimes     = new ConcurrentLinkedDeque<>();
    private static final List<Long>                            latencySamples = Collections.synchronizedList(new ArrayList<>());

    // Live event log (kernel events)
    private static final Deque<ObjectNode> liveLog   = new ArrayDeque<>();

    // Agent activity: current state per agent + rolling activity log
    private static final ConcurrentHashMap<String, ObjectNode> agentStates  = new ConcurrentHashMap<>();
    private static final Deque<ObjectNode>                     agentLog     = new ArrayDeque<>();

    // Active DAG states
    private static final ConcurrentHashMap<String, ObjectNode> activeDags   = new ConcurrentHashMap<>();

    // Plugin / kernel activity: last event type per plugin source
    private static final ConcurrentHashMap<String, ObjectNode> pluginStates = new ConcurrentHashMap<>();

    // ── SSE clients ───────────────────────────────────────────────────────────

    private static final CopyOnWriteArrayList<PrintWriter> sseClients = new CopyOnWriteArrayList<>();

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        System.out.println("[DASHBOARD] Starting on http://localhost:" + PORT);
        startHttpServer();
        startMetricsBroadcast();

        BasePlugin.run("plugin.json", SOCKET, (json, out) ->
                processEvent(Event.MAPPER.readValue(json, Event.class)));
    }

    // ── Event processing ──────────────────────────────────────────────────────

    private static void processEvent(Event ev) throws Exception {
        totalEvents.incrementAndGet();
        eventTimes.addLast(System.currentTimeMillis());

        if (ev.sessionId() != null)
            activeSessions.put(ev.sessionId(), System.currentTimeMillis());

        // Agent.log events handled separately (not shown in general live log)
        if ("agent.log".equals(ev.type())) {
            processAgentLog(ev);
            return;
        }

        // plugin.register events handled separately (not shown in general live log)
        if ("plugin.register".equals(ev.type())) {
            processPluginRegister(ev);
            return;
        }

        // workflow.dag.state events handled separately (not shown in general live log)
        if ("workflow.dag.state".equals(ev.type())) {
            processDagState(ev);
            return;
        }

        trackPluginActivity(ev);

        switch (ev.type()) {
            case "tool.invoke" -> {
                try {
                    var node = Event.MAPPER.readTree(ev.payload());
                    String tool = node.has("tool") ? node.get("tool").asText() : "unknown";
                    toolCounts.computeIfAbsent(tool, k -> new AtomicLong()).incrementAndGet();
                    lastActivity.set("Tool invoked: " + tool);
                } catch (Exception ignored) {}
            }
            case "tool.result" -> {
                String p = ev.payload() != null ? ev.payload() : "";
                if (p.startsWith("TOOL_NOT_FOUND"))       { errorCount.incrementAndGet(); lastActivity.set("Tool not found"); }
                else if (p.startsWith("TOOL_COMPILE_ERROR"))    { errorCount.incrementAndGet(); lastActivity.set("Tool compile error"); }
                else if (p.startsWith("TOOL_DEPENDENCY_ERROR")) { errorCount.incrementAndGet(); lastActivity.set("Tool dependency error"); }
                else if (p.startsWith("TOOL_RUNTIME_ERROR"))    { errorCount.incrementAndGet(); lastActivity.set("Tool runtime error"); }
                else if (p.startsWith("TOOL_TIMEOUT"))          { errorCount.incrementAndGet(); lastActivity.set("Tool timeout"); }
                else if (p.startsWith("TOOL_ERROR"))            { errorCount.incrementAndGet(); lastActivity.set("Tool error"); }
            }
            case "chat.prompt" -> {
                if (ev.sessionId() != null)
                    promptTimes.put(ev.sessionId(), System.currentTimeMillis());
                lastActivity.set("User: " + truncate(ev.payload(), 60));

                // Clear live logs and cards for new mission
                synchronized (liveLog) { liveLog.clear(); }
                synchronized (agentLog) { agentLog.clear(); }
                agentStates.clear();
                pluginStates.clear();
                activeDags.clear();

                try {
                    ObjectNode clearMsg = Event.MAPPER.createObjectNode();
                    clearMsg.put("kind", "clearMission");
                    broadcast(Event.MAPPER.writeValueAsString(clearMsg));
                } catch (Exception ignored) {}
            }
            case "chat.response" -> {
                if (ev.sessionId() != null) {
                    Long t0 = promptTimes.remove(ev.sessionId());
                    if (t0 != null) {
                        long ms = System.currentTimeMillis() - t0;
                        synchronized (latencySamples) {
                            latencySamples.add(ms);
                            if (latencySamples.size() > 10) latencySamples.remove(0);
                        }
                    }
                }
                lastActivity.set("Response sent to user");
            }
            case "orchestration.request" -> lastActivity.set("Task delegated to Orchestrator");
            case "orchestration.result"  -> lastActivity.set("Orchestration complete");
            case "coder.task"            -> lastActivity.set("Coder: creating tool...");
            case "tester.task"           -> lastActivity.set("Tester: running tests...");
            case "agent.result"          -> lastActivity.set("Agent task complete ← " + truncate(ev.source(), 20));
            case "workflow.invoke"       -> lastActivity.set("Workflow started");
            case "workflow.result"       -> lastActivity.set("Workflow complete");
            case "workflow.error"        -> { errorCount.incrementAndGet(); lastActivity.set("Workflow error"); }
            case "kernel.error"          -> { errorCount.incrementAndGet(); lastActivity.set("Kernel error: " + truncate(ev.payload(), 50)); }
        }

        // Add to general live event log
        ObjectNode entry = Event.MAPPER.createObjectNode();
        entry.put("type",    ev.type());
        entry.put("source",  ev.source()  != null ? ev.source()  : "");
        entry.put("payload", truncate(ev.payload() != null ? ev.payload() : "", 100));
        entry.put("session", ev.sessionId()     != null ? ev.sessionId().substring(0, 8)     : "");
        entry.put("corr",    ev.correlationId() != null ? ev.correlationId().substring(0, 8) : "");
        entry.put("ts", System.currentTimeMillis());
        synchronized (liveLog) {
            liveLog.addLast(entry);
            if (liveLog.size() > 60) liveLog.removeFirst();
        }

        // Broadcast individual event to browser
        ObjectNode msg = Event.MAPPER.createObjectNode();
        msg.put("kind", "event");
        msg.set("data", entry);
        broadcast(Event.MAPPER.writeValueAsString(msg));
    }

    private static void processAgentLog(Event ev) {
        try {
            JsonNode d = Event.MAPPER.readTree(ev.payload());
            String agentId   = d.path("agentId").asText();
            String missionId = d.path("missionId").asText();
            String state     = d.path("state").asText();
            String detail    = d.path("detail").asText();
            long   ts        = System.currentTimeMillis();

            // Update per-agent current state
            ObjectNode stateNode = Event.MAPPER.createObjectNode();
            stateNode.put("agentId",   agentId);
            stateNode.put("missionId", missionId);
            stateNode.put("state",     state);
            stateNode.put("detail",    truncate(detail, 80));
            stateNode.put("ts",        ts);
            agentStates.put(agentId, stateNode);

            // Add to rolling agent log
            synchronized (agentLog) {
                agentLog.addLast(stateNode.deepCopy());
                if (agentLog.size() > 120) agentLog.removeFirst();
            }

            // Broadcast immediately to connected browsers
            ObjectNode msg = Event.MAPPER.createObjectNode();
            msg.put("kind", "agentEvent");
            msg.set("data", stateNode);
            broadcast(Event.MAPPER.writeValueAsString(msg));

        } catch (Exception ignored) {}
    }

    private static void processDagState(Event ev) {
        try {
            JsonNode d = Event.MAPPER.readTree(ev.payload());
            String missionId = d.path("missionId").asText();
            if (missionId == null || missionId.isBlank()) return;

            ObjectNode stateNode = (ObjectNode) d;
            stateNode.put("ts", System.currentTimeMillis());
            activeDags.put(missionId, stateNode);

            // Broadcast immediately to connected browsers
            ObjectNode msg = Event.MAPPER.createObjectNode();
            msg.put("kind", "dagState");
            msg.set("data", stateNode);
            broadcast(Event.MAPPER.writeValueAsString(msg));
        } catch (Exception ignored) {}
    }

    private static void processPluginRegister(Event ev) {
        try {
            JsonNode cfg      = Event.MAPPER.readTree(ev.payload());
            String   pluginId = cfg.has("id") ? cfg.get("id").asText()
                                              : (ev.source() != null ? ev.source() : "unknown");
            ObjectNode ps = Event.MAPPER.createObjectNode();
            ps.put("pluginId",    pluginId);
            ps.put("lastEvent",   "registered");
            ps.put("ts",          System.currentTimeMillis());
            ps.put("eventCount",  0L);
            pluginStates.put(pluginId, ps);
            broadcastPluginState(ps);
        } catch (Exception ignored) {}
    }

    private static void trackPluginActivity(Event ev) {
        String source = ev.source();
        if (source == null || source.isBlank()) return;
        // Skip agent instances — they have their own activity section
        if (source.matches(".*-\\d{10,}")) return;

        ObjectNode existing = pluginStates.get(source);
        long count = existing != null && existing.has("eventCount")
                ? existing.get("eventCount").asLong() + 1 : 1;

        ObjectNode ps = Event.MAPPER.createObjectNode();
        ps.put("pluginId",   source);
        ps.put("lastEvent",  ev.type());
        ps.put("ts",         System.currentTimeMillis());
        ps.put("eventCount", count);
        pluginStates.put(source, ps);
        broadcastPluginState(ps);
    }

    private static void broadcastPluginState(ObjectNode ps) {
        try {
            ObjectNode msg = Event.MAPPER.createObjectNode();
            msg.put("kind", "pluginEvent");
            msg.set("data", ps);
            broadcast(Event.MAPPER.writeValueAsString(msg));
        } catch (Exception ignored) {}
    }

    // ── HTTP server ───────────────────────────────────────────────────────────

    private static void startHttpServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 32);
        server.createContext("/events", DashboardPlugin::serveSSE);
        server.createContext("/",       DashboardPlugin::serveIndex);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    private static void serveIndex(HttpExchange ex) throws IOException {
        byte[] body = HTML.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, body.length);
        try (var out = ex.getResponseBody()) { out.write(body); }
    }

    private static void serveSSE(HttpExchange ex) throws IOException {
        ex.getResponseHeaders().set("Content-Type",  "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection",    "keep-alive");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, 0);

        var pw = new PrintWriter(new OutputStreamWriter(ex.getResponseBody()));
        sseClients.add(pw);

        try {
            synchronized (pw) {
                pw.print("data: " + Event.MAPPER.writeValueAsString(buildStats()) + "\n\n");
                pw.flush();
            }
        } catch (Exception ignored) {}

        while (true) {
            try {
                Thread.sleep(15_000);
                synchronized (pw) {
                    pw.print(": ping\n\n");
                    pw.flush();
                    if (pw.checkError()) break;
                }
            } catch (InterruptedException e) { break; }
        }
        sseClients.remove(pw);
    }

    // ── Metrics broadcast ─────────────────────────────────────────────────────

    private static void startMetricsBroadcast() {
        Thread.ofVirtual().start(() -> {
            while (true) {
                try {
                    Thread.sleep(1_000);
                    pruneOldData();
                    broadcast(Event.MAPPER.writeValueAsString(buildStats()));
                } catch (Exception ignored) {}
            }
        });
    }

    private static void pruneOldData() {
        long cut60s = System.currentTimeMillis() - 60_000;
        while (!eventTimes.isEmpty() && eventTimes.peekFirst() < cut60s)
            eventTimes.pollFirst();
        long cut5m = System.currentTimeMillis() - 300_000;
        activeSessions.entrySet().removeIf(e -> e.getValue() < cut5m);
    }

    private static ObjectNode buildStats() {
        ObjectNode s = Event.MAPPER.createObjectNode();
        s.put("kind",           "stats");
        s.put("uptime",         System.currentTimeMillis() - START_TIME);
        s.put("totalEvents",    totalEvents.get());
        s.put("errorCount",     errorCount.get());
        s.put("activeAgents",   agentStates.size());
        s.put("loadedPlugins",  pluginStates.size());
        s.put("lastActivity",   lastActivity.get());

        // Events/sec sliding window
        long now = System.currentTimeMillis();
        int[] buckets = new int[60];
        for (Long ts : eventTimes) {
            int age = (int) ((now - ts) / 1000);
            if (age < 60) buckets[age]++;
        }
        ArrayNode eps = Event.MAPPER.createArrayNode();
        for (int i = 59; i >= 0; i--) eps.add(buckets[i]);
        s.set("eventsPerSec", eps);

        // Tool counts
        ObjectNode tools = Event.MAPPER.createObjectNode();
        toolCounts.forEach((k, v) -> tools.put(k, v.get()));
        s.set("toolCounts", tools);

        // Latency
        synchronized (latencySamples) {
            ArrayNode lat = Event.MAPPER.createArrayNode();
            latencySamples.forEach(lat::add);
            s.set("latencySamples", lat);
            s.put("avgLatency", (long) latencySamples.stream()
                    .mapToLong(Long::longValue).average().orElse(0));
        }

        // Live event log snapshot (for page load)
        synchronized (liveLog) {
            ArrayNode log = Event.MAPPER.createArrayNode();
            liveLog.forEach(log::add);
            s.set("liveLog", log);
        }

        // Agent states (current per agent)
        ArrayNode agents = Event.MAPPER.createArrayNode();
        agentStates.values().forEach(agents::add);
        s.set("agentStates", agents);

        // Agent activity log snapshot
        synchronized (agentLog) {
            ArrayNode alog = Event.MAPPER.createArrayNode();
            agentLog.forEach(alog::add);
            s.set("agentLog", alog);
        }

        // DAG states
        ArrayNode dags = Event.MAPPER.createArrayNode();
        activeDags.values().forEach(dags::add);
        s.set("dagStates", dags);

        // Plugin / kernel states
        ArrayNode plugins = Event.MAPPER.createArrayNode();
        pluginStates.values().forEach(plugins::add);
        s.set("pluginStates", plugins);

        return s;
    }

    private static void broadcast(String data) {
        String line = "data: " + data + "\n\n";
        List<PrintWriter> dead = new ArrayList<>();
        for (PrintWriter w : sseClients) {
            synchronized (w) {
                w.print(line);
                w.flush();
                if (w.checkError()) dead.add(w);
            }
        }
        sseClients.removeAll(dead);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s == null ? "" : s;
        return s.substring(0, max) + "…";
    }

    // ── Embedded HTML ─────────────────────────────────────────────────────────

     private static final String HTML = """
<!DOCTYPE html>
<html lang='en'>
<head>
<meta charset='UTF-8'>
<meta name='viewport' content='width=device-width, initial-scale=1'>
<title>MK5 Dashboard</title>
<script src='https://cdn.jsdelivr.net/npm/chart.js@4.4.0/dist/chart.umd.min.js'></script>
<style>
  *, *::before, *::after { box-sizing: border-box; margin: 0; padding: 0; }
  body {
    background: #0f172a; color: #e2e8f0;
    font-family: 'Segoe UI', system-ui, -apple-system, sans-serif;
    min-height: 100vh; padding: 24px; line-height: 1.5;
  }
  header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 20px; }
  header h1 { font-size: 1.4rem; font-weight: 700; color: #818cf8; letter-spacing: -0.02em; }
  header h1 span { color: #475569; font-weight: 400; }
  .pill { display: flex; align-items: center; gap: 6px; font-size: 0.8rem; padding: 5px 14px;
          border-radius: 99px; background: #1e293b; border: 1px solid #334155; transition: all 0.3s; }
  .dot { width: 8px; height: 8px; border-radius: 50%; background: #475569; transition: background 0.3s; }
  .pill.online .dot  { background: #34d399; box-shadow: 0 0 8px #34d39960; }
  .pill.online       { color: #34d399; border-color: #34d39940; }
  .pill.offline .dot { background: #f87171; }
  .pill.offline      { color: #f87171; }
  
  .activity-banner { background: #1e293b; border-radius: 8px; padding: 12px 16px; font-size: 0.9rem;
                  color: #cbd5e1; border-left: 4px solid #818cf8; margin-bottom: 16px;
                  display: flex; align-items: center; word-break: break-word; font-weight: 500; }
  .activity-label { color: #64748b; font-size: 0.75rem; text-transform: uppercase; letter-spacing: 0.08em; margin-right: 12px; font-weight: 700; }
  
  .grid-6 { display: grid; grid-template-columns: repeat(6, 1fr); gap: 16px; margin-bottom: 16px; }
  .grid-3 { display: grid; grid-template-columns: repeat(3, 1fr); gap: 16px; margin-bottom: 16px; }
  
  .card { background: #1e293b; border-radius: 12px; padding: 16px; border: 1px solid #334155; margin-bottom: 16px; }
  .card-title { font-size: 0.7rem; font-weight: 600; color: #64748b; text-transform: uppercase;
                letter-spacing: 0.08em; margin-bottom: 10px; }
  .stat-val { font-size: 1.8rem; font-weight: 700; color: #f1f5f9; line-height: 1; }
  .stat-sub { font-size: 0.7rem; color: #64748b; margin-top: 4px; }
  
  .c-indigo .stat-val { color: #818cf8; }
  .c-green  .stat-val { color: #34d399; }
  .c-yellow .stat-val { color: #fbbf24; }
  .c-red    .stat-val { color: #f87171; }
  .c-cyan   .stat-val { color: #22d3ee; }
  .c-purple .stat-val { color: #c084fc; }
  
  canvas { max-height: 160px; width: 100% !important; }
  .empty-state { display: flex; align-items: center; justify-content: center; height: 100px;
                 color: #475569; font-size: 0.85rem; }
  .log-wrap { overflow-x: auto; }
  table { width: 100%; border-collapse: collapse; font-size: 0.78rem; }
  th { text-align: left; padding: 8px 10px; color: #64748b; border-bottom: 1px solid #334155;
       font-weight: 600; font-size: 0.7rem; text-transform: uppercase; letter-spacing: 0.06em; }
  td { padding: 7px 10px; border-bottom: 1px solid #1e293b; vertical-align: top; }
  tr:hover td { background: #243044; }
  .badge { display: inline-block; padding: 2px 8px; border-radius: 5px; font-size: 0.7rem;
           font-weight: 700; white-space: nowrap; }
  .b-prompt    { background: #1e3a5f44; color: #60a5fa; border: 1px solid #1e3a5f; }
  .b-response  { background: #1e3a2f44; color: #34d399; border: 1px solid #1e3a2f; }
  .b-tinvoke   { background: #3a2e1e44; color: #fbbf24; border: 1px solid #3a2e1e; }
  .b-tresult   { background: #2d2e1e44; color: #a3a300; border: 1px solid #2d2e1e; }
  .b-workflow  { background: #2e1e3a44; color: #a78bfa; border: 1px solid #2e1e3a; }
  .b-error     { background: #3a1e1e44; color: #f87171; border: 1px solid #3a1e1e; }
  .b-orch      { background: #1a3a3a44; color: #22d3ee; border: 1px solid #1a3a3a; }
  .b-agent     { background: #2a1e3a44; color: #c084fc; border: 1px solid #2a1e3a; }
  .b-default   { background: #33415544; color: #94a3b8; border: 1px solid #334155; }
  .src  { color: #94a3b8; white-space: nowrap; }
  .sess { color: #475569; font-family: monospace; font-size: 0.7rem; }
  .pay  { color: #cbd5e1; max-width: 380px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .ts   { color: #475569; white-space: nowrap; font-family: monospace; font-size: 0.7rem; }
  
  /* Workflow DAG cards */
  .dag-cards { display: flex; flex-direction: column; gap: 12px; margin-bottom: 16px; }
  .dag-card { background: #0f172a; border-radius: 8px; padding: 12px 16px; border: 1px solid #334155; }
  .dag-header { display: flex; justify-content: space-between; margin-bottom: 12px; }
  .dag-mission { font-size: 0.75rem; font-family: monospace; color: #94a3b8; }
  .dag-tasks { display: flex; gap: 8px; flex-wrap: wrap; }
  .dag-task {
    background: #1e293b; border: 1px solid #334155; border-radius: 6px;
    padding: 8px 12px; display: flex; flex-direction: column; gap: 4px; min-width: 120px;
  }
  .dt-id { font-size: 0.65rem; font-weight: 700; color: #64748b; text-transform: uppercase; }
  .dt-cap { font-size: 0.8rem; color: #cbd5e1; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 160px; }
  .dt-deps { font-size: 0.6rem; color: #475569; }
  .dt-s-PENDING  { border-color: #334155; }
  .dt-s-RUNNING  { border-color: #60a5fa; box-shadow: 0 0 8px #60a5fa20; }
  .dt-s-DONE     { border-color: #34d399; }
  .dt-s-FAILED   { border-color: #f87171; }
  .ds-PENDING  { color: #94a3b8; }
  .ds-RUNNING  { color: #60a5fa; }
  .ds-DONE     { color: #34d399; }
  .ds-FAILED   { color: #f87171; }

  /* Agent cards */
  .agent-cards { display: flex; gap: 12px; flex-wrap: wrap; margin-bottom: 16px; }
  .agent-card {
    background: #0f172a; border-radius: 8px; padding: 10px 14px;
    border: 1px solid #334155; min-width: 160px; flex: 1;
    transition: border-color 0.3s;
  }
  .agent-card .agent-name { font-size: 0.7rem; font-weight: 700; color: #94a3b8;
                            text-transform: uppercase; letter-spacing: 0.08em; margin-bottom: 4px; }
  .agent-card .agent-state { font-size: 0.95rem; font-weight: 700; margin-bottom: 4px; }
  .agent-card .agent-detail { font-size: 0.7rem; color: #64748b; overflow: hidden;
                              text-overflow: ellipsis; white-space: nowrap; }
  /* State colors */
  .s-PLANNING    { color: #67e8f9; }
  .s-DISPATCHING { color: #fbbf24; }
  .s-DELEGATING  { color: #60a5fa; }
  .s-TASKING     { color: #60a5fa; }
  .s-AWAITING    { color: #94a3b8; }
  .s-EVALUATING  { color: #c084fc; }
  .s-FINALIZING  { color: #34d399; }
  .s-IDLE        { color: #475569; }
  /* State border on card */
  .b-PLANNING    { border-color: #67e8f940; }
  .b-DISPATCHING { border-color: #fbbf2440; }
  .b-DELEGATING  { border-color: #60a5fa40; }
  .b-TASKING     { border-color: #60a5fa40; }
  .b-AWAITING    { border-color: #33415580; }
  .b-EVALUATING  { border-color: #c084fc40; }
  .b-FINALIZING  { border-color: #34d39940; }
  /* Agent log badges */
  .as-PLANNING    { background: #67e8f910; color: #67e8f9; border: 1px solid #67e8f930; }
  .as-DISPATCHING { background: #fbbf2410; color: #fbbf24; border: 1px solid #fbbf2430; }
  .as-DELEGATING  { background: #60a5fa10; color: #60a5fa; border: 1px solid #60a5fa30; }
  .as-TASKING     { background: #60a5fa10; color: #60a5fa; border: 1px solid #60a5fa30; }
  .as-AWAITING    { background: #33415530; color: #94a3b8; border: 1px solid #33415550; }
  .as-EVALUATING  { background: #c084fc10; color: #c084fc; border: 1px solid #c084fc30; }
  .as-FINALIZING  { background: #34d39910; color: #34d399; border: 1px solid #34d39930; }
  .as-IDLE        { background: #1e293b;   color: #475569; border: 1px solid #334155; }
  /* Scrollable table container — sticky header, 6 rows visible */
  .table-scroll { height: 200px; overflow-y: auto; border-radius: 6px; }
  .table-scroll thead th { position: sticky; top: 0; background: #1e293b; z-index: 1; }
  /* Plugin / kernel cards */
  .plugin-cards { display: flex; gap: 10px; flex-wrap: wrap; margin-bottom: 16px; }
  .plugin-card {
    background: #0f172a; border-radius: 8px; padding: 10px 14px;
    border: 1px solid #334155; min-width: 140px; flex: 1;
    transition: border-color 0.4s, box-shadow 0.4s;
  }
  .plugin-card .pc-name { font-size: 0.7rem; font-weight: 700; color: #94a3b8;
                          text-transform: uppercase; letter-spacing: 0.08em; margin-bottom: 4px; }
  .plugin-card .pc-event { font-size: 0.8rem; margin-bottom: 4px; min-height: 20px; }
  .plugin-card .pc-meta  { display: flex; justify-content: space-between;
                           font-size: 0.65rem; color: #475569; font-family: monospace; }
  .pc-active { border-color: #22d3ee60; box-shadow: 0 0 10px #22d3ee18; }
  .pc-recent { border-color: #818cf840; }
  .pc-idle   { border-color: #33415560; }
  @media (max-width: 1024px) { .grid-6 { grid-template-columns: repeat(3, 1fr); } }
  @media (max-width: 768px) {
    .grid-6 { grid-template-columns: repeat(2, 1fr); }
    .grid-3 { grid-template-columns: 1fr; }
  }
</style>
</head>
<body>

<header>
  <h1>⬡ MK5 <span>Dashboard</span></h1>
  <div class='pill offline' id='status-pill'>
    <span class='dot'></span>
    <span id='status-txt'>Connecting...</span>
  </div>
</header>

<!-- Last Activity Banner -->
<div class='activity-banner'>
  <span class='activity-label'>Latest Event</span>
  <span id='activity-txt'>Waiting for system...</span>
</div>

<!-- Stat cards -->
<div class='grid-6'>
  <div class='card c-indigo'>
    <div class='card-title'>Uptime</div>
    <div class='stat-val' id='s-uptime'>0m 0s</div>
    <div class='stat-sub'>running</div>
  </div>
  <div class='card c-cyan'>
    <div class='card-title'>Loaded Plugins</div>
    <div class='stat-val' id='s-plugins'>0</div>
    <div class='stat-sub'>connected</div>
  </div>
  <div class='card c-purple'>
    <div class='card-title'>Active Agents</div>
    <div class='stat-val' id='s-agents'>0</div>
    <div class='stat-sub'>handling requests</div>
  </div>
  <div class='card c-green'>
    <div class='card-title'>Total Events</div>
    <div class='stat-val' id='s-total'>0</div>
    <div class='stat-sub'>since startup</div>
  </div>
  <div class='card c-yellow'>
    <div class='card-title'>Avg Latency</div>
    <div class='stat-val' id='s-latency'>—</div>
    <div class='stat-sub'>response time</div>
  </div>
  <div class='card c-red'>
    <div class='card-title'>Errors</div>
    <div class='stat-val' id='s-errors'>0</div>
    <div class='stat-sub'>anomalies</div>
  </div>
</div>

<!-- Charts row -->
<div class='grid-3'>
  <div class='card'>
    <div class='card-title'>Events / second (60s)</div>
    <canvas id='chart-events'></canvas>
  </div>
  <div class='card'>
    <div class='card-title'>Tool Usage</div>
    <canvas id='chart-tools' style='display:none'></canvas>
    <div class='empty-state' id='no-tools'>No tools used</div>
  </div>
  <div class='card'>
    <div class='card-title'>Response Latency (ms)</div>
    <canvas id='chart-latency' style='display:none'></canvas>
    <div class='empty-state' id='no-latency'>No responses</div>
  </div>
</div>

<!-- Active Workflows -->
<div class='card'>
  <div class='card-title'>Active Workflows</div>
  <div class='dag-cards' id='dag-cards'>
    <div class='empty-state' id='no-dags'>No active workflows</div>
  </div>
</div>

<!-- Live Agent Activity -->
<div class='card'>
  <div class='card-title'>Live Agent Activity</div>
  <div class='agent-cards' id='agent-cards'></div>
  <div class='log-wrap'>
    <div class='table-scroll'>
      <table>
        <thead>
          <tr>
            <th>Time</th>
            <th>Agent</th>
            <th>State</th>
            <th>Mission</th>
            <th>Detail</th>
          </tr>
        </thead>
        <tbody id='agent-log-body'></tbody>
      </table>
    </div>
  </div>
</div>

<!-- Live Event Log -->
<div class='card'>
  <div class='card-title'>Live Event Log</div>
  <div class='plugin-cards' id='plugin-cards'></div>
  <div class='log-wrap'>
    <div class='table-scroll'>
      <table>
        <thead>
          <tr>
            <th>Time</th>
            <th>Type</th>
            <th>Source</th>
            <th>Session</th>
            <th>Corr</th>
            <th>Payload</th>
          </tr>
        </thead>
        <tbody id='log-body'></tbody>
      </table>
    </div>
  </div>
</div>

<script>
Chart.defaults.color = '#64748b';
Chart.defaults.borderColor = '#334155';
const gridOpts = {
  x: { ticks: { color: '#64748b', maxTicksLimit: 6 }, grid: { color: '#1e293b' } },
  y: { ticks: { color: '#64748b' }, grid: { color: '#1e293b' }, beginAtZero: true }
};

const eventsChart = new Chart(document.getElementById('chart-events'), {
  type: 'line',
  data: {
    labels: Array.from({length: 60}, (_, i) => i === 0 ? '60s' : i === 29 ? '30s' : i === 59 ? 'now' : ''),
    datasets: [{ data: new Array(60).fill(0), borderColor: '#818cf8',
      backgroundColor: 'rgba(129,140,248,0.08)', fill: true, tension: 0.4,
      pointRadius: 0, borderWidth: 2 }]
  },
  options: { animation: false, plugins: { legend: { display: false } }, scales: gridOpts }
});

const toolsChart = new Chart(document.getElementById('chart-tools'), {
  type: 'doughnut',
  data: { labels: [], datasets: [{ data: [],
    backgroundColor: ['#818cf8','#34d399','#fbbf24','#f87171','#60a5fa','#a78bfa','#fb923c'],
    borderWidth: 0, hoverOffset: 6 }] },
  options: { animation: { duration: 500 },
    plugins: { legend: { position: 'bottom', labels: { color: '#94a3b8', boxWidth: 10, padding: 12 } } },
    cutout: '62%' }
});

const latencyChart = new Chart(document.getElementById('chart-latency'), {
  type: 'bar',
  data: { labels: [], datasets: [{ data: [], backgroundColor: 'rgba(251,191,36,0.6)',
    borderColor: '#fbbf24', borderWidth: 1, borderRadius: 4 }] },
  options: { animation: false, plugins: { legend: { display: false } }, scales: gridOpts }
});

// ── SSE ───────────────────────────────────────────────────────────────────────
const pill = document.getElementById('status-pill');
const pillTxt = document.getElementById('status-txt');

function connect() {
  const es = new EventSource('/events');
  es.onopen = () => { pill.className = 'pill online'; pillTxt.textContent = 'Connected'; };
  es.onmessage = (e) => {
    const msg = JSON.parse(e.data);
    if      (msg.kind === 'stats')        applyStats(msg);
    else if (msg.kind === 'event')        prependLog(msg.data);
    else if (msg.kind === 'agentEvent')   prependAgentLog(msg.data);
    else if (msg.kind === 'pluginEvent')  updatePluginCard(msg.data);
    else if (msg.kind === 'dagState')     updateDagCard(msg.data);
    else if (msg.kind === 'clearMission') clearMissionBoxes();
  };
  es.onerror = () => {
    pill.className = 'pill offline'; pillTxt.textContent = 'Reconnecting...';
    es.close(); setTimeout(connect, 3000);
  };
}
connect();

function clearMissionBoxes() {
  document.getElementById('log-body').innerHTML = '';
  document.getElementById('agent-log-body').innerHTML = '';
  document.getElementById('agent-cards').innerHTML = '';
  document.getElementById('plugin-cards').innerHTML = '';
  document.getElementById('dag-cards').innerHTML = '<div class="empty-state" id="no-dags">No active workflows</div>';
  for (let k of Object.keys(agentCardMap)) delete agentCardMap[k];
  for (let k of Object.keys(pluginCardMap)) delete pluginCardMap[k];
  for (let k of Object.keys(dagCardMap)) delete dagCardMap[k];
}

// ── Stats ─────────────────────────────────────────────────────────────────────
let logSeeded = false;
let agentLogSeeded = false;
let agentStatesSeeded = false;
let pluginStatesSeeded = false;

function applyStats(s) {
  document.getElementById('s-total').textContent    = s.totalEvents.toLocaleString();
  document.getElementById('s-plugins').textContent  = s.loadedPlugins;
  document.getElementById('s-agents').textContent   = s.activeAgents;
  document.getElementById('s-errors').textContent   = s.errorCount;
  document.getElementById('s-latency').textContent  =
    s.avgLatency > 0 ? s.avgLatency.toLocaleString() + ' ms' : '—';
  
  const up = Math.floor((s.uptime || 0) / 1000);
  const m = Math.floor(up / 60);
  const sec = up % 60;
  document.getElementById('s-uptime').textContent = m + 'm ' + sec + 's';
  
  document.getElementById('activity-txt').textContent = s.lastActivity || '—';

  if (s.eventsPerSec) { eventsChart.data.datasets[0].data = s.eventsPerSec; eventsChart.update('none'); }

  const names = Object.keys(s.toolCounts || {});
  if (names.length) {
    document.getElementById('no-tools').style.display = 'none';
    document.getElementById('chart-tools').style.display = 'block';
    toolsChart.data.labels = names;
    toolsChart.data.datasets[0].data = Object.values(s.toolCounts);
    toolsChart.update('none');
  }

  if (s.latencySamples && s.latencySamples.length) {
    document.getElementById('no-latency').style.display = 'none';
    document.getElementById('chart-latency').style.display = 'block';
    latencyChart.data.labels = s.latencySamples.map((_, i) => '#' + (i + 1));
    latencyChart.data.datasets[0].data = s.latencySamples;
    latencyChart.update('none');
  }

  if (!logSeeded && s.liveLog && s.liveLog.length) {
    logSeeded = true;
    [...s.liveLog].reverse().forEach(prependLog);
  }

  if (!agentLogSeeded && s.agentLog && s.agentLog.length) {
    agentLogSeeded = true;
    [...s.agentLog].reverse().forEach(prependAgentLog);
  }

  if (!agentStatesSeeded && s.agentStates && s.agentStates.length) {
    agentStatesSeeded = true;
    s.agentStates.forEach(updateAgentCard);
  }

  if (s.dagStates && s.dagStates.length) {
    document.getElementById('no-dags').style.display = 'none';
    s.dagStates.forEach(updateDagCard);
  } else {
    document.getElementById('no-dags').style.display = 'flex';
  }

  if (!pluginStatesSeeded && s.pluginStates && s.pluginStates.length) {
    pluginStatesSeeded = true;
    s.pluginStates.forEach(updatePluginCard);
  }
}

// ── Event log ────────────────────────────────────────────────────────────────
function badgeClass(type) {
  if (type === 'chat.prompt')    return 'b-prompt';
  if (type === 'chat.response')  return 'b-response';
  if (type === 'tool.invoke')    return 'b-tinvoke';
  if (type === 'tool.result')    return 'b-tresult';
  if (type === 'orchestration.request' || type === 'orchestration.result') return 'b-orch';
  if (type === 'coder.task' || type === 'tester.task' || type === 'agent.result') return 'b-agent';
  if (type.indexOf('workflow') >= 0) return 'b-workflow';
  if (type.indexOf('error') >= 0)    return 'b-error';
  return 'b-default';
}

function esc(s) {
  return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');
}

function prependLog(e) {
  const tbody = document.getElementById('log-body');
  const tr = document.createElement('tr');
  const t = new Date(e.ts).toTimeString().substring(0, 8);
  tr.innerHTML =
    '<td class="ts">' + t + '</td>' +
    '<td><span class="badge ' + badgeClass(e.type) + '">' + esc(e.type) + '</span></td>' +
    '<td class="src">' + esc(e.source) + '</td>' +
    '<td class="sess">' + esc(e.session) + '</td>' +
    '<td class="sess">' + esc(e.corr || '') + '</td>' +
    '<td class="pay">' + esc(e.payload) + '</td>';
  tbody.insertBefore(tr, tbody.firstChild);
  while (tbody.children.length > 40) tbody.removeChild(tbody.lastChild);
}

// ── Active Workflows ─────────────────────────────────────────────────────────
const dagCardMap = {};

function updateDagCard(d) {
  document.getElementById('no-dags').style.display = 'none';
  const container = document.getElementById('dag-cards');
  let card = dagCardMap[d.missionId];
  if (!card) {
    card = document.createElement('div');
    card.className = 'dag-card';
    container.appendChild(card);
    dagCardMap[d.missionId] = card;
  }
  
  let tasksHtml = '';
  if (d.tasks) {
    d.tasks.forEach(t => {
      const cap = t.capability || t.tool || 'unknown';
      const deps = (t.dependsOn && t.dependsOn.length) ? 'deps: ' + t.dependsOn.join(',') : '';
      tasksHtml += `
        <div class="dag-task dt-s-${t.state}">
          <div style="display:flex; justify-content:space-between">
            <span class="dt-id">${esc(t.id)}</span>
            <span class="dt-id ds-${t.state}">${esc(t.state)}</span>
          </div>
          <div class="dt-cap" title="${esc(cap)}">${esc(cap)}</div>
          <div class="dt-deps">${esc(deps)}</div>
        </div>
      `;
    });
  }
  
  card.innerHTML = `
    <div class="dag-header">
      <div class="dag-mission">Mission: ${esc(d.missionId)}</div>
    </div>
    <div class="dag-tasks">${tasksHtml}</div>
  `;
}

// ── Agent activity ────────────────────────────────────────────────────────────
const agentCardMap = {};

function updateAgentCard(d) {
  const container = document.getElementById('agent-cards');
  let card = agentCardMap[d.agentId];
  if (!card) {
    card = document.createElement('div');
    card.className = 'agent-card';
    card.innerHTML =
      '<div class="agent-name">' + esc(d.agentId) + '</div>' +
      '<div class="agent-state"></div>' +
      '<div class="agent-detail"></div>';
    container.appendChild(card);
    agentCardMap[d.agentId] = card;
  }
  // Remove old border state class
  card.className = card.className.replace(/\\bb-\\w+/g, '').trim();
  card.classList.add('b-' + (d.state || 'IDLE'));

  card.querySelector('.agent-state').innerHTML =
    '<span class="s-' + esc(d.state) + '">' + esc(d.state || 'IDLE') + '</span>';
  card.querySelector('.agent-detail').textContent = d.detail || '';
}

function prependAgentLog(d) {
  updateAgentCard(d);
  const tbody = document.getElementById('agent-log-body');
  const tr = document.createElement('tr');
  const t = new Date(d.ts).toTimeString().substring(0, 8);
  tr.innerHTML =
    '<td class="ts">' + t + '</td>' +
    '<td class="src">' + esc(d.agentId) + '</td>' +
    '<td><span class="badge as-' + esc(d.state) + '">' + esc(d.state) + '</span></td>' +
    '<td class="sess">' + esc(d.missionId || '') + '</td>' +
    '<td class="pay">' + esc(d.detail || '') + '</td>';
  tbody.insertBefore(tr, tbody.firstChild);
  while (tbody.children.length > 60) tbody.removeChild(tbody.lastChild);
}

// ── Plugin / kernel cards ─────────────────────────────────────────────────────
const pluginCardMap = {};

function updatePluginCard(d) {
  const container = document.getElementById('plugin-cards');
  let card = pluginCardMap[d.pluginId];
  if (!card) {
    card = document.createElement('div');
    card.className = 'plugin-card pc-idle';
    card.innerHTML =
      '<div class="pc-name">' + esc(d.pluginId) + '</div>' +
      '<div class="pc-event"></div>' +
      '<div class="pc-meta"><span class="pc-count"></span><span class="pc-age"></span></div>';
    container.appendChild(card);
    pluginCardMap[d.pluginId] = card;
  }
  card.dataset.ts    = d.ts;
  card.dataset.count = d.eventCount || 0;
  card.querySelector('.pc-event').innerHTML =
    '<span class="badge ' + badgeClass(d.lastEvent) + '">' + esc(d.lastEvent) + '</span>';
  card.querySelector('.pc-count').textContent = (d.eventCount || 0) + ' events';
  refreshPluginAges();
}

function refreshPluginAges() {
  const now = Date.now();
  for (const card of Object.values(pluginCardMap)) {
    const age = now - parseInt(card.dataset.ts || 0);
    const ageStr = age < 5000 ? 'now'
                 : age < 60000 ? Math.floor(age / 1000) + 's ago'
                 : Math.floor(age / 60000) + 'm ago';
    const el = card.querySelector('.pc-age');
    if (el) el.textContent = ageStr;
    card.className = 'plugin-card ' + (age < 8000 ? 'pc-active' : age < 60000 ? 'pc-recent' : 'pc-idle');
  }
}

setInterval(refreshPluginAges, 4000);
</script>
</body>
</html>
""";
}
