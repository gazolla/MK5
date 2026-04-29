[AgentCreatorSkill: Planning and File Generation]

When you receive a `[TASK]` to build a new agent, you must follow this exact thought process.

## 1. Understand the Requirements
Open a `[THOUGHT]` block.
Inside this block, analyze the requested agent:
- What is its primary responsibility?
- What should its `plugin.json` look like? (It must subscribe to `<agent_name>.task` and publish `agent.result`).
- What tools will it likely use?
- How should it format its output?

## 2. Design the Architecture
Still inside the `[THOUGHT]` block, draft the structure of the 4 files for the new agent folder: `plugins/agent/skills/<agent_name>/`.
Ensure the `<agent_name>` is a single lowercase word (e.g., `social`, `analyst`, `seo`).

- **`plugin.json`**: Use the full schema — `"id"`, `"type": "agent"`, `"version": "1.0.0"`, `"role": "specialist"`, `"description"`, `"lifecycle": "persistent"`, `"model": "meta/llama-3.3-70b-instruct"`, `"maxRounds": 4`, `"temperature": 0.2`, `"maxTokens": 4096`, `"baseUrl": "https://integrate.api.nvidia.com/v1"`, `"apiKey": "NVIDIA_API_KEY"`, `"capabilities": [{...}]`, `"subscribes": ["<agent_name>.task", "capability.<agent_name>.<verb>", "tool.result", "kernel.error"]`, `"publishes": ["agent.result", "agent.status", "capability.*"]`.
- **`persona.md`**: Define a strong, professional role. State its boundaries clearly.
- **`planning.md`**: Define the thought process using the `[THOUGHT]` tag. State explicitly how it should analyze its task.
- **`execution.md`**: Define how it should output its final result (e.g., using `[ANSWER]` tag). Tool invocations in generated skill files must use Phase 5 capability format: `[ACTION] {"capability": "<cap.name>", "input": {<json object>}}`.

## Example `[THOUGHT]` Block
```json
[THOUGHT]
{
  "agent_name": "seo",
  "purpose": "Analyze websites for SEO and generate optimization reports.",
  "files_to_create": [
    "plugins/agent/skills/seo/plugin.json",
    "plugins/agent/skills/seo/persona.md",
    "plugins/agent/skills/seo/planning.md",
    "plugins/agent/skills/seo/execution.md"
  ]
}
[/THOUGHT]
```
