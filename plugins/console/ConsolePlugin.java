///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../../shared/Event.java
//DESCRIPTION MK3 Console Plugin (UDS)

import java.util.Map;
import java.util.Scanner;
import java.util.UUID;
import java.util.concurrent.Executors;

public class ConsolePlugin {

    private static final String SOCKET = Event.DEFAULT_SOCKET;

    public static void main(String[] args) throws Exception {
        System.out.println("[CONSOLE] Starting...");

        var config = Event.loadConfig("plugin.json");
        var sessionId = UUID.randomUUID().toString(); // isolates this user's LLM conversation history

        Event.connectAndRun(SOCKET, config, (in, out) -> {
            System.out.println("[CONSOLE] Session: " + sessionId);
            System.out.println("[CONSOLE] Type 'exit' to quit.");
            System.out.println("[CONSOLE] Commands: /tool <Name> [input]  /workflow <name> [input]");
            System.out.println("[CONSOLE]           /tool-creator <desc>  /workflow-creator <desc>");
            System.out.println("[CONSOLE]           /plugin-creator <desc>  /agent-creator <desc>");
            System.out.println("[CONSOLE] Legacy:   !ToolName [input]  (direct tool invoke)");

            // Separate thread to receive events from kernel without blocking input
            var receiver = Executors.newVirtualThreadPerTaskExecutor();
            receiver.submit(() -> {
                try {
                    String line;
                    while ((line = in.readLine()) != null) {
                        Event ev = Event.MAPPER.readValue(line, Event.class);
                        switch (ev.type()) {
                            case "chat.response" -> {
                                System.out.println("\n[AI] " + ev.payload());
                                System.out.print("\nYou: ");
                            }
                            case "command.result" -> {
                                System.out.println("\n[CMD] " + ev.payload());
                                System.out.print("\nYou: ");
                            }
                            case "chat.prompt" -> {
                                if (!config.id().equals(ev.source())) {
                                    System.out.println("\n[OTHER USER] " + ev.payload());
                                    System.out.print("You: ");
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[CONSOLE] Error reading from kernel: " + e.getMessage());
                }
            });

            try (var scanner = new Scanner(System.in)) {
                System.out.print("You: ");
                while (true) {

                    String input = scanner.nextLine().trim();
                    if (input.isEmpty())
                        continue;
                    if ("exit".equalsIgnoreCase(input) || "quit".equalsIgnoreCase(input))
                        break;

                    Event event;
                    if (input.startsWith("/")) {
                        // Slash command → CommandRouter
                        String[] parts   = input.split("\\s+", 2);
                        String command   = parts[0].toLowerCase();
                        String cmdArgs   = parts.length > 1 ? parts[1].trim() : "";
                        String payload   = Event.MAPPER.writeValueAsString(
                                Map.of("command", command, "args", cmdArgs));
                        event = Event.withSession("command.request", payload, config.id(), sessionId);
                    } else if (input.startsWith("!")) {
                        // Legacy: !ToolName [input] → same as /tool ToolName [input]
                        String rest    = input.substring(1);
                        String payload = Event.MAPPER.writeValueAsString(
                                Map.of("command", "/tool", "args", rest));
                        event = Event.withSession("command.request", payload, config.id(), sessionId);
                    } else {
                        event = Event.withSession("chat.prompt", input, config.id(), sessionId);
                    }

                    out.write(Event.MAPPER.writeValueAsString(event));
                    out.newLine();
                    out.flush();
                }
            } finally {
                receiver.shutdownNow();
            }
        });

        System.out.println("[CONSOLE] Exited.");
    }
}
