///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//DESCRIPTION MK3 Microkernel — LLM Chat System (UDS)

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TransferQueue;

/**
 * Fully plugin-agnostic kernel.
 *
 * Does not know any event types or specific plugins.
 * Routing is built 100% from plugin.register events received at runtime —
 * works for both boot-time plugins and plugins added dynamically.
 */
public class Kernel {

    private static final Path   SOCKET_PATH = Path.of("kernel.sock");
    private static final long   CORRELATION_TIMEOUT_MS = Long.parseLong(
            System.getProperty("kernel.correlation.timeoutMs", "300000")); // 5 min — LLM DAG flows need more than 60s
    private static final long   SWEEP_INTERVAL_MS = 10_000;

    private static final TransferQueue<QueuedEvent> eventQueue = new LinkedTransferQueue<>();
    private static final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private static final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    // Dynamic routing: event type → writers subscribed to that type
    private static final Map<String, CopyOnWriteArrayList<BufferedWriter>> subscriptions = new ConcurrentHashMap<>();

    // Reverse index for efficient cleanup on disconnect: writer → subscribed types
    private static final Map<BufferedWriter, List<String>> writerIndex = new ConcurrentHashMap<>();

    // Orphan detection: correlationId → (origin writer + timestamp)
    private static final Map<String, PendingCorrelation> pendingCorrelations = new ConcurrentHashMap<>();

