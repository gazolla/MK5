///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.3
//DEPS org.junit.platform:junit-platform-launcher:1.10.3
//SOURCES ../../shared/Event.java

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.io.PrintWriter;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

public class EventTest {

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(EventTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nEventTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // -------------------------------------------------------------------------
    // Event.of
    // -------------------------------------------------------------------------

    @Test
    void of_setsTypePayloadSource() {
        Event e = Event.of("chat.prompt", "Hello", "console");
        assertEquals("chat.prompt", e.type());
        assertEquals("Hello", e.payload());
        assertEquals("console", e.source());
    }

    @Test
    void of_generatesUniqueIds() {
        Event a = Event.of("t", "p", "s");
        Event b = Event.of("t", "p", "s");
        assertNotEquals(a.id(), b.id());
    }

    @Test
    void of_setsTimestamp() {
        LocalDateTime before = LocalDateTime.now();
        Event e = Event.of("t", "p", "s");
        LocalDateTime after = LocalDateTime.now();
        assertNotNull(e.timestamp());
        assertFalse(e.timestamp().isBefore(before));
        assertFalse(e.timestamp().isAfter(after));
    }

    @Test
    void of_nullsOptionalFields() {
        Event e = Event.of("t", "p", "s");
        assertNull(e.correlationId());
        assertNull(e.sessionId());
        assertNull(e.workflowId());
        assertNull(e.replyTo());
    }

    // -------------------------------------------------------------------------
    // Event.withSession
    // -------------------------------------------------------------------------

    @Test
    void withSession_setsSessionId() {
        Event e = Event.withSession("chat.prompt", "Hello", "console", "sess-123");
        assertEquals("sess-123", e.sessionId());
    }

    @Test
    void withSession_nullsCorrelation() {
        Event e = Event.withSession("chat.prompt", "Hello", "console", "sess-123");
        assertNull(e.correlationId());
        assertNull(e.replyTo());
        assertNull(e.workflowId());
    }

    // -------------------------------------------------------------------------
    // Event.request
    // -------------------------------------------------------------------------

    @Test
    void request_setsCorrelationFields() {
        Event e = Event.request("llm.invoke", "prompt", "tool-runner",
                "corr-1", "wf-1", "llm.result");
        assertEquals("corr-1", e.correlationId());
        assertEquals("wf-1", e.workflowId());
        assertEquals("llm.result", e.replyTo());
    }

    @Test
    void request_nullsSessionId() {
        Event e = Event.request("llm.invoke", "prompt", "tool-runner",
                "corr-1", "wf-1", "llm.result");
        assertNull(e.sessionId());
    }

    // -------------------------------------------------------------------------
    // Event.reply
    // -------------------------------------------------------------------------

    @Test
    void reply_propagatesCorrelationSessionWorkflow() {
        Event origin = new Event("id1", "chat.prompt", "Hello", LocalDateTime.now(),
                "console", "corr-X", "sess-Y", "wf-Z", null);
        Event reply = Event.reply(origin, "chat.response", "Hi back", "llm-plugin");
        assertEquals("corr-X", reply.correlationId());
        assertEquals("sess-Y", reply.sessionId());
        assertEquals("wf-Z", reply.workflowId());
    }

    @Test
    void reply_setsCorrectTypeAndSource() {
        Event origin = Event.of("chat.prompt", "Hello", "console");
        Event reply = Event.reply(origin, "chat.response", "Hi", "llm-plugin");
        assertEquals("chat.response", reply.type());
        assertEquals("Hi", reply.payload());
        assertEquals("llm-plugin", reply.source());
    }

    @Test
    void reply_clearsReplyTo() {
        Event origin = Event.request("llm.invoke", "p", "src", "c", "w", "llm.result");
        Event reply = Event.reply(origin, "llm.result", "response", "llm-plugin");
        assertNull(reply.replyTo());
    }

    @Test
    void reply_nullOriginFieldsRemainNull() {
        Event origin = Event.of("chat.prompt", "Hello", "console");
        Event reply = Event.reply(origin, "chat.response", "Hi", "llm");
        assertNull(reply.correlationId());
        assertNull(reply.sessionId());
        assertNull(reply.workflowId());
    }

    // -------------------------------------------------------------------------
    // JSON serialization
    // -------------------------------------------------------------------------

    @Test
    void json_roundtrip_preservesAllFields() throws Exception {
        Event original = Event.request("llm.invoke", "Hello LLM", "tool-runner",
                "corr-1", "wf-1", "llm.result");
        String json = Event.MAPPER.writeValueAsString(original);
        Event restored = Event.MAPPER.readValue(json, Event.class);
        assertEquals(original.id(), restored.id());
        assertEquals(original.type(), restored.type());
        assertEquals(original.payload(), restored.payload());
        assertEquals(original.source(), restored.source());
        assertEquals(original.correlationId(), restored.correlationId());
        assertEquals(original.workflowId(), restored.workflowId());
        assertEquals(original.replyTo(), restored.replyTo());
    }

    @Test
    void json_omitsNullFields() throws Exception {
        Event e = Event.of("chat.prompt", "Hello", "console");
        String json = Event.MAPPER.writeValueAsString(e);
        JsonNode node = Event.MAPPER.readTree(json);
        assertFalse(node.has("correlationId"), "correlationId should be absent when null");
        assertFalse(node.has("sessionId"),     "sessionId should be absent when null");
        assertFalse(node.has("workflowId"),    "workflowId should be absent when null");
        assertFalse(node.has("replyTo"),       "replyTo should be absent when null");
    }

    @Test
    void json_includesRequiredFields() throws Exception {
        Event e = Event.of("chat.prompt", "Hello", "console");
        String json = Event.MAPPER.writeValueAsString(e);
        JsonNode node = Event.MAPPER.readTree(json);
        assertTrue(node.has("id"));
        assertTrue(node.has("type"));
        assertTrue(node.has("payload"));
        assertTrue(node.has("timestamp"));
        assertTrue(node.has("source"));
    }

    @Test
    void json_ignoresUnknownFields() throws Exception {
        String json = """
                {"id":"x","type":"chat.prompt","payload":"hi","source":"test",
                 "timestamp":"2024-01-01T00:00:00","unknownField":"should-be-ignored"}
                """;
        Event e = Event.MAPPER.readValue(json, Event.class);
        assertEquals("chat.prompt", e.type());
        assertEquals("hi", e.payload());
    }

    @Test
    void json_timestampIsIso8601NotEpoch() throws Exception {
        Event e = Event.of("t", "p", "s");
        String json = Event.MAPPER.writeValueAsString(e);
        JsonNode node = Event.MAPPER.readTree(json);
        // ISO-8601 string, not a numeric epoch
        assertTrue(node.get("timestamp").isTextual(), "timestamp must be ISO-8601 string");
        assertFalse(node.get("timestamp").isNumber(), "timestamp must not be a numeric epoch");
    }

    // -------------------------------------------------------------------------
    // PluginConfig
    // -------------------------------------------------------------------------

    @Test
    void pluginConfig_deserializesFromJson() throws Exception {
        String json = """
                {"id":"test-plugin","subscribes":["chat.prompt","tool.invoke"],
                 "publishes":["chat.response"]}
                """;
        Event.PluginConfig cfg = Event.MAPPER.readValue(json, Event.PluginConfig.class);
        assertEquals("test-plugin", cfg.id());
        assertEquals(2, cfg.subscribes().size());
        assertTrue(cfg.subscribes().contains("chat.prompt"));
        assertTrue(cfg.subscribes().contains("tool.invoke"));
        assertEquals(1, cfg.publishes().size());
        assertEquals("chat.response", cfg.publishes().get(0));
    }

    @Test
    void pluginConfig_serializesToJson() throws Exception {
        Event.PluginConfig cfg = new Event.PluginConfig(
                "my-plugin",
                java.util.List.of("chat.prompt"),
                java.util.List.of("chat.response")
        );
        String json = Event.MAPPER.writeValueAsString(cfg);
        JsonNode node = Event.MAPPER.readTree(json);
        assertEquals("my-plugin", node.get("id").asText());
        assertEquals(1, node.get("subscribes").size());
        assertEquals("chat.prompt", node.get("subscribes").get(0).asText());
    }
}
