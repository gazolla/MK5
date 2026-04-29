///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES shared/Event.java
//DESCRIPTION MK5 system entry point — starts the kernel, PluginManager, and console

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * MK5 entry point.
 *
 * Boots: Kernel → PluginManager → Console.
 * PluginManager handles all other plugin and agent lifecycle.
 *
 * Usage: jbang Start.java    (run from the MK5/ directory)
 */
public class Start {

    static final Path          ROOT     = Path.of(".").toAbsolutePath().normalize();
    static final List<Process> children = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        System.out.println("[START] Starting MK5...");
        Files.createDirectories(ROOT.resolve("logs"));

        // 1. Kernel — must be ready before any plugin connects
        children.add(spawnIn("Kernel.java", "kernel", "logs/kernel.log"));
        System.out.print("[START] Waiting for kernel socket");
        waitForFile(ROOT.resolve("kernel/kernel.sock"), 15_000);
        System.out.println(" ready.");

        // 2. PluginManager — discovers, boots, and manages all other assets
        children.add(spawnIn("PluginManager.java", "plugins/pluginmanager", "logs/plugin-manager.log"));

        // 3. Console — inherits terminal so the user can interact
        Process console = new ProcessBuilder("jbang", "ConsolePlugin.java")
                .directory(ROOT.resolve("plugins/console").toFile())
                .inheritIO()
                .start();
        children.add(console);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n[START] Shutting down...");
            for (int i = children.size() - 1; i >= 0; i--) children.get(i).destroy();
        }));

        System.exit(console.waitFor());
    }

    /** Spawns a JBang script with the given relative working directory. */
    private static Process spawnIn(String script, String relDir, String logFile) throws Exception {
        var pb = new ProcessBuilder("jbang", script)
                .directory(ROOT.resolve(relDir).toFile());
        File log = ROOT.resolve(logFile).toFile();
        pb.redirectOutput(log).redirectError(log);
        Process p = pb.start();
        System.out.println("[START] " + relDir + "/" + script + " started (pid " + p.pid() + ")");
        return p;
    }

    private static void waitForFile(Path path, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!Files.exists(path)) {
            if (System.currentTimeMillis() > deadline)
                throw new RuntimeException("Timeout waiting for: " + path);
            Thread.sleep(300);
            System.out.print(".");
        }
    }
}
