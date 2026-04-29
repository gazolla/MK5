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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test: starts a real Kernel process and verifies event routing over UDS.
 *
 * Requires: jbang in PATH, Java 21+
 * The kernel process writes kernel.sock relative to its working directory (kernel/).
 */
public class KernelIntegrationTest {

    static final Path KERNEL_DIR    = Path.of("../../kernel").toAbsolutePath();
    static final Path KERNEL_SOCKET = KERNEL_DIR.resolve("kernel.sock");
    static final long SOCKET_TIMEOUT_MS = 15_000;

    static Process kernelProcess;

    public static void main(String[] args) {
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(KernelIntegrationTest.class))
                .build();
        var listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(request, listener);
        var summary = listener.getSummary();
        System.out.printf("%nKernelIntegrationTest: %d passed, %d failed%n",
                summary.getTestsSucceededCount(), summary.getTestsFailedCount());
        summary.getFailures().forEach(f ->
                System.err.println("  FAIL: " + f.getTestIdentifier().getDisplayName()
                        + " — " + f.getException().getMessage()));
        System.exit(summary.getFailures().isEmpty() ? 0 : 1);
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    @BeforeAll
    static void startKernel() throws Exception {
        Files.deleteIfExists(KERNEL_SOCKET);

        kernelProcess = new ProcessBuilder("jbang", "Kernel.java")
                .directory(KERNEL_DIR.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();

        long deadline = System.currentTimeMillis() + SOCKET_TIMEOUT_MS;
        while (!Files.exists(KERNEL_SOCKET)) {
            if (System.currentTimeMillis() > deadline)
                throw new RuntimeException("Kernel socket did not appear within " + SOCKET_TIMEOUT_MS + "ms");
            Thread.sleep(200);
        }
        // Brief pause so kernel finishes binding
        Thread.sleep(300);
    }

    @AfterAll
    static void stopKernel() throws Exception {
        if (kernelProcess != null) kernelProcess.destroyForcibly();
        Files.deleteIfExists(KERNEL_SOCKET);
    }

    // -------------------------------------------------------------------------
    // Helper: connect a mock plugin and run logic
    // -------------------------------------------------------------------------

    record MockPlugin(BufferedReader in, BufferedWriter out, SocketChannel channel) {}

    static MockPlugin connectPlugin(String id, List<String> subscribes, List<String> publishes) throws Exception {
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

    static void closePlugin(MockPlugin p) {
        try { p.channel().close(); } catch (Exception ignored) {}
    }

    static void publish(MockPlugin p, Event e) throws Exception {
        p.out().write(Event.MAPPER.writeValueAsString(e));
        p.out().newLine();
        p.out().flush();
    }

    // Reads the next event from a plugin's input in a background thread with timeout
    static Event readNext(MockPlugin p, long timeoutMs) throws Exception {
        var queue = new LinkedBlockingQueue<String>(1);
        Thread.ofVirtual().start(() -> {
            try { queue.put(p.in().readLine()); } catch (Exception ignored) {}
        });
        String line = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        assertNotNull(line, "Timed out waiting for event from kernel");
        return Event.MAPPER.readValue(line, Event.class);
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    @Test
    void kernel_routesEventToSubscriber() throws Exception {
        // Plugin A subscribes to "test.ping"
        MockPlugin subscriber = connectPlugin("sub-a", List.of("test.ping"), List.of());
        // Plugin B publishes "test.ping"
        MockPlugin publisher  = connectPlugin("pub-b", List.of(), List.of("test.ping"));
        // Give the kernel time to register both plugins
        Thread.sleep(200);

        try {
            Event sent = Event.of("test.ping", "hello-from-b", "pub-b");
            publish(publisher, sent);

            Event received = readNext(subscriber, 3000);
            assertEquals("test.ping", received.type());
            assertEquals("hello-from-b", received.payload());
            assertEquals("pub-b", received.source());
        } finally {
            closePlugin(subscriber);
            closePlugin(publisher);
        }
    }

    @Test
    void kernel_doesNotDeliverToNonSubscriber() throws Exception {
        // Plugin A subscribes to "test.other" — NOT to "test.unrelated"
        MockPlugin subscriber = connectPlugin("sub-c", List.of("test.other"), List.of());
        MockPlugin publisher  = connectPlugin("pub-d", List.of(), List.of("test.unrelated"));
        Thread.sleep(200);

        try {
            publish(publisher, Event.of("test.unrelated", "should-not-arrive", "pub-d"));

            // Subscriber should NOT receive this event (different type)
            var queue = new LinkedBlockingQueue<String>(1);
            Thread.ofVirtual().start(() -> {
                try { queue.put(subscriber.in().readLine()); } catch (Exception ignored) {}
            });
            String line = queue.poll(1000, TimeUnit.MILLISECONDS);
            assertNull(line, "Subscriber received an event it did not subscribe to");
        } finally {
            closePlugin(subscriber);
            closePlugin(publisher);
        }
    }

    @Test
    void kernel_fanoutsToMultipleSubscribers() throws Exception {
        MockPlugin sub1 = connectPlugin("sub-fan1", List.of("test.fanout"), List.of());
        MockPlugin sub2 = connectPlugin("sub-fan2", List.of("test.fanout"), List.of());
        MockPlugin pub  = connectPlugin("pub-fan",  List.of(), List.of("test.fanout"));
        Thread.sleep(200);

        try {
            publish(pub, Event.of("test.fanout", "broadcast", "pub-fan"));

            Event ev1 = readNext(sub1, 3000);
            Event ev2 = readNext(sub2, 3000);

            assertEquals("test.fanout", ev1.type());
            assertEquals("test.fanout", ev2.type());
            assertEquals("broadcast",   ev1.payload());
            assertEquals("broadcast",   ev2.payload());
        } finally {
            closePlugin(sub1);
            closePlugin(sub2);
            closePlugin(pub);
        }
    }

    @Test
    void kernel_preservesSessionIdInRouting() throws Exception {
        MockPlugin subscriber = connectPlugin("sub-sess", List.of("test.session"), List.of());
        MockPlugin publisher  = connectPlugin("pub-sess", List.of(), List.of("test.session"));
        Thread.sleep(200);

        try {
            Event sent = Event.withSession("test.session", "session-payload", "pub-sess", "sess-abc");
            publish(publisher, sent);

            Event received = readNext(subscriber, 3000);
            assertEquals("sess-abc", received.sessionId());
            assertEquals("session-payload", received.payload());
        } finally {
            closePlugin(subscriber);
            closePlugin(publisher);
        }
    }

    @Test
    void kernel_preservesCorrelationId() throws Exception {
        MockPlugin subscriber = connectPlugin("sub-corr", List.of("test.corr"), List.of());
        MockPlugin publisher  = connectPlugin("pub-corr", List.of(), List.of("test.corr"));
        Thread.sleep(200);

        try {
            Event sent = Event.request("test.corr", "corr-payload", "pub-corr",
                    "corr-xyz", "wf-123", "test.corr.reply");
            publish(publisher, sent);

            Event received = readNext(subscriber, 3000);
            assertEquals("corr-xyz", received.correlationId());
            assertEquals("wf-123",   received.workflowId());
            assertEquals("test.corr.reply", received.replyTo());
        } finally {
            closePlugin(subscriber);
            closePlugin(publisher);
        }
    }
}
