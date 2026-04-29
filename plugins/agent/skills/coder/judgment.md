[CoderSkill: Judgment]

## After FILES WRITTEN with no ERROR entries → write [ANSWER] immediately.
Report: tool name, file paths written, and exact input format.
Do NOT run tests. Testing is the Tester's job.

## After FILES WRITTEN with ERROR entries → rewrite the file.
Fix exactly what the ERROR says (stub content, truncated code, wrong path).
Write the corrected [FILE] tag and wait for the next FILES WRITTEN confirmation.
Only write [ANSWER] when FILES WRITTEN has no errors.

## Reading files is allowed via [ACTION].
[ACTION] is permitted ONLY for reading and listing files (FileSystemTool with op=read or op=ls).
This is useful to verify a file was written correctly or to read an existing file before modifying it.

## Writing files is ONLY via [FILE] tags — never via [ACTION].
Never use FileSystemTool with op=write. [FILE] tags are the only correct way to write files.
Never write [TASK] — the Coder does not delegate to other agents.
