///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//SOURCES ../../shared/BasePlugin.java

import com.fasterxml.jackson.databind.JsonNode;

import java.io.BufferedWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * TelegramPlugin — Telegram Bot interface for MK5.
 *
 * Long-polling, no webhook, no extra libraries (pure java.net.http).
 *
 * Required env vars:
 * TELEGRAM_BOT_TOKEN — from @BotFather
 * TELEGRAM_ALLOWED_USERS — optional, comma-separated list of allowed Telegram
 * userIds
 *
 * Supported commands:
 * /start, /help — onboarding
 * /reset — new session
 * /search <query> — invoke SearchTool directly
 * /browse <url> — invoke BrowserTool directly
 * /tool <Name> [input] — execute a tool via CommandRouter
 * /workflow <name> [input] — execute a workflow via CommandRouter
 * /tool-creator <desc> — create a new tool via CommandRouter
 * /workflow-creator <desc> — create a new workflow via CommandRouter
 * /plugin-creator <desc> — create a new plugin via CommandRouter
 * /agent-creator <desc> — create a new agent via CommandRouter
 * <text> — chat with AssistantAgent
 */
public class TelegramPlugin {

    private static final String SOCKET = Event.DEFAULT_SOCKET;
    private static final String PLUGIN_ID = "telegram-plugin";

    private static final String BOT_TOKEN = System.getenv("TELEGRAM_BOT_TOKEN");
    private static final String ALLOWED_USERS = System.getenv("TELEGRAM_ALLOWED_USERS");
    private static final String API_BASE = "https://api.telegram.org/bot" + BOT_TOKEN;

    // sessionId → chatId (route responses back to the right user)
    private static final Map<String, Long> sessionToChat = new ConcurrentHashMap<>();
    // chatId → sessionId (create once per user, reuse)
    private static final Map<Long, String> chatToSession = new ConcurrentHashMap<>();
    // chatId → correlationId (match tool/workflow results)
    private static final Map<Long, String> pendingCorrel = new ConcurrentHashMap<>();
    // chatId → typing loop thread (kept alive until response arrives)
    private static final Map<Long, Thread> typingLoops = new ConcurrentHashMap<>();

    private static final Set<Long> allowedUsers = parseAllowedUsers();

    private static final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    // ── Main ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) throws Exception {
        if (BOT_TOKEN == null || BOT_TOKEN.isBlank()) {
            System.err.println("[TELEGRAM] TELEGRAM_BOT_TOKEN not set — aborting.");
            System.exit(1);
        }

        System.out.println("[TELEGRAM] Starting TelegramPlugin...");

        var config = Event.loadConfig("plugin.json");

        Event.connectAndRun(SOCKET, config, (in, out) -> {
            var executor = Executors.newVirtualThreadPerTaskExecutor();

            // Receiver: events from kernel → Telegram messages
            executor.submit(() -> receiveFromKernel(in, out));

            // Poller: Telegram updates → kernel events
            long[] offset = { 0 };
            while (true) {
                try {
                    JsonNode updates = getUpdates(offset[0]);
                    if (updates != null && updates.isArray()) {
                        for (JsonNode update : updates) {
                            offset[0] = update.get("update_id").asLong() + 1;
                            executor.submit(() -> handleUpdate(update, out));
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[TELEGRAM] Poll error: " + e.getMessage());
                    Thread.sleep(3_000);
                }
            }
        });
    }

    // ── Telegram long-poll ────────────────────────────────────────────────────

    private static JsonNode getUpdates(long offset) throws Exception {
        String url = API_BASE + "/getUpdates?timeout=30&offset=" + offset;
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(35))
                .GET()
                .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        JsonNode body = Event.MAPPER.readTree(resp.body());
        return body.get("ok").asBoolean() ? body.get("result") : null;
    }

    // ── Update handler (one virtual thread per update) ────────────────────────

    private static void handleUpdate(JsonNode update, BufferedWriter out) {
        try {
            if (!update.has("message"))
                return;
            JsonNode msg = update.get("message");
            if (!msg.has("text"))
                return;

            long chatId = msg.get("chat").get("id").asLong();
            long userId = msg.has("from") ? msg.get("from").get("id").asLong() : chatId;
            String text = msg.get("text").asText().trim();

            if (!isAllowed(userId)) {
                sendMessage(chatId, "⛔ Acesso não autorizado.");
                return;
            }

            String sessionId = chatToSession.computeIfAbsent(chatId,
                    id -> UUID.randomUUID().toString());
            sessionToChat.put(sessionId, chatId);

            if (text.startsWith("/")) {
                handleCommand(chatId, sessionId, text, out);
            } else {
                startTypingLoop(chatId);
                Event ev = Event.withSession("chat.prompt", text, PLUGIN_ID, sessionId);
                BasePlugin.publishSafe(ev, out);
            }
        } catch (Exception e) {
            System.err.println("[TELEGRAM] handleUpdate error: " + e.getMessage());
        }
    }

