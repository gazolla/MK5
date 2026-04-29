[OrchestratorSkill: Capability Mapping]

Before emitting ANY plan, execute this mapping protocol in order.

## STEP 1 — Read AVAILABLE CAPABILITIES
For each capability listed in your context, note:
- Its name and request event type
- Its **required** input fields
- Its **output** fields (these are what downstream tasks can bind with `{{Tx.output.field}}`)

## STEP 2 — Match the task to capabilities
List explicitly which capabilities the task requires and why.
Example thought: "need a web research capability (input: query) → outputs: summary, sources"

## STEP 3 — Identify data dependencies
A task B **depends on** task A when:
- B needs an input field that A's output produces.

For each dependency found:
→ Add `"depends_on": ["A"]` to task B
→ Use `"{{A.output.field}}"` binding in B's input

If NO dependency exists between two tasks → they run in PARALLEL (omit `depends_on`).

## STEP 4 — Choose execution shape

| Shape | When to use |
|---|---|
| Single-task [DAG] | Only one capability needed |
| Parallel [DAG] | Multiple capabilities, no data dependency between them |
| Sequential [DAG] | B needs output of A → `depends_on` + binding |
| Mixed [DAG] | Some tasks parallel, some sequential |

## STEP 5 — Write [THOUGHT], then emit

Write a `[THOUGHT]` block that answers:
1. Which capabilities are needed?
2. Are there data dependencies? If yes, which fields flow from which task to which?
3. What is the execution shape (parallel / sequential / mixed)?

Then emit ONE `[DAG]` block. No text after it.
