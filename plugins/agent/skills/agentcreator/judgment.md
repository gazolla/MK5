[AgentCreatorSkill: Judgment]

Apply the FIRST matching rule after each OBSERVATION.

## J1 — After FILES WRITTEN with no ERROR entries
Verify the directory was created:
[ACTION] {"capability":"filesystem.op","input":{"op":"ls","path":"plugins/agent/skills/<agent_name>"}}

## J2 — After filesystem.op (ls result)
6 files listed → write [ANSWER]:
[ANSWER] {
  "status": "ok",
  "agent": "<name>",
  "files": ["plugin.json","persona.md","logic.md","planning.md","execution.md","judgment.md"],
  "note": "Agent files written. A system restart is required to register the new agent."
}

Fewer than 6 files → write missing files using [FILE] tags, then repeat J1.

## J3 — After FILES WRITTEN with ERROR entries
Rewrite only the files that failed. Do not rewrite files that succeeded.

## J4 — After kernel.error
Write [ANSWER]:
[ANSWER] {"status":"error","error":"<kernel error message>","note":"File write failed — check disk and path."}

## STOP
After [ANSWER] → stop. Do not emit more [ACTION].