    // ── Commands ──────────────────────────────────────────────────────────────

    private static void handleCommand(long chatId, String sessionId, String text, BufferedWriter out) throws Exception {
        String[] parts = text.split("\\s+", 2);
        String cmd = parts[0].toLowerCase();
        String args = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "/start" -> sendMessage(chatId, """
                    👋 *Welcome to MK5 Bot!*

                    I am an AI agent with access to tools, workflows and creator pipelines.

                    *Execute:*
                    /tool <Name> [input] — run a tool
                    /workflow <name> [input] — run a workflow

                    *Create:*
                    /tool-creator <description> — create a new tool
                    /workflow-creator <description> — create a new workflow
                    /plugin-creator <description> — create a new plugin
                    /agent-creator <description> — create a new agent

                    *Utilities:*
                    /search <query> — web search
                    /browse <url> — fetch a URL
                    /reset — new session

                    Or simply send me a message! 💬""");

            case "/help" -> sendMessage(chatId, """
                    *Execute:*
                    `/tool <Name> [input]` — run a tool
                    `/workflow <name> [input]` — run a workflow

                    *Create:*
                    `/tool-creator <desc>` — create a new tool
                    `/workflow-creator <desc>` — create a new workflow
                    `/plugin-creator <desc>` — create a new plugin
                    `/agent-creator <desc>` — create a new agent

                    *Utilities:*
                    `/search <query>` — SearchTool
                    `/browse <url>` — BrowserTool
                    `/reset` — new session

                    Any other text is sent to the AI agent.""");

            case "/reset" -> {
                String newSession = UUID.randomUUID().toString();
                chatToSession.put(chatId, newSession);
                sessionToChat.remove(sessionId);
                sessionToChat.put(newSession, chatId);
                sendMessage(chatId, "✅ Sessão reiniciada. Boa conversa!");
            }

            case "/search" -> {
                if (args.isBlank()) {
                    sendMessage(chatId, "Usage: /search <query>");
                    return;
                }
                startTypingLoop(chatId);
                String corrId = UUID.randomUUID().toString();
                pendingCorrel.put(chatId, corrId);
                String payload = Event.MAPPER.writeValueAsString(Map.of("query", args));
                BasePlugin.publishSafe(Event.request("capability.search.query", payload, PLUGIN_ID,
                        corrId, corrId, "tool.result"), out);
            }

            case "/browse" -> {
                if (args.isBlank()) {
                    sendMessage(chatId, "Usage: /browse <url>");
                    return;
                }
                startTypingLoop(chatId);
                String corrId = UUID.randomUUID().toString();
                pendingCorrel.put(chatId, corrId);
                String payload = Event.MAPPER.writeValueAsString(Map.of("url", args));
                BasePlugin.publishSafe(Event.request("capability.browser.fetch", payload, PLUGIN_ID,
                        corrId, corrId, "tool.result"), out);
            }

            case "/tool", "/workflow",
                 "/tool-creator", "/workflow-creator",
                 "/plugin-creator", "/agent-creator" -> {
                if (args.isBlank() && !cmd.equals("/tool") && !cmd.equals("/workflow")) {
                    sendMessage(chatId, "Usage: " + cmd + " <description>");
                    return;
                }
                startTypingLoop(chatId);
                String payload = Event.MAPPER.writeValueAsString(
                        Map.of("command", cmd, "args", args));
                BasePlugin.publishSafe(Event.withSession("command.request", payload, PLUGIN_ID, sessionId), out);
            }

            default -> sendMessage(chatId, "Unknown command. Use /help.");
        }
    }

    // ── Kernel → Telegram ─────────────────────────────────────────────────────

    private static void receiveFromKernel(java.io.BufferedReader in, BufferedWriter out) {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                Event ev = Event.MAPPER.readValue(line, Event.class);
                switch (ev.type()) {
                    case "chat.response"   -> deliverToSession(ev.sessionId(), ev.payload());
                    case "command.result"  -> deliverToSession(ev.sessionId(), ev.payload());
                    case "tool.result"     -> deliverByCorrelation(ev, "🔧 ");
                    case "workflow.result" -> deliverByCorrelation(ev, "⚙️ ");
                    case "workflow.error"  -> deliverByCorrelation(ev, "❌ Workflow error: ");
                }
            }
        } catch (Exception e) {
            System.err.println("[TELEGRAM] Kernel read error: " + e.getMessage());
        }
    }

    private static void deliverToSession(String sessionId, String text) {
        if (sessionId == null)
            return;
        Long chatId = sessionToChat.get(sessionId);
        if (chatId == null)
            return;
        stopTypingLoop(chatId);
        sendMessage(chatId, text);
    }

    private static void deliverByCorrelation(Event ev, String prefix) {
        String corrId = ev.correlationId();
        if (corrId != null) {
            for (var entry : pendingCorrel.entrySet()) {
                if (corrId.equals(entry.getValue())) {
                    pendingCorrel.remove(entry.getKey());
                    stopTypingLoop(entry.getKey());
                    sendMessage(entry.getKey(), prefix + ev.payload());
                    return;
                }
            }
        }
        deliverToSession(ev.sessionId(), prefix + ev.payload());
    }

    // ── Telegram API calls ────────────────────────────────────────────────────

    private static void sendMessage(long chatId, String text) {
        List<String> chunks = splitMessage(text, 4000);
        for (String chunk : chunks) {
            try {
                // First attempt: with Markdown
                String body = Event.MAPPER.writeValueAsString(Map.of(
                        "chat_id", chatId,
                        "text", chunk,
                        "parse_mode", "Markdown"));
                var req = HttpRequest.newBuilder(URI.create(API_BASE + "/sendMessage"))
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(10))
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString());

                if (resp.statusCode() != 200) {
                    // Retry as plain text — Telegram rejected the Markdown
                    String plain = Event.MAPPER.writeValueAsString(Map.of(
                            "chat_id", chatId,
                            "text", chunk));
                    var retry = HttpRequest.newBuilder(URI.create(API_BASE + "/sendMessage"))
                            .header("Content-Type", "application/json")
                            .timeout(Duration.ofSeconds(10))
                            .POST(HttpRequest.BodyPublishers.ofString(plain))
                            .build();
                    http.send(retry, HttpResponse.BodyHandlers.ofString());
                }
            } catch (Exception e) {
                System.err.println("[TELEGRAM] sendMessage error: " + e.getMessage());
            }
        }
    }

    private static void startTypingLoop(long chatId) {
        stopTypingLoop(chatId); // cancel any existing loop for this chat
        Thread t = Thread.ofVirtual().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                sendTypingOnce(chatId);
                try {
                    Thread.sleep(4_000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        });
        typingLoops.put(chatId, t);
    }

    private static void stopTypingLoop(long chatId) {
        Thread t = typingLoops.remove(chatId);
        if (t != null)
            t.interrupt();
    }

    private static void sendTypingOnce(long chatId) {
        try {
            String body = Event.MAPPER.writeValueAsString(Map.of(
                    "chat_id", chatId,
                    "action", "typing"));
            var req = HttpRequest.newBuilder(URI.create(API_BASE + "/sendChatAction"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            http.send(req, HttpResponse.BodyHandlers.ofString());
        } catch (Exception ignored) {
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static List<String> splitMessage(String text, int maxLen) {
        if (text.length() <= maxLen)
            return List.of(text);
        List<String> chunks = new ArrayList<>();
        while (text.length() > maxLen) {
            int cut = text.lastIndexOf('\n', maxLen);
            if (cut < maxLen / 2)
                cut = maxLen;
            chunks.add(text.substring(0, cut));
            text = text.substring(cut).stripLeading();
        }
        if (!text.isBlank())
            chunks.add(text);
        return chunks;
    }

    private static boolean isAllowed(long userId) {
        return allowedUsers.isEmpty() || allowedUsers.contains(userId);
    }

    private static Set<Long> parseAllowedUsers() {
        if (ALLOWED_USERS == null || ALLOWED_USERS.isBlank())
            return Set.of();
        Set<Long> ids = new HashSet<>();
        for (String s : ALLOWED_USERS.split(",")) {
            try {
                ids.add(Long.parseLong(s.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return Collections.unmodifiableSet(ids);
    }

}
