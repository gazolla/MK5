///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class LoggerPlugin {

    private static final String SOCKET   = Event.DEFAULT_SOCKET;
    private static final Path   LOG_FILE = Path.of("../../logs/system.log");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    public static void main(String[] args) throws Exception {
        System.out.println("[LOGGER] Starting...");
        BasePlugin.runSync("plugin.json", SOCKET, (json, out) -> log(json));
    }

    private static void log(String eventJson) {
        try {
            Event ev   = Event.MAPPER.readValue(eventJson, Event.class);
            String ts  = LocalDateTime.now().format(FMT);
            String entry = format(ts, ev);
            Files.writeString(LOG_FILE, entry + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception e) {
            System.err.println("[LOGGER] Error: " + e.getMessage());
        }
    }

    private static String format(String ts, Event ev) {
        return switch (ev.type()) {

            case "agent.log" -> {
                try {
                    JsonNode d = Event.MAPPER.readTree(ev.payload());
                    String agent   = pad(d.path("agentId").asText(), 13);
                    String mission = d.path("missionId").asText();
                    String state   = pad(d.path("state").asText(), 11);
                    String detail  = d.path("detail").asText();
                    yield "[%s] AGENT  [%s][%s] %s | %s".formatted(ts, agent.strip(), mission, state, detail);
                } catch (Exception e) {
                    yield "[%s] agent.log  (parse error) %s".formatted(ts, ev.payload());
                }
            }

            case "chat.prompt" ->
                "[%s] %-28s [session:%s] %s".formatted(
                    ts, "chat.prompt ← " + src(ev),
                    shortId(ev.sessionId()), trunc(ev.payload(), 120));

            case "chat.response" ->
                "[%s] %-28s [session:%s] %s".formatted(
                    ts, "chat.response → user",
                    shortId(ev.sessionId()), trunc(ev.payload(), 120));

            case "tool.invoke" -> {
                try {
                    JsonNode d    = Event.MAPPER.readTree(ev.payload());
                    String tool   = d.path("tool").asText("?");
                    String input  = trunc(d.path("input").asText(""), 80);
                    yield "[%s] %-28s [corr:%s] tool=%s input=%s".formatted(
                        ts, "tool.invoke ← " + src(ev), shortId(ev.correlationId()), tool, input);
                } catch (Exception e) {
                    yield rawLine(ts, ev);
                }
            }

            case "tool.result" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "tool.result → " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "orchestration.request" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "orchestration.request ← " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "orchestration.result" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "orchestration.result → " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "coder.task" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "coder.task ← " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "tester.task" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "tester.task ← " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "agent.result" ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, "agent.result → " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 120));

            case "kernel.error" ->
                "[%s] *** KERNEL ERROR ***        [corr:%s] %s".formatted(
                    ts, shortId(ev.correlationId()), ev.payload());

            case "plugin.register" ->
                "[%s] plugin.register             id=%s".formatted(ts, src(ev));

            default ->
                "[%s] %-28s [corr:%s] %s".formatted(
                    ts, ev.type() + " ← " + src(ev),
                    shortId(ev.correlationId()), trunc(ev.payload(), 100));
        };
    }

    private static String src(Event ev)   { return ev.source() != null ? ev.source() : "?"; }
    private static String shortId(String id) { return id != null && id.length() >= 8 ? id.substring(0, 8) : (id != null ? id : "--------"); }
    private static String pad(String s, int n) { return s.length() >= n ? s : s + " ".repeat(n - s.length()); }
    private static String trunc(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ').replace('\r', ' ');
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
    private static String rawLine(String ts, Event ev) {
        return "[%s] %-22s src=%-15s corr=%-10s payload=%s".formatted(
            ts, ev.type(), src(ev), shortId(ev.correlationId()), trunc(ev.payload(), 80));
    }
}
