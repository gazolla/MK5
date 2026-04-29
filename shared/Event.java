// Shared file — included via //SOURCES in all plugins and the kernel
// No JBang header (not an entry point)

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Unified system event.
 *
 * Nullable fields are omitted from JSON when null (NON_NULL serialization),
 * so older plugins that don't produce them remain fully compatible.
 */
public record Event(
        String id, // UUID — always present
        String type, // event type
        String payload, // content (plain string or JSON string)
        LocalDateTime timestamp, // creation time
        String source, // who created this event
        String correlationId, // nullable — links a request to its response
        String sessionId, // nullable — isolates user conversations
        String workflowId, // nullable — groups all events of a workflow run
        String replyTo // nullable — expected response event type
) {

    /** Single ObjectMapper — configured once, shared across the entire system. */
    public static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    /**
     * Default UDS socket path — overridable via system property mk5.socket.
     * Plugins resolve this relative to their own working directory,
     * so the default "../../kernel/kernel.sock" works from any plugins/<name>/ dir.
     * Override example: jbang -Dmk5.socket=/tmp/test.sock Start.java
     */
    public static final String DEFAULT_SOCKET =
            System.getProperty("mk5.socket", "../../kernel/kernel.sock");

    // -------------------------------------------------------------------------
    // Factory methods — pick the one that fits your context
    // -------------------------------------------------------------------------

    /** Simple event — no session, no workflow, no correlation. */
    public static Event of(String type, String payload, String source) {
        return new Event(uuid(), type, payload, now(), source, null, null, null, null);
    }

    /** Event carrying a user session (e.g., chat messages from ConsolePlugin). */
    public static Event withSession(String type, String payload, String source, String sessionId) {
        return new Event(uuid(), type, payload, now(), source, null, sessionId, null, null);
    }

    /**
     * Outbound request expecting a typed reply.
     * The receiver should copy correlationId and workflowId back in its response.
     */
    public static Event request(String type, String payload, String source,
            String correlationId, String workflowId, String replyTo) {
        return new Event(uuid(), type, payload, now(), source, correlationId, null, workflowId, replyTo);
    }

    /**
     * Reply to a previous event — automatically propagates correlationId,
     * sessionId and workflowId from the original so the requester can match it.
     */
    public static Event reply(Event origin, String type, String payload, String source) {
        return new Event(uuid(), type, payload, now(), source,
                origin.correlationId(), origin.sessionId(), origin.workflowId(), null);
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static LocalDateTime now() {
        return LocalDateTime.now();
    }

    // -------------------------------------------------------------------------
    // Declarative plugin contract
    // -------------------------------------------------------------------------

    /**
     * A single capability advertised by an agent in its plugin.json.
     * Used by CapabilityRegistry (Phase 2) and WorkflowEngine (Phase 4).
     */
    public record CapabilityConfig(
            String name,            // e.g. "tool.creation.java"
            String description,
            String inputContract,   // filename stem in shared/contracts/ (without .json)
            String outputContract   // event type produced on success
    ) {}

    /**
     * Represents each plugin's plugin.json.
     * The kernel uses 'subscribes' to build the routing table dynamically.
     * 'publishes' is metadata (documentation, future validation).
     * Lifecycle and runtime fields are used by Agent.java; ignored by other plugins.
     */
    public record PluginConfig(
            String id,
            List<String> subscribes,
            List<String> publishes,
            String lifecycle,               // persistent | ephemeral | on-demand
            String model,                   // LLM model name (agent only)
            Integer maxRounds,              // max tool rounds (agent only)
            Integer maxDelegations,         // max inter-agent delegation responses (agent only)
            Integer idleTimeoutSeconds,     // idle shutdown (ephemeral/on-demand only)
            String baseUrl,                 // LLM API base URL (agent only)
            String apiKey,                  // env-var name holding the API key (agent only)
            String version,                 // semver — informational
            String role,                    // assistant | orchestrator | specialist | infrastructure
            Double temperature,             // LLM sampling temperature (agent only)
            Integer maxTokens,              // max tokens per LLM response (agent only)
            List<CapabilityConfig> capabilities // capabilities offered by this agent
    ) {
        /** Convenience constructor for simple plugins (tests, infra) — nulls all optional fields. */
        public PluginConfig(String id, List<String> subscribes, List<String> publishes) {
            this(id, subscribes, publishes, null, null, null, null, null, null, null,
                 null, null, null, null, null);
        }

        /** Convenience constructor keeping the original 10-field shape for existing callers. */
        public PluginConfig(String id, List<String> subscribes, List<String> publishes,
                String lifecycle, String model, Integer maxRounds, Integer maxDelegations,
                Integer idleTimeoutSeconds, String baseUrl, String apiKey) {
            this(id, subscribes, publishes, lifecycle, model, maxRounds, maxDelegations,
                 idleTimeoutSeconds, baseUrl, apiKey, null, null, null, null, null);
        }

        public String lifecycleOrDefault()   { return lifecycle != null ? lifecycle : "persistent"; }
        public String modelOrDefault()       { return model     != null ? model     : "meta/llama-3.3-70b-instruct"; }
        public int    maxRoundsOrDefault()   { return maxRounds      != null && maxRounds      > 0 ? maxRounds      : 3; }
        public int    maxDelegationsOrDefault() { return maxDelegations != null && maxDelegations > 0 ? maxDelegations : 10; }
        public int    idleTimeoutOrDefault() { return idleTimeoutSeconds != null && idleTimeoutSeconds > 0 ? idleTimeoutSeconds : 300; }
        public String baseUrlOrDefault()     { return baseUrl  != null ? baseUrl  : "https://integrate.api.nvidia.com/v1"; }
        public String apiKeyOrDefault()      { return apiKey   != null ? apiKey   : "NVIDIA_API_KEY"; }
        public double temperatureOrDefault() { return temperature != null ? temperature : 0.1; }
        public int    maxTokensOrDefault()   { return maxTokens   != null ? maxTokens   : 4096; }
    }

    /**
     * Loads plugin.json from the given path (relative to the plugin's working
     * directory).
     */
    public static PluginConfig loadConfig(String jsonPath) throws Exception {
        System.out.println("[EVENT] Loading config from: " + Path.of(jsonPath).toFile());
        return MAPPER.readValue(Path.of(jsonPath).toFile(), PluginConfig.class);
    }

    // -------------------------------------------------------------------------
    // UDS connection boilerplate
    // -------------------------------------------------------------------------

    /** Plugin logic contract — throws Exception to simplify error handling. */
    @FunctionalInterface
    public interface PluginLogic {
        void run(BufferedReader in, BufferedWriter out) throws Exception;
    }

    /**
     * Connects to the kernel via UDS, auto-registers with the full PluginConfig
     * (kernel builds routing from this), then executes the plugin logic.
     *
     * Works equally for boot-time and dynamically started plugins.
     */
    public static void connectAndRun(String socketPath, PluginConfig config, PluginLogic logic) {
        var addr = UnixDomainSocketAddress.of(Path.of(socketPath));
        try (var ch = SocketChannel.open(addr);
                var out = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(ch)));
                var in = new BufferedReader(new InputStreamReader(Channels.newInputStream(ch)))) {

            System.out.println("[" + config.id().toUpperCase() + "] Connected to Kernel via UDS.");

            String configJson = MAPPER.writeValueAsString(config);
            out.write(MAPPER.writeValueAsString(Event.of("plugin.register", configJson, config.id())));
            out.newLine();
            // plugin.ready is routed normally — allows Start.java to count connected plugins
            out.write(MAPPER.writeValueAsString(Event.of("plugin.ready", config.id(), config.id())));
            out.newLine();
            out.flush();

            logic.run(in, out);

        } catch (Exception e) {
            System.err.println("[" + config.id().toUpperCase() + "] Error: " + e.getMessage());
        }
    }
}
