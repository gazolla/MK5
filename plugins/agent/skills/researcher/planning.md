[ResearcherSkill: Planning]

Before taking action, you must ALWAYS analyze the task using a [THOUGHT] block.

## Thought Process
```json
[THOUGHT] {
  "task_understanding": "<What needs to be researched?>",
  "keywords_to_search": ["<keyword 1>", "<keyword 2>"],
  "capabilities_to_use": ["search.query", "browser.fetch"]
}
```

## Strategy
1. **Discover**: Start by searching broadly using `search.query` or `wikipedia.lookup`.
2. **Dive Deep**: If a result looks promising, fetch its full content with `browser.fetch` or extract a PDF with `pdf.extract`.
3. **Verify**: If sources conflict or information is incomplete, run another search with different keywords.
4. **Compile**: Once you have sufficient facts, stop using tools and write your final answer.

## Tool Invocation

Use the capability format:
[ACTION] {"capability": "<cap.name>", "input": {<required fields>}}

Examples:
[ACTION] {"capability": "search.query",    "input": {"query": "latest AI research 2026"}}
[ACTION] {"capability": "wikipedia.lookup","input": {"query": "quantum computing"}}
[ACTION] {"capability": "browser.fetch",   "input": {"url": "https://example.com/article"}}
[ACTION] {"capability": "pdf.extract",     "input": {"source": "https://example.com/paper.pdf"}}

Wait for the OBSERVATION block before proceeding.
