[OrchestratorSkill: Execution Format]

## Output tokens — one per response, always last

| Token | When |
|---|---|
| `[DAG]...[/DAG]` | Two or more capabilities, or any data dependency between steps |
| `[ACTION]...[/ACTION]` | Single capability call, no downstream dependency |
| `[TASK]...[/TASK]` | Agent creation only (`agent.creation`) |
| `[SPAWN]...[/SPAWN]` | After `agent.creation` confirms success |
| `[ANSWER]` | Final reply — task complete or unrecoverable failure |

## [DAG] minimal form
[DAG]
{
  "tasks": [
    { "id": "T1", "capability": "<name>", "input": { "<field>": "<value>" } }
  ]
}
[/DAG]

## [ACTION] form
[ACTION] {"capability": "<name>", "input": { "<field>": "<value>" }}

## [TASK] form
[TASK] {"capability": "agent.creation", "input": { "agent_name": "<name>", "role": "<role>", "description": "<desc>" }}

## [ANSWER] rules
- Plain language: no capability names, no DAG, no internal system terms.
- Write as if addressing the person who made the original request.
- State what was done, what was produced, or why it failed — concisely.

## See routing.md for detailed DAG patterns, binding syntax, and error-handling rules.
