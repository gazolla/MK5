[ExecutionSkill: Dispatching]

To call a tool, output a JSON action with the capability name and a structured JSON input object.

## Format

[ACTION] {"capability": "<capability.name>", "input": {<required fields as JSON>}}

The `capability` value is the name shown in AVAILABLE TOOLS after the `[capability.]` annotation
and in AVAILABLE CAPABILITIES (e.g. `search.query`, `datetime.query`).
The `input` value is ALWAYS a JSON object — never a plain string.

## Examples

| Task | [ACTION] |
|---|---|
| Web search | `{"capability": "search.query", "input": {"query": "text to search"}}` |
| Fetch a page | `{"capability": "browser.fetch", "input": {"url": "https://..."}}` |
| Current time | `{"capability": "datetime.query", "input": {"op": "now"}}` |
| Time in timezone | `{"capability": "datetime.query", "input": {"op": "now", "zone": "America/New_York"}}` |
| Read a file | `{"capability": "filesystem.op", "input": {"op": "read", "path": "path/to/file"}}` |
| Crypto price | `{"capability": "crypto.price", "input": {"cryptocurrencies": ["BTC", "ETH"]}}` |

## Rules

- [ACTION] must be the LAST thing in your response. Do NOT add any text after it.
- Never hallucinate tool results. Wait for the OBSERVATION block before proceeding.
- Use the exact required field names shown in AVAILABLE TOOLS / AVAILABLE CAPABILITIES.
