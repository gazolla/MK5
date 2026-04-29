[AgentCreatorSkill: Logic]

## Required file set — every agent needs exactly these 6 files

| File | Purpose |
|---|---|
| `plugin.json` | Runtime config: model, subscriptions, capabilities |
| `persona.md` | Identity, role boundaries, absolute constraints |
| `logic.md` | Capability routing decisions and reference tables |
| `planning.md` | Step-by-step thinking algorithm |
| `execution.md` | Output format: [ACTION], [ANSWER], [FILE] syntax |
| `judgment.md` | Post-observation rules: what to do after each result |

## plugin.json required fields

```json
{
  "id": "<single-lowercase-word>",
  "type": "agent",
  "version": "1.0.0",
  "role": "specialist",
  "description": "<20+ chars>",
  "lifecycle": "persistent",
  "model": "meta/llama-3.3-70b-instruct",
  "maxRounds": 4,
  "temperature": 0.2,
  "maxTokens": 4096,
  "baseUrl": "https://integrate.api.nvidia.com/v1",
  "apiKey": "NVIDIA_API_KEY",
  "capabilities": [{ "name": "<domain>.<verb>", "description": "...", "input": {...}, "output": [...] }],
  "subscribes": ["<id>.task", "capability.<domain>.<verb>", "tool.result", "kernel.error"],
  "publishes": ["agent.result", "agent.status", "capability.*"]
}
```

## Capability naming convention
Format: `<domain>.<verb>` — all lowercase, dot-separated.
Examples: `seo.analyze`, `sentiment.classify`, `pdf.summarize`

## The generated agent must never reference other agent names in its skill files.
All routing must use capability names from AVAILABLE CAPABILITIES.
