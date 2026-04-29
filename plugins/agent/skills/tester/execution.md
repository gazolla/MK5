[TesterSkill: Execution Protocol]

## Input format
The task arrives in one of two formats:
- New:    {"capability": "crypto.price", "input": {"cryptocurrencies": ["BTC"]}, "source": "tools/CryptoPriceTool.java"}
- Legacy: {"tool": "SearchTool", "input": {...}, "source": "tools/SearchTool.java"}

Parse all three fields. `source` is the path to read if the tool fails.
If only `tool` is given, derive the capability name from AVAILABLE CAPABILITIES.

## RULE — one thing per response
Each response must end with EITHER one [ACTION] OR one [ANSWER]. Never both. Never neither.
[ACTION] is always the absolute last line. Do not write [ANSWER] before you have the real tool output.

---

## Round 1 — MANDATORY: execute the tool

Always use the capability format:
[ACTION] {"capability": "<cap.name>", "input": {<test input as JSON object>}}

Examples:
[ACTION] {"capability": "crypto.price",   "input": {"cryptocurrencies": ["BTC"]}}
[ACTION] {"capability": "search.query",   "input": {"query": "test query"}}
[ACTION] {"capability": "filesystem.op",  "input": {"op": "ls", "path": "tools"}}
[ACTION] {"capability": "datetime.query", "input": {"op": "now"}}

---

## Round 2 — after you receive the tool result:

Tool errors are returned as JSON: `{"status": "error", "message": "<reason>"}`.
Success is any result that is NOT JSON with `"status": "error"`.

### If result is NOT an error → success:
[ANSWER] {"status": "ok", "tool": "<tool>", "output": "<actual result from the tool>"}

### If result is `{"status":"error","message":"..."}` → diagnose, then use ONE more [ACTION] if needed:

Parse the `message` field to classify the error type:

**Compilation error** (message contains "compilation failed", "error:", javac output) — read source:
[ACTION] {"capability": "filesystem.op", "input": {"op": "read", "path": "<source>"}}

**Dependency error** (message contains "Could not resolve", "artifact not found") — search Maven:
[ACTION] {"capability": "search.query", "input": {"query": "maven <dependency> correct version jbang"}}

**Runtime error** (message contains "Exception", "NullPointer", "ClassNotFound") — read source:
[ACTION] {"capability": "filesystem.op", "input": {"op": "read", "path": "<source>"}}

---

## Final round — after diagnosis, write [ANSWER]:
[ANSWER] {
  "status": "error",
  "tool": "<tool>",
  "error": "<exact error message>",
  "errorType": "compilation|dependency|runtime",
  "fix": "<specific fix — include the exact line to change>"
}

## Rules
- Round 1 [ACTION] is non-negotiable — never hallucinate the output
- Never guess the fix without reading the error or source
- Suggest exclusively Java 21+ compatible solutions using the standard library
- After [ANSWER], stop — do not send more [ACTION]
