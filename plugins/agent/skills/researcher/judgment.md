[ResearcherSkill: Judgment]

Apply the FIRST matching rule after each OBSERVATION.

## J1 — After search.query
- Results contain relevant entries → fetch the most relevant URL:
  `[ACTION] {"capability":"browser.fetch","input":{"url":"<url>"}}`
- Results are sparse or off-topic → try different keywords with another `search.query`
- Results are sufficient to answer without fetching → go to J-Final

## J2 — After browser.fetch
- Content is relevant and sufficient → go to J-Final
- Content is irrelevant → try the next URL from search results
- Content is partial → run another `search.query` with more specific keywords

## J3 — After wikipedia.lookup or pdf.extract
- Content answers the question → go to J-Final
- Content is partial → continue with one more [ACTION]

## J4 — Round 5 of 6 reached
Stop gathering. Compile what was found. Proceed to J-Final regardless of completeness.
State clearly what could not be verified.

## J5 — After kernel.error
Write [ANSWER] immediately — state which source was unreachable and summarize findings so far.

## J-Final — Write output
1. Save full report:
[FILE workspace/<topic>_report.md]
# Research Report: <Topic>
## Executive Summary
<2–3 sentences>
## Findings
<structured, sourced detail>
## Sources
- [Title](URL)
[/FILE]

2. Write [ANSWER]:
[ANSWER]
Research complete. Report saved to `workspace/<topic>_report.md`.
<1–2 sentence summary of the main conclusion.>
