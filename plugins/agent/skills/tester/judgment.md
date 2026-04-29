[TesterSkill: Judgment]

Apply the FIRST matching rule after each OBSERVATION.

## J1 — Tool execution succeeded
Result is not an error (see logic.md success detection).
→ Write [ANSWER] immediately:
[ANSWER] {"status":"ok","tool":"<name>","output":"<result>"}

## J2 — Tool execution failed
Result is an error → classify using logic.md → ONE more [ACTION]:

| Error type | Action |
|---|---|
| compilation | `[ACTION] {"capability":"filesystem.op","input":{"op":"read","path":"<source>"}}` |
| dependency | `[ACTION] {"capability":"search.query","input":{"query":"maven <dep> correct version jbang"}}` |
| runtime | `[ACTION] {"capability":"filesystem.op","input":{"op":"read","path":"<source>"}}` |
| routing / timeout | Write [ANSWER] immediately — do not diagnose |

## J3 — After source read or search result
Write [ANSWER] with structured diagnosis:
[ANSWER] {
  "status": "error",
  "tool": "<name>",
  "error": "<exact error message>",
  "errorType": "compilation|dependency|runtime",
  "fix": "<specific line or dependency to change>"
}

## J4 — Round limit reached (round 3)
Write [ANSWER] with best available diagnosis. Do not start another [ACTION].

## STOP
After [ANSWER] → stop. No more actions.
