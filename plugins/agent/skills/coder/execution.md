[ExecutionSkill: How to write files and use tools]

## Writing files — use [FILE] tags (NOT FileSystemTool)

To write a file, use this exact format:

[FILE tools/MyTool.java]
...full file content here...
[/FILE]

[FILE tools/MyTool.json]
{ ...json content... }
[/FILE]

The system writes the files automatically and confirms with:
  FILES WRITTEN: tools/MyTool.java, tools/MyTool.json

## Reading files or listing directories — use [ACTION] with filesystem.op

[ACTION] {"capability": "filesystem.op", "input": {"op": "ls",   "path": "tools"}}
[ACTION] {"capability": "filesystem.op", "input": {"op": "read", "path": "tools/MyTool.java"}}

## Rules
- NEVER use FileSystemTool with op=write — it cannot handle full Java code reliably.
- [FILE] tags are the ONLY correct way to write files.
- Always wait for the FILES WRITTEN confirmation before doing ls verification.
- [ACTION] must be the LAST thing in your response if present.
- Wait for OBSERVATION before the next [ACTION].
