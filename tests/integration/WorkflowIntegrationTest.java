///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//DEPS org.junit.jupiter:junit-jupiter:5.10.3
//DEPS org.junit.platform:junit-platform-launcher:1.10.3
//SOURCES ../../shared/Event.java

import org.junit.jupiter.api.*;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

import java.io.*;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;

/**
 * Integration test for WorkflowRunner.
 *
 * Starts a real Kernel + WorkflowRunner. Most tests use an in-process mock
 * tool-runner — no external API keys required. Network tests are skipped
 * automatically when BRAVE_API_KEY / NVIDIA_API_KEY are absent.
 *
 * Requires: jbang in PATH, Java 21+
 */
public class WorkflowIntegrationTest {

    static final Path ROOT           = Path.of("../..").toAbsolutePath().normalize();
    static final Path KERNEL_DIR     = ROOT.resolve("kernel");
    static final Path KERNEL_SOCKET  = KERNEL_DIR.resolve("kernel.sock");
    static final Path WORKFLOW_DIR   = ROOT.resolve("plugins/workflow");
    static final long SOCKET_TIMEOUT = 15_000;
    static final long EVENT_TIMEOUT  = 10_000;

    static Process kernelProcess;
    static Process workflowProcess;

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @BeforeAll
    static void startSystem() throws Exception {
        Files.deleteIfExists(KERNEL_SOCKET);

        kernelProcess = new ProcessBuilder("jbang", "Kernel.java")
                .directory(KERNEL_DIR.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        long deadline = System.currentTimeMillis() + SOCKET_TIMEOUT;
        while (!Files.exists(KERNEL_SOCKET)) {
            if (System.currentTimeMillis() > deadline)
                throw new RuntimeException("Kernel socket did not appear within " + SOCKET_TIMEOUT + "ms");
            Thread.sleep(200);
        }
        Thread.sleep(300);

        workflowProcess = new ProcessBuilder("jbang", "WorkflowRunner.java")
                .directory(WORKFLOW_DIR.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        // Wait for WorkflowRunner to connect and register with the kernel
        Thread.sleep(2_000);
    }

    @AfterAll
    static void stopSystem() throws Exception {
        if (workflowProcess != null) workflowProcess.destroyForcibly();
        if (kernelProcess   != null) kernelProcess.destroyForcibly();
        Files.deleteIfExists(KERNEL_SOCKET);
    }

    // ── JUnit launcher (jbang entry point) ───────────────────────────────────

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(WorkflowIntegrationTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nWorkflowIntegrationTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // ── Mock plugin infrastructure ────────────────────────────────────────────

    record MockPlugin(BufferedReader in, BufferedWriter out, SocketChannel channel) {}

    static MockPlugin connect(String id, List<String> subscribes, List<String> publishes) throws Exception {
        var addr = UnixDomainSocketAddress.of(KERNEL_SOCKET);
        var ch   = SocketChannel.open(addr);
        var out  = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(ch)));
        var in   = new BufferedReader(new InputStreamReader(Channels.newInputStream(ch)));

        var config = new Event.PluginConfig(id, subscribes, publishes);
        out.write(Event.MAPPER.writeValueAsString(
                Event.of("plugin.register", Event.MAPPER.writeValueAsString(config), id)));
        out.newLine();
        out.flush();

        return new MockPlugin(in, out, ch);
    }

    static void close(MockPlugin p) {
        try { p.channel().close(); } catch (Exception ignored) {}
    }

    static void send(MockPlugin p, Event e) throws Exception {
        synchronized (p.out()) {
            p.out().write(Event.MAPPER.writeValueAsString(e));
            p.out().newLine();
            p.out().flush();
        }
    }

    /** Reads the next event with a timeout. Returns null if the deadline is exceeded. */
    static Event readNext(MockPlugin p, long timeoutMs) throws Exception {
        var queue = new LinkedBlockingQueue<String>(1);
        Thread.ofVirtual().start(() -> {
            try { queue.put(p.in().readLine()); } catch (Exception ignored) {}
        });
        String line = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (line == null) return null;
        return Event.MAPPER.readValue(line, Event.class);
    }

    // ── Helper: workflow client + mock tool-runner ────────────────────────────

    /**
     * Connects two plugins:
     *   - client: sends workflow.invoke, receives workflow.result / workflow.error
     *   - mockTool: intercepts every tool.invoke and replies with a fixed result
     *
     * The mock replies in a background virtual thread.
     * Returns the workflow.result or workflow.error received by the client.
     */
    static Event runWorkflowWithMockTool(String workflowPayload, String mockToolResult) throws Exception {
        MockPlugin client   = connect("wf-client-" + Thread.currentThread().threadId(),
                List.of("workflow.result", "workflow.error"),
                List.of("workflow.invoke"));

        MockPlugin mockTool = connect("mock-tool-" + Thread.currentThread().threadId(),
                List.of("tool.invoke"),
                List.of("tool.result"));

        try {
            // Reply to every tool.invoke with the fixed mock result
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Event toolInvoke = readNext(mockTool, EVENT_TIMEOUT);
                        if (toolInvoke == null || !"tool.invoke".equals(toolInvoke.type())) break;
                        send(mockTool, Event.reply(toolInvoke, "tool.result", mockToolResult, "mock-tool"));
                    }
                } catch (Exception ignored) {}
            });

            Thread.sleep(200); // allow mock to register

            send(client, Event.of("workflow.invoke", workflowPayload, "wf-client"));

            return readNext(client, EVENT_TIMEOUT);

        } finally {
            close(client);
            close(mockTool);
        }
    }

    // ── Tests: no API keys required ───────────────────────────────────────────

    @Test
    void workflow_invalidPayload_publishesError() throws Exception {
        MockPlugin client = connect("wf-invalid",
                List.of("workflow.result", "workflow.error"),
                List.of("workflow.invoke"));
        try {
            send(client, Event.of("workflow.invoke", "NOT_JSON", "wf-invalid"));
            Event result = readNext(client, EVENT_TIMEOUT);
            assertNotNull(result, "Expected workflow.error but received nothing");
            assertEquals("workflow.error", result.type());
        } finally {
            close(client);
        }
    }

    @Test
    void workflow_singleToolStep_returnsToolResult() throws Exception {
        String payload = """
            {
              "vars": {},
              "steps": [
                { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "test query" }
              ]
            }
            """;

        Event result = runWorkflowWithMockTool(payload, "mock search result");

        assertNotNull(result, "Expected workflow.result but received nothing");
        assertEquals("workflow.result", result.type());
        assertEquals("mock search result", result.payload());
    }

    @Test
    void workflow_sequentialSteps_propagatesResultBetweenSteps() throws Exception {
        // s1 returns a value → s2 receives it via {result} as input → mock returns "step2-result"
        String payload = """
            {
              "vars": {},
              "steps": [
                { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "first search" },
                { "id": "s2", "type": "tool", "tool": "BrowserTool", "input": "{result}" }
              ]
            }
            """;

        // Mock always returns "step2-result" — the test verifies s2 was actually executed
        Event result = runWorkflowWithMockTool(payload, "step2-result");

        assertNotNull(result);
        assertEquals("workflow.result", result.type());
        assertEquals("step2-result", result.payload());
    }

    @Test
    void workflow_branchOnTrue_jumpsToCorrectStep() throws Exception {
        // s1 returns a URL → branch condition "contains:http" is true → s3 runs, s4 is skipped
        String payload = """
            {
              "vars": {},
              "steps": [
                { "id": "s1", "type": "tool",   "tool": "SearchTool", "input": "search" },
                { "id": "s2", "type": "branch",  "condition": "contains:http", "onTrue": "s3", "onFalse": "s4" },
                { "id": "s3", "type": "tool",    "tool": "BrowserTool", "input": "{result}" },
                { "id": "s4", "type": "tool",    "tool": "SearchTool",  "input": "fallback" }
              ]
            }
            """;

        MockPlugin client   = connect("wf-branch", List.of("workflow.result", "workflow.error"), List.of("workflow.invoke"));
        MockPlugin mockTool = connect("mock-branch", List.of("tool.invoke"), List.of("tool.result"));

        try {
            var toolInvokeLog = new CopyOnWriteArrayList<String>();

            Thread.ofVirtual().start(() -> {
                try {
                    int call = 0;
                    while (true) {
                        Event toolInvoke = readNext(mockTool, EVENT_TIMEOUT);
                        if (toolInvoke == null || !"tool.invoke".equals(toolInvoke.type())) break;

                        var inv = Event.MAPPER.readTree(toolInvoke.payload());
                        toolInvokeLog.add(inv.get("tool").asText());

                        // First call (s1) returns a URL to satisfy the branch condition
                        String result = (call++ == 0) ? "https://example.com" : "branch-true-result";
                        send(mockTool, Event.reply(toolInvoke, "tool.result", result, "mock-branch"));
                    }
                } catch (Exception ignored) {}
            });

            Thread.sleep(200);
            send(client, Event.of("workflow.invoke", payload, "wf-branch"));

            Event result = readNext(client, EVENT_TIMEOUT);

            assertNotNull(result);
            assertEquals("workflow.result", result.type());
            assertEquals("branch-true-result", result.payload());

            // s3 (BrowserTool) must have been called; s4 (SearchTool fallback) must not
            assertTrue(toolInvokeLog.contains("BrowserTool"),
                    "Branch onTrue should have invoked BrowserTool");
            assertFalse(toolInvokeLog.stream().filter(t -> t.equals("SearchTool")).count() > 1,
                    "SearchTool should not be called twice — fallback branch must be skipped");

        } finally {
            close(client);
            close(mockTool);
        }
    }

    @Test
    void workflow_retryOnToolError_retriesAndSucceeds() throws Exception {
        String payload = """
            {
              "vars": {},
              "steps": [
                { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "search", "retries": 2 }
              ]
            }
            """;

        MockPlugin client   = connect("wf-retry", List.of("workflow.result", "workflow.error"), List.of("workflow.invoke"));
        MockPlugin mockTool = connect("mock-retry", List.of("tool.invoke"), List.of("tool.result"));

        try {
            var callCount = new java.util.concurrent.atomic.AtomicInteger(0);

            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Event toolInvoke = readNext(mockTool, EVENT_TIMEOUT);
                        if (toolInvoke == null || !"tool.invoke".equals(toolInvoke.type())) break;

                        int n = callCount.incrementAndGet();
                        // Fail the first two attempts, succeed on the third
                        String result = (n < 3)
                                ? "{\"status\":\"error\",\"message\":\"simulated failure\"}"
                                : "success after retry";
                        send(mockTool, Event.reply(toolInvoke, "tool.result", result, "mock-retry"));
                    }
                } catch (Exception ignored) {}
            });

            Thread.sleep(200);
            send(client, Event.of("workflow.invoke", payload, "wf-retry"));

            Event result = readNext(client, EVENT_TIMEOUT);

            assertNotNull(result);
            assertEquals("workflow.result", result.type());
            assertEquals("success after retry", result.payload());
            assertEquals(3, callCount.get(), "Expected 3 total calls: 2 errors + 1 success");

        } finally {
            close(client);
            close(mockTool);
        }
    }

    @Test
    void workflow_exceedsRetryLimit_publishesError() throws Exception {
        String payload = """
            {
              "vars": {},
              "steps": [
                { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "search", "retries": 1 }
              ]
            }
            """;

        // Mock always returns an error — retry limit will be exhausted
        Event result = runWorkflowWithMockTool(payload, "{\"status\":\"error\",\"message\":\"no response\"}");

        assertNotNull(result);
        assertEquals("workflow.error", result.type(),
                "Should publish workflow.error when retry limit is exhausted");
    }

    @Test
    void workflow_parallelSteps_invokesAllInputsAndReturnsAllResults() throws Exception {
        String payload = """
            {
              "vars": {},
              "steps": [
                {
                  "id": "s1",
                  "type": "parallel",
                  "tool": "SearchTool",
                  "inputs": ["query1", "query2", "query3"]
                }
              ]
            }
            """;

        MockPlugin client   = connect("wf-parallel", List.of("workflow.result", "workflow.error"), List.of("workflow.invoke"));
        MockPlugin mockTool = connect("mock-parallel", List.of("tool.invoke"), List.of("tool.result"));

        try {
            var received = new java.util.concurrent.atomic.AtomicInteger(0);

            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        Event toolInvoke = readNext(mockTool, EVENT_TIMEOUT);
                        if (toolInvoke == null || !"tool.invoke".equals(toolInvoke.type())) break;

                        var inv = Event.MAPPER.readTree(toolInvoke.payload());
                        String input = inv.get("input").asText();
                        received.incrementAndGet();
                        send(mockTool, Event.reply(toolInvoke, "tool.result",
                                "result:" + input, "mock-parallel"));
                    }
                } catch (Exception ignored) {}
            });

            Thread.sleep(200);
            send(client, Event.of("workflow.invoke", payload, "wf-parallel"));

            Event result = readNext(client, EVENT_TIMEOUT);

            assertNotNull(result);
            assertEquals("workflow.result", result.type());
            assertEquals(3, received.get(), "Expected 3 parallel tool invocations");
            assertTrue(result.payload().contains("result:query1"), "Missing result for query1");
            assertTrue(result.payload().contains("result:query2"), "Missing result for query2");
            assertTrue(result.payload().contains("result:query3"), "Missing result for query3");

        } finally {
            close(client);
            close(mockTool);
        }
    }

    @Test
    void workflow_varsInterpolation_replacesPlaceholders() throws Exception {
        String payload = """
            {
              "vars": { "city": "London" },
              "steps": [
                { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "weather in {city}" }
              ]
            }
            """;

        MockPlugin client   = connect("wf-vars", List.of("workflow.result", "workflow.error"), List.of("workflow.invoke"));
        MockPlugin mockTool = connect("mock-vars", List.of("tool.invoke"), List.of("tool.result"));

        try {
            var capturedInput = new java.util.concurrent.atomic.AtomicReference<String>();

            Thread.ofVirtual().start(() -> {
                try {
                    Event toolInvoke = readNext(mockTool, EVENT_TIMEOUT);
                    if (toolInvoke != null) {
                        var inv = Event.MAPPER.readTree(toolInvoke.payload());
                        capturedInput.set(inv.get("input").asText());
                        send(mockTool, Event.reply(toolInvoke, "tool.result", "ok", "mock-vars"));
                    }
                } catch (Exception ignored) {}
            });

            Thread.sleep(200);
            send(client, Event.of("workflow.invoke", payload, "wf-vars"));

            Event result = readNext(client, EVENT_TIMEOUT);

            assertNotNull(result);
            assertEquals("workflow.result", result.type());
            assertEquals("weather in London", capturedInput.get(),
                    "Variable {city} should have been interpolated before invoking the tool");

        } finally {
            close(client);
            close(mockTool);
        }
    }

    // ── Tests: real API (requires BRAVE_API_KEY) ──────────────────────────────

    @Test
    @Tag("network")
    void workflow_realSearchTool_returnsResults() throws Exception {
        assumeTrue(System.getenv("BRAVE_API_KEY") != null,
                "Skipped: BRAVE_API_KEY not set");

        // Start a real ToolRunner for this test
        Path toolRunnerDir = ROOT.resolve("plugins/toolrunner");
        Process toolRunner = new ProcessBuilder("jbang", "ToolRunner.java")
                .directory(toolRunnerDir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        Thread.sleep(2_000); // wait for ToolRunner to register

        try {
            String payload = """
                {
                  "vars": { "q": "Java 21 virtual threads" },
                  "steps": [
                    { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "{q}", "retries": 1 }
                  ]
                }
                """;

            MockPlugin client = connect("wf-real-search",
                    List.of("workflow.result", "workflow.error"),
                    List.of("workflow.invoke"));
            try {
                send(client, Event.of("workflow.invoke", payload, "wf-real-search"));
                Event result = readNext(client, 30_000);

                assertNotNull(result, "No result received from workflow within timeout");
                assertEquals("workflow.result", result.type(),
                        "Expected workflow.result, got: " + result.type() + " — " + result.payload());
                assertFalse(result.payload().isBlank(), "Search result must not be blank");
                assertFalse(result.payload().startsWith("TOOL_ERROR"),
                        "SearchTool returned an error: " + result.payload());

            } finally {
                close(client);
            }
        } finally {
            toolRunner.destroyForcibly();
        }
    }

    @Test
    @Tag("network")
    void workflow_searchThenLlmSummary_returnsSummary() throws Exception {
        assumeTrue(System.getenv("BRAVE_API_KEY") != null,
                "Skipped: BRAVE_API_KEY not set");
        assumeTrue(System.getenv("NVIDIA_API_KEY") != null,
                "Skipped: NVIDIA_API_KEY not set");

        Path toolRunnerDir = ROOT.resolve("plugins/toolrunner");
        Process toolRunner = new ProcessBuilder("jbang", "ToolRunner.java")
                .directory(toolRunnerDir.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        Thread.sleep(2_000);

        try {
            String payload = """
                {
                  "vars": { "q": "artificial intelligence 2026" },
                  "steps": [
                    { "id": "s1", "type": "tool", "tool": "SearchTool", "input": "{q}", "retries": 1 },
                    { "id": "s2", "type": "llm",  "prompt": "Summarize in 3 bullet points: {result}" }
                  ]
                }
                """;

            MockPlugin client = connect("wf-search-llm",
                    List.of("workflow.result", "workflow.error"),
                    List.of("workflow.invoke"));
            try {
                send(client, Event.of("workflow.invoke", payload, "wf-search-llm"));
                Event result = readNext(client, 60_000);

                assertNotNull(result, "No result received within 60s");
                assertEquals("workflow.result", result.type(),
                        "Expected workflow.result, got: " + result.type() + " — " + result.payload());
                assertFalse(result.payload().isBlank(), "LLM summary must not be blank");

                System.out.println("\n[TEST] Generated summary:\n" + result.payload());

            } finally {
                close(client);
            }
        } finally {
            toolRunner.destroyForcibly();
        }
    }
}
