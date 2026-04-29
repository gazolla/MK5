///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DESCRIPTION MK5 — recompiles all JBang scripts in parallel

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

public class Refresh {

    static final Path ROOT = Path.of(".").toAbsolutePath().normalize();
    static final List<String> SCAN_DIRS = List.of("kernel", "plugins");

    public static void main(String[] args) throws Exception {
        List<Process> processes = new CopyOnWriteArrayList<>();

        List<Thread> threads = new ArrayList<>();
        for (String dir : SCAN_DIRS) {
            Path base = ROOT.resolve(dir);
            if (!Files.exists(base))
                continue;
            try (var walk = Files.walk(base)) {
                for (Path script : walk.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                    String rel = ROOT.relativize(script).toString();
                    Thread t = Thread.ofVirtual().start(() -> {
                        try {
                            System.out.println("[REFRESH] " + rel);
                            Process p = new ProcessBuilder("jbang", "--fresh", script.getFileName().toString())
                                    .directory(script.getParent().toFile())
                                    .inheritIO()
                                    .start();
                            processes.add(p);
                            p.waitFor();
                            processes.remove(p);
                        } catch (Exception e) {
                            System.err.println("[REFRESH] ERROR " + rel + ": " + e.getMessage());
                        }
                    });
                    threads.add(t);
                }
            }
        }

        for (Thread t : threads)
            t.join();

        processes.forEach(Process::destroyForcibly);
        System.out.println("\n[REFRESH] Done.");
    }
}
