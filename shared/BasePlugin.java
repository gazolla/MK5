// BasePlugin.java — included via //SOURCES in each plugin (no JBang header needed)
// Eliminates the repeated load-config → connect → event-loop boilerplate.

import java.io.BufferedWriter;
import java.util.concurrent.Executors;

public class BasePlugin {

    @FunctionalInterface
    public interface EventHandler {
        void handle(String json, BufferedWriter out) throws Exception;
    }

    /**
     * Loads plugin.json, connects to the kernel via UDS, and dispatches each
     * received event to handler in a separate virtual thread.
     * Use this for plugins that process events concurrently.
     */
    public static void run(String configPath, String socketPath, EventHandler handler) throws Exception {
        var config = Event.loadConfig(configPath);
        Event.connectAndRun(socketPath, config, (in, out) -> {
            var executor = Executors.newVirtualThreadPerTaskExecutor();
            String line;
            while ((line = in.readLine()) != null) {
                final String json = line;
                executor.submit(() -> {
                    try { handler.handle(json, out); }
                    catch (Exception e) {
                        System.err.println("[" + config.id().toUpperCase() + "] Handler error: " + e.getMessage());
                    }
                });
            }
        });
    }

    /**
     * Same as run() but processes events one at a time (no executor).
     * Use this for plugins where ordering matters or concurrency adds no value
     * (e.g. LoggerPlugin writing to a file).
     */
    public static void runSync(String configPath, String socketPath, EventHandler handler) throws Exception {
        var config = Event.loadConfig(configPath);
        Event.connectAndRun(socketPath, config, (in, out) -> {
            String line;
            while ((line = in.readLine()) != null) {
                try { handler.handle(line, out); }
                catch (Exception e) {
                    System.err.println("[" + config.id().toUpperCase() + "] Handler error: " + e.getMessage());
                }
            }
        });
    }

    // -------------------------------------------------------------------------
    // Publish helpers — eliminates the synchronized(out) boilerplate in plugins
    // -------------------------------------------------------------------------

    /**
     * Serializes and sends an event to the kernel.
     * Throws on I/O error — use in contexts that already handle exceptions.
     */
    public static void publish(Event e, BufferedWriter out) throws Exception {
        synchronized (out) {
            out.write(Event.MAPPER.writeValueAsString(e));
            out.newLine();
            out.flush();
        }
    }

    /**
     * Same as publish() but silently swallows I/O errors.
     * Use in plugins that don't propagate exceptions from their event handlers.
     */
    public static void publishSafe(Event e, BufferedWriter out) {
        try { publish(e, out); } catch (Exception ignored) {}
    }
}
