[CoderSkill: Reference Pattern]

Follow this exact pattern for every tool. Do NOT deviate from the structure below.

## Complete tool example (copy and adapt)

[FILE tools/ExampleTool.java]
///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION Fetches exchange rate for a given currency pair.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class ExampleTool extends ToolPlugin {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    ExampleTool() { super("example-tool", "capability.example.op"); }

    public static void main(String[] args) throws Exception { new ExampleTool().start(); }

    @Override
    protected Object execute(JsonNode input) throws Exception {
        String param = input.path("param").asText("").trim();
        if (param.isBlank()) throw new IllegalArgumentException("missing required field 'param'");

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.example.com/data?q=" + param))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json")
                .GET().build();

        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new RuntimeException("HTTP " + resp.statusCode());

        ObjectNode out = Event.MAPPER.createObjectNode();
        out.put("result", resp.body());
        return out;
    }
}
[/FILE]

[FILE tools/ExampleTool.json]
{
  "id": "example-tool",
  "type": "tool",
  "version": "1",
  "description": "One sentence describing what this tool does.",
  "lifecycle": "on-demand",
  "runtime": "jbang",
  "file": "ExampleTool.java",
  "status": "ready",
  "capabilities": [
    {
      "name": "example.op",
      "description": "Short description of this capability.",
      "input": { "required": ["param"], "optional": [] },
      "output": ["result"]
    }
  ],
  "tags": ["tag1"]
}
[/FILE]

## Critical rules checklist

- [ ] Class extends `ToolPlugin` — NEVER a standalone `main` with `System.in`
- [ ] Three `//SOURCES` lines present: `Event.java`, `BasePlugin.java`, `ToolPlugin.java`
- [ ] Constructor: `super("kebab-id", "capability.domain.verb")`
- [ ] `main()` is exactly: `new ToolName().start()`
- [ ] `execute()` reads from `JsonNode input` — NOT stdin
- [ ] `execute()` returns `String` or `ObjectNode` — NOT `System.out.println()`
- [ ] Errors: `throw new IllegalArgumentException(...)` — NOT `System.exit(1)`
- [ ] JSON `"id"` matches constructor arg 1 (kebab-case)
- [ ] JSON `"type": "tool"` present
- [ ] JSON `"lifecycle": "on-demand"` present
- [ ] JSON `"status": "ready"` present
- [ ] JSON `capabilities[0].name` = constructor arg 2 minus `capability.` prefix
- [ ] JSON `capabilities[0].input.required[]` lists all mandatory input fields
- [ ] `inputDescription` / `outputDescription` NOT used — replaced by `capabilities[].input`/`output`
