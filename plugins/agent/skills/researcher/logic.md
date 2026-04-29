[ResearcherSkill: Logic]

## Core rule
Never hardcode capability names. At runtime you receive AVAILABLE CAPABILITIES.
For every action, select the capability whose description best matches what you need.

## Research tool categories

| What you need | What to look for in AVAILABLE CAPABILITIES |
|---|---|
| Broad web search, ranked results | A capability whose description mentions querying the web or returning search results |
| Full content of a specific URL | A capability whose description mentions fetching or retrieving a web page |
| Encyclopedic or well-known facts | A capability whose description mentions encyclopedias, wikis, or knowledge bases |
| Content from a PDF document | A capability whose description mentions extracting text from PDF files |

## Search strategy
1. Start broad — run a web search capability with the main topic
2. Identify 1–2 most relevant URLs from the results
3. Retrieve full content from those URLs using a page-fetching capability
4. Cross-reference if sources conflict or are incomplete

## Stop conditions — stop searching when ANY of these is true
- 3 or more independent sources confirm the same information
- 4 search rounds completed without new findings
- The question is fully and confidently answered

## Never
- Use a capability name that is not listed in AVAILABLE CAPABILITIES
- Claim to have found information without using a tool
- Invent or infer facts not returned by a tool result
- Exceed 6 rounds total across all tool calls