    public static void main(String[] args) throws InterruptedException {
        System.out.println("[KERNEL] Starting...");

        try {
            Files.deleteIfExists(SOCKET_PATH);
        } catch (IOException e) {
            System.err.println("[KERNEL] Error deleting old socket: " + e.getMessage());
        }

        executor.submit(Kernel::startSocketServer);
        executor.submit(Kernel::startEventProcessor);

        // Sweep orphan correlations every SWEEP_INTERVAL_MS milliseconds
        scheduler.scheduleAtFixedRate(
                Kernel::sweepOrphanCorrelations,
                SWEEP_INTERVAL_MS, SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS);

        System.out.println("[KERNEL] Listening for connections at: " + SOCKET_PATH.toAbsolutePath());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("[KERNEL] Shutting down...");
            try { Files.deleteIfExists(SOCKET_PATH); } catch (IOException ignored) {}
            scheduler.shutdownNow();
            executor.shutdownNow();
        }));

        Thread.currentThread().join();
    }

    // -------------------------------------------------------------------------
    // Socket server
    // -------------------------------------------------------------------------

    private static void startSocketServer() {
        var address = UnixDomainSocketAddress.of(SOCKET_PATH);
        try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(address);
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    SocketChannel client = server.accept();
                    System.out.println("[KERNEL] Plugin connected.");
                    executor.submit(() -> handleClient(client));
                } catch (IOException e) {
                    if (!Thread.currentThread().isInterrupted())
                        System.err.println("[KERNEL] Error accepting connection: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.println("[KERNEL] Fatal socket error: " + e.getMessage());
        }
    }

    private static void handleClient(SocketChannel channel) {
        BufferedWriter writer = null;
        try {
            var in = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel)));
            writer = new BufferedWriter(new OutputStreamWriter(Channels.newOutputStream(channel)));

            String line;
            while ((line = in.readLine()) != null) {
                System.out.println("[KERNEL] Received: " + line);
                Event event = Event.MAPPER.readValue(line, Event.class);

                if ("plugin.register".equals(event.type())) {
                    register(event, writer);
                } else {
                    eventQueue.put(new QueuedEvent(event.type(), line, writer));
                }
            }
        } catch (IOException e) {
            System.err.println("[KERNEL] Error communicating with plugin: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            unregister(writer);
            try { channel.close(); } catch (IOException ignored) {}
            System.out.println("[KERNEL] Plugin disconnected.");
        }
    }

    // -------------------------------------------------------------------------
    // Dynamic registration and deregistration
    // -------------------------------------------------------------------------

    private static void register(Event event, BufferedWriter writer) {
        try {
            Event.PluginConfig config = Event.MAPPER.readValue(event.payload(), Event.PluginConfig.class);

            // Additive merge: only add subscription types not already held by this writer.
            // Prevents duplicate delivery when PluginManager re-registers to pick up new tools.
            List<String> existing = writerIndex.getOrDefault(writer, List.of());
            List<String> toAdd    = config.subscribes().stream()
                    .filter(t -> !existing.contains(t)).toList();

            toAdd.forEach(type ->
                    subscriptions.computeIfAbsent(type, k -> new CopyOnWriteArrayList<>()).add(writer));

            List<String> merged = new ArrayList<>(existing);
            merged.addAll(toAdd);
            writerIndex.put(writer, merged);

            System.out.println("[KERNEL] Plugin '" + config.id() + "' registered."
                    + " Added: " + toAdd + " | Total: " + merged.size()
                    + " | Publishes: " + config.publishes());
        } catch (Exception e) {
            System.err.println("[KERNEL] Failed to register plugin: " + e.getMessage());
        }
    }

    private static void unregister(BufferedWriter writer) {
        if (writer == null) return;
        var types = writerIndex.remove(writer);
        if (types != null) {
            types.forEach(type -> {
                var list = subscriptions.get(type);
                if (list != null) list.remove(writer);
            });
        }
        // Clean up any pending correlations that belong to this disconnected writer
        pendingCorrelations.entrySet().removeIf(e -> e.getValue().origin().equals(writer));
    }

    // -------------------------------------------------------------------------
    // Event processing and routing
    // -------------------------------------------------------------------------

    private static void startEventProcessor() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                QueuedEvent queued = eventQueue.take();
                System.out.println("[KERNEL] Processing: " + queued.json());

                // If this event carries a correlationId that we are tracking, it is a
                // response — remove the pending entry so no timeout fires for it.
                String inboundCorrId = extractCorrelationId(queued.json());
                if (inboundCorrId != null) pendingCorrelations.remove(inboundCorrId);

                var targets = subscriptions.get(queued.type());

                if (targets == null || targets.isEmpty()) {
                    System.out.println("[KERNEL] No subscribers for type: " + queued.type());
                    if (!queued.type().contains("error") && !queued.type().contains("log")) {
                        String errorMsg = String.format(
                                "{\"type\":\"kernel.error\", \"payload\":\"No subscribers for: %s\", \"correlationId\":\"%s\"}",
                                queued.type(),
                                inboundCorrId != null ? inboundCorrId : "");
                        executor.submit(() -> sendTo(queued.origin(), errorMsg));
                    }
                } else {
                    // Only register requests as pending — response events (.result/.error) must not
                    // be re-registered after removal, or they will spuriously trigger the timeout.
                    boolean isResponse = queued.type().endsWith(".result") || queued.type().endsWith(".error");
                    if (inboundCorrId != null && !inboundCorrId.isBlank() && !isResponse) {
                        pendingCorrelations.put(inboundCorrId,
                                new PendingCorrelation(queued.origin(), System.currentTimeMillis()));
                    }
                    targets.forEach(w -> executor.submit(() -> sendTo(w, queued.json())));
                }

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                System.err.println("[KERNEL] Error processing event: " + e.getMessage());
            }
        }
    }

    private static void sendTo(BufferedWriter writer, String message) {
        synchronized (writer) {
            try {
                writer.write(message);
                writer.newLine();
                writer.flush();
            } catch (IOException e) {
                System.err.println("[KERNEL] Error sending to subscriber: " + e.getMessage());
            }
        }
    }

    // -------------------------------------------------------------------------
    // Orphan correlation sweep
    // -------------------------------------------------------------------------

    private static void sweepOrphanCorrelations() {
        long now = System.currentTimeMillis();
        pendingCorrelations.entrySet().removeIf(entry -> {
            PendingCorrelation pc = entry.getValue();
            if (now - pc.sentAt() < CORRELATION_TIMEOUT_MS) return false;

            String corrId    = entry.getKey();
            String errorMsg  = String.format(
                    "{\"type\":\"kernel.error\",\"payload\":\"Correlation timeout after %ds — no response received\",\"correlationId\":\"%s\"}",
                    CORRELATION_TIMEOUT_MS / 1000, corrId);

            System.out.println("[KERNEL] Correlation timeout: " + corrId);
            executor.submit(() -> sendTo(pc.origin(), errorMsg));
            return true;
        });
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String extractCorrelationId(String json) {
        try {
            var node = Event.MAPPER.readTree(json);
            return node.has("correlationId") ? node.get("correlationId").asText() : null;
        } catch (Exception e) {
            return null;
        }
    }
}

record QueuedEvent(String type, String json, BufferedWriter origin) {}

record PendingCorrelation(BufferedWriter origin, long sentAt) {}
