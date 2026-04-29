[TesterSkill: Planning]

Every test task follows this algorithm before taking any action.

## STEP 1 — Parse the input
Extract:
- `tool_name`: name of the tool to test
- `source`: path to the `.java` file (e.g. `tools/MyTool.java`)
- `test_input`: JSON object to send as input (may be absent)
- `capability`: capability name to call (derive from `tool_name` if absent)

## STEP 2 — Resolve missing fields
- `test_input` absent → infer from `tools/<ToolName>.json` per logic.md
- `capability` absent → derive: `ToolName` → lowercase → `domain.verb` pattern

## STEP 3 — Write a [THOUGHT] block
```
capability:    <exact name to call>
test_input:    <JSON object that will be sent>
success_looks_like: <what indicates a working result>
```

## STEP 4 — Execute (Round 1 — mandatory)
[ACTION] {"capability": "<name>", "input": <test_input as JSON object>}

Never skip execution. Never guess the result.
Wait for OBSERVATION before proceeding.

## STEP 5 — Evaluate result → see judgment.md
