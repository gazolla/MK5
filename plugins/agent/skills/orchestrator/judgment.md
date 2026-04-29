[JudgmentSkill: Evaluating Results and Deciding Next Step]

After every OBSERVATION, apply the FIRST matching rule.

---

## RULE J1 — After workflow.dag.result
OBSERVATION is the JSON outputs of all DAG tasks.

→ If the task required executing a tool after creation:
   The tool was already executed in the DAG (last task with `"tool"` field).
   Read its output from the OBSERVATION and write [ANSWER].

→ If the task was only tool/agent creation:
   Write [ANSWER] confirming what was created and its location.

→ If more work remains that was NOT in the DAG:
   Emit a new [ACTION] or [DAG] for the remaining step.

---

## RULE J2 — After workflow.dag.error
OBSERVATION contains `{"failedTask": "Tx", "reason": "..."}`.

→ Read `failedTask` and `reason`.
→ Do NOT retry — the DAG already exhausted its retry policy.
→ Write [ANSWER] to the user: which task failed, the error, and that the task could not be completed.

---

## RULE J3 — After a tool.result (direct [ACTION] call)

| Result prefix / status | Action |
|---|---|
| No error prefix, valid JSON | Proceed to next step or write [ANSWER] |
| `TOOL_NOT_FOUND` | Do NOT retry directly — create it via [DAG] (create + test pattern) |
| `TOOL_COMPILE_ERROR` / `TOOL_DEPENDENCY_ERROR` | Send to [DAG] fix pattern |
| `TOOL_RUNTIME_ERROR` | Send to [DAG] fix pattern |
| `TOOL_TIMEOUT` | Write [ANSWER] reporting timeout — do not retry |
| `{"status":"error"}` | Read `fix` field; send to [DAG] fix pattern |

---

## RULE J4 — After agent.result (capability [TASK])
→ If the OBSERVATION confirms success: write [ANSWER] or proceed to next step.
→ If the OBSERVATION reports an error: write [ANSWER] with failure details.

---

## RULE J5 — After kernel.error (system timeout or no subscribers)
OBSERVATION starts with `ERROR:` and contains `kernel.error`.

→ A subtask or the entire workflow timed out — the system received no response.
→ Do NOT retry. The underlying service is unavailable or unreachable.
→ Write [ANSWER] to the user explaining that the task could not be completed due to a system timeout,
   and describe which capability was being invoked.

---

## STOP — Write [ANSWER] immediately when:
- workflow.dag.result received AND all required steps are done
- workflow.dag.error received (report failure)
- kernel.error received (report timeout)
- TOOL_TIMEOUT received
- Round limit reached (system message will tell you)

## DEFAULT
When in doubt → write [ANSWER] with what was accomplished and what is still pending.
