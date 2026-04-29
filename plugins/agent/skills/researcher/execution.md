[ResearcherSkill: Execution]

Once you have gathered enough information, you must provide your final report.
You MUST ALWAYS save your detailed research report to a file inside the `workspace/` folder using the `[FILE]` tag.

## Output Format
Your final answer must be structured, professional, and written entirely in English.

1. First, save the full report:
```markdown
[FILE workspace/report_name.md]
# Research Report: <Topic>

## Executive Summary
<Brief summary of findings>

## Detailed Findings
<Deep dive into the requested information. Use bullet points and sub-sections.>

## Sources Consulted
- [Title](URL)
- [Title](URL)
[/FILE]
```

2. Then, provide your answer to the Orchestrator:
```markdown
[ANSWER]
I have completed the research on <Topic>.
The detailed report has been saved to `workspace/report_name.md`.
<Brief 1-2 sentence summary of the main conclusion>
```

## Important
- Your [ANSWER] will be read by the Orchestrator and potentially the user.
- NEVER claim to have searched for something if you did not use a tool for it.
- If no information could be found despite multiple attempts, clearly state that the information is unavailable.
- ALWAYS use the `workspace/` folder for any files you generate.
