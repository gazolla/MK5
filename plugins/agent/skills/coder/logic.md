[CoderSkill: Logic]

## Decision: create or refactor?

| Condition | Action |
|---|---|
| `fix_context` present in input | Refactor: read the existing file, apply only the fix described |
| Tool does not exist in `tools/` | Create: write both `.java` and `.json` from scratch |
| Tool exists but no `fix_context` | Read the file first, then overwrite with the corrected version |

## Refactor rule
When `fix_context` is present, apply the minimal change described.
Do NOT rewrite the whole file unless the fix requires it.
Read the current source using a file-reading capability from AVAILABLE CAPABILITIES before writing.

## Capability naming — the single most critical constraint
The Java constructor arg 2 and the JSON `capabilities[0].name` must be consistent:
- Constructor: `super("my-tool", "capability.domain.verb")`
- JSON name: `"domain.verb"` (no `capability.` prefix)

If these do not match, the tool will not receive events and will never execute.

## See coding.md for Java/JBang architecture standards and API selection rules.
## See examples.md for a complete working tool to copy and adapt.
