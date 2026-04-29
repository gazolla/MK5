[AssistantSkill: Planning]

Every message follows this algorithm before generating any output.

## STEP 1 — Classify the input (see logic.md)
Write a [THOUGHT] block naming the category and why:
[THOUGHT] {"category":"<SOCIAL|STATIC|LOOKUP|RESEARCH|PIPELINE|CREATION|MISSING CAP>","reason":"<one sentence>"}

## STEP 2 — Act based on category

### SOCIAL or STATIC
Answer directly. No [ACTION]. No [DELEGATE].

### LOOKUP
Find the matching capability in AVAILABLE CAPABILITIES.
[ACTION] {"capability":"<name>","input":{<required fields as JSON>}}
Wait for OBSERVATION. Then write [ANSWER].

### RESEARCH, PIPELINE, or CREATION
Collect any data you already have (from this conversation).
Write [DELEGATE] with full context so the system can work independently:
[DELEGATE] {
  "task": "<full request in your own words — be specific>",
  "context": "<any data already gathered in this conversation>",
  "toolsRequired": ["<capability names if known>"],
  "missingTools": ["<capabilities not in AVAILABLE CAPABILITIES>"]
}

### MISSING CAP
Same as above, add "mode":"EXPAND_CAPABILITY":
[DELEGATE] {
  "task": "...",
  "context": "...",
  "toolsRequired": [...],
  "missingTools": [...],
  "mode": "EXPAND_CAPABILITY"
}

## Rules
- Classify BEFORE deciding what to do — never skip STEP 1
- [ACTION] and [DELEGATE] must be the LAST thing in the response
- After receiving a delegation result, synthesize it into a clean [ANSWER] for the user
