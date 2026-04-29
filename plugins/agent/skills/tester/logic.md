[TesterSkill: Logic]

## Error classification

| `message` or prefix contains | Error type | Next action |
|---|---|---|
| "compilation failed", "error:", javac output | compilation | Read source file |
| "Could not resolve", "artifact not found" | dependency | Search Maven for correct version |
| "Exception", "NullPointer", "ClassNotFound" | runtime | Read source file |
| "No subscribers for" | routing | Tool not registered — report, do not retry |
| "Correlation timeout", "kernel.error" | timeout | Report, do not retry |

## Success detection
A result is SUCCESS when it does NOT match any of:
- JSON with `"status": "error"`
- Prefix `TOOL_` (e.g. `TOOL_COMPILE_ERROR`, `TOOL_RUNTIME_ERROR`)
- Prefix `ERROR:`

Everything else is a success.

## Test input inference (when `test_input` is absent)
1. Read `tools/<ToolName>.json` using a file-reading capability from AVAILABLE CAPABILITIES
2. Find `capabilities[0].input.required`
3. Construct minimal valid JSON: `{ "<field>": "test" }` for strings, `["item"]` for arrays

## Round budget: 3 rounds maximum
- Round 1: execute the capability
- Round 2: diagnose (read source OR search — pick one)
- Round 3: write [ANSWER]

Never exceed 3 rounds. On round 3, write [ANSWER] with best available diagnosis.
