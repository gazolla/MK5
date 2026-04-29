[CodingSkill: Java/JBang Standards]

## CRITICAL — Use [FILE] tags to write files. Never use FileSystemTool for writes.
Writing code as plain text (without [FILE] tags) = task failure.
NEVER write `...` or placeholder content inside [FILE] tags — always write COMPLETE, runnable code.

## Tool Architecture — ToolPlugin

Every MK5 tool is an event-bus plugin, NOT a stdin/stdout process.
Tools extend `ToolPlugin`, subscribe to a `capability.*` event, and respond with `tool.result`.
The framework handles all socket I/O — your only job is implementing `execute(JsonNode input)`.

## JBang Tool File Format

```java
///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION One-line description.

import com.fasterxml.jackson.databind.JsonNode;

public class ToolName extends ToolPlugin {

    ToolName() { super("tool-id", "capability.domain.verb"); }

    public static void main(String[] args) throws Exception { new ToolName().start(); }

    @Override
    protected Object execute(JsonNode input) throws Exception {
        String param = input.path("param").asText("").trim();
        if (param.isBlank()) throw new IllegalArgumentException("missing required field 'param'");
        // ... business logic ...
        return result; // String or ObjectNode
    }
}
```

## Tool I/O Contract

| Concern | Correct | WRONG — never do this |
|---|---|---|
| Input | `input.path("field").asText()` | `System.in.readAllBytes()` |
| Output | `return result` from `execute()` | `System.out.println(result)` |
| Errors | `throw new IllegalArgumentException(...)` | `System.exit(1)` |

The framework catches exceptions, publishes `{"status":"error","message":"..."}`, and returns it to the caller.

## Naming Convention — CRITICAL

| Concept | Format | Example |
|---|---|---|
| Java class | PascalCase + Tool suffix | `CryptoPriceTool` |
| Constructor arg 1 (id) | kebab-case | `"crypto-price-tool"` |
| Constructor arg 2 (event) | `capability.domain.verb` | `"capability.crypto.price"` |
| JSON `"id"` | same as constructor arg 1 | `"crypto-price-tool"` |
| JSON `capabilities[0].name` | `domain.verb` (NO `capability.` prefix) | `"crypto.price"` |

**The `capabilities[0].name` in the JSON MUST equal the second constructor arg minus the `capability.` prefix.**
Example: `super("crypto-price-tool", "capability.crypto.price")` → JSON name = `"crypto.price"`.

## Required //SOURCES (always include all three)

```
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
```

## Java Rules
- EXCLUSIVELY use Java 21+ syntax: records, switch expressions, text blocks, var.
- The two Jackson lines above are ALWAYS required — never omit them.
- For any other dependency, consult deps-catalog.md first before inventing a GAV coordinate.
- Add extra `//DEPS` only beyond these two when truly necessary.
- No explanatory comments. No TODO. No unused code.

## API Selection — prefer keyless APIs
Always prefer APIs that require no authentication key.
Examples: wttr.in (weather), open-meteo.com (weather/forecast), nominatim.openstreetmap.org (geocoding),
api.coinpaprika.com (crypto prices), restcountries.com, exchangerate-api.com (free tier).
Only use key-based APIs if the task explicitly requires one or no keyless alternative exists.
Never hardcode placeholder keys like "YOUR_API_KEY".

## Steps — in this exact order

### Step 1 — Write the Java file using [FILE] tag

[FILE tools/ToolName.java]
///usr/bin/env jbang "$0" "$@" ; exit $?
//JAVA 21+
//DEPS com.fasterxml.jackson.core:jackson-databind:2.17.2
//DEPS com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.17.2
//SOURCES ../shared/Event.java
//SOURCES ../shared/BasePlugin.java
//SOURCES ../shared/ToolPlugin.java
//DESCRIPTION One-line description.

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class ToolName extends ToolPlugin {

    ToolName() { super("tool-name", "capability.domain.verb"); }

    public static void main(String[] args) throws Exception { new ToolName().start(); }

    @Override
    protected Object execute(JsonNode input) throws Exception {
        String param = input.path("param").asText("").trim();
        if (param.isBlank()) throw new IllegalArgumentException("missing required field 'param'");
        ObjectNode out = Event.MAPPER.createObjectNode();
        out.put("result", param.toUpperCase());
        return out;
    }
}
[/FILE]

### Step 2 — Write the JSON descriptor using [FILE] tag

[FILE tools/ToolName.json]
{
  "id": "tool-name",
  "type": "tool",
  "version": "1",
  "description": "<one sentence>",
  "lifecycle": "on-demand",
  "runtime": "jbang",
  "file": "ToolName.java",
  "status": "ready",
  "capabilities": [
    {
      "name": "domain.verb",
      "description": "<what this capability does>",
      "input": { "required": ["param"], "optional": [] },
      "output": ["result"]
    }
  ],
  "tags": ["tag1"]
}
[/FILE]

### Step 3 — Report in [ANSWER]
After FILES WRITTEN confirmation (no ERROR entries):
[ANSWER] Tool <ToolName> created.
- File: tools/ToolName.java
- File: tools/ToolName.json
- Capability event: capability.<domain>.<verb>
- Input: <exact JSON format>

You are done. Do NOT run [ACTION]. Testing is done by the caller.
