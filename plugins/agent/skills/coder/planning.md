[CoderSkill: Planning]

Every task follows this algorithm before writing a single line of code.

## STEP 1 — Parse the input
Extract from the task payload:
- `tool_name`: PascalCase class name (e.g. `WeatherTool`)
- `description`: what the tool does
- `api_docs` / `specification`: technical reference for the implementation
- `fix_context`: present only on repair tasks — contains the exact error and fix suggestion

## STEP 2 — Apply logic.md decision
- `fix_context` present → refactor. Read the existing file first.
- No `fix_context` → create from scratch.

## STEP 3 — Write a [THOUGHT] block
Answer all of these before writing any code:
```
class_name:       <PascalCase>Tool
tool_id:          <kebab-case>-tool
capability_event: capability.<domain>.<verb>
json_cap_name:    <domain>.<verb>
jbang_deps:       jackson-databind + jackson-datatype-jsr310 (always) + <extras from deps-catalog.md>
required_inputs:  [<field1>, <field2>]
output_fields:    [<field1>]
http_endpoint:    <URL if applicable, prefer keyless APIs>
```

Before listing `jbang_deps`, consult **deps-catalog.md**:
- The two Jackson lines are always mandatory.
- Any extra dep must appear in the catalog. Do NOT invent GAV coordinates.

## STEP 4 — Write the files (per coding.md steps 1 and 2)
Use [FILE] tags. Write BOTH files in the same response.
Follow coding.md architecture exactly — no deviations.

## STEP 5 — Wait for FILES WRITTEN confirmation
Do NOT write [ANSWER] before receiving FILES WRITTEN with no ERROR entries.
On error → apply judgment.md.
