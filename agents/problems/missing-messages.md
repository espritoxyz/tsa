# Expected messages or message-ID sets are missing

Read this when a send you expect from the contract never shows up in the checker's `on_out_message`
or in the SARIF `msgIds`, or when the set of message-ID combinations in the results is smaller than
the contract's code allows.

## How message IDs work

- Each `SENDRAWMSG` gets an identifier in `TvmActionsInterpreter.doSendMsg`:
  - `callstack` is the list of physical locations (`TvmPhysicalInstLocation`) from
    `callStack.stackTrace(stmt)`, with the `SENDRAWMSG` itself last;
  - `timesCallStackWasSeen` is a per-state counter (`TvmState.callstackCounter`) of how many times this
    exact callstack has sent already.
- The ID is `MsgIdentifier.hash()` (the data class `hashCode()`). The debug log prints
  `SENDRAWMSG with id <hash>`. The same hash in many states means the same send site.
- Identifiers are kept per action list in `TvmState.c5IdentifierList` and attached to the parsed actions
  in the action phase (`TvmArtificialInstInterpreter.visitActionPhaseInst`). Reserve actions get
  `C5ActionIdentifier.Reserve` and no message ID.
- In checker runs, `doCallOnOutMessageIfRequired` pushes `msg_id_hash, msg_counter, msg, msg_body,
  receiver, sender` and calls `on_out_message`. A checker can take all six arguments
  (`int msg_id, int counter, cell msg_full, slice msg_body, int receiver_contract_id, int sender_contract_id`)
  or only the top four.
- `TvmState.messageIdentifierMapping` (hash → identifier) is filled in `registerActionPhaseEffect` for every
  message dispatched by a successful action phase, whether or not the checker has `on_out_message`. It is exported as `msgIds` in SARIF (`SarifReport.kt`) for both
  `TvmSymbolicTestFull` and `TvmSymbolicTestShort`.

### When `msgIds` is empty although sends happened

- The action phase failed (the IDs are recorded only after it succeeds).
- The action phase is skipped:
  - `--disable-out-message-analysis` (checker commands);
  - `TvmOptions.enableOutMessageAnalysis = false`, which is the default for the plain `func`/`fift`/`boc`/`tact` analyses;
  - the compute phase ended with an exception;
  - there was no committed state.
- In each of these cases the sends still execute (`SENDRAWMSG with id` is logged), but no message
  reaches the checker and no ID is recorded.

## Symptoms

- Expected `on_out_message` exit codes or checker findings are absent.
- SARIF results have only a prefix of the expected message-ID set (fewer sends than the branch should do).
- One `SENDRAWMSG` location shows up under several different hashes.
- A message ID was executed during the analysis (`SENDRAWMSG with id <n>` in the debug log),
  but no reported execution has it in `msgIds`.

## Executed IDs that never reach the results

A frequent problem, but visible only with debug logs. Look for it when a particularly thorough analysis is
required or when debug logs are available anyway; do not rerun with debug logging just for this.

```bash
grep -ao 'SENDRAWMSG with id -\?[0-9]*' LOG | awk '{print $4}' | sort -u > executed.txt
jq -r '.runs[0].results[].properties.msgIds | keys[]' SARIF | sort -u > reported.txt
comm -23 executed.txt reported.txt   # executed, never reported
```

Each such ID is usually a symptom that a state really went along this path and was then killed somewhere.
Do not dismiss it: investigate why every state that sent it died.

1. Find the states that sent the ID. Every step is logged as `State id: <id>` followed by `Executing: ...`,
   so the sender is the last `State id:` before the `SENDRAWMSG with id <n>` line:

   ```bash
   awk -v id=<n> '/State id: /{s=$NF} index($0, "SENDRAWMSG with id " id){print s}' LOG | sort -u
   ```

2. In the `StateHistoryGraph` dump (see [../debugging-tools.md](../debugging-tools.md)), take these states and
   all their descendants (follow `NewState(stateId=...)` edges): forks after the send carry the message too.
3. For each of them, find how it ended: the `-> Dead by ... (inst ...)` edge gives the instruction where it was
   killed; no terminal edge means it was alive at the stop. Read the log lines of that state just before
   the death (the last `State id: <id>` blocks) for the reason.
4. Map the place of death to a cause with the checklist below, starting from item 2.
   A state that died while the same path should have survived is an engine or checker bug to fix,
   not noise.

## Checklist: where was the expected send lost?

Work through the list in order and stop at the first item that explains the loss.

1. **Was the send executed?** With debug logging, grep `SENDRAWMSG with id`. If it is absent, the branch with
   the send was not reached. Go to [path-selection-and-stopping.md](path-selection-and-stopping.md),
   [loop-and-recursion-limits.md](loop-and-recursion-limits.md) or [solver-unknown.md](solver-unknown.md).
2. **Did the state survive the compute phase?** In the `StateHistoryGraph` dump (see
   [../debugging-tools.md](../debugging-tools.md)), follow the state that sent. A `-> Dead by ... (inst THROW...)` after the
   send means the compute phase failed. Then:
   - inside a `tsa_forbid_failures()` scope, failing executions are dropped right at the failing
     step (`TvmStepScopeManager.stepResult` filters exceptional states when
     `allowFailuresOnCurrentStep` is false);
   - without `COMMIT` the actions of a failed compute phase are discarded anyway.
3. **Was it pruned by the checker?** `tsa_assert` / `tsa_assert_not` inside the assumption scope and
   checker code that throws on unsupported modes kill states on purpose
   (`docs/reference/checker-functions.md`). A `Dead` edge inside checker code, before or after
   `on_out_message`, is pruning, not an engine bug.
   - Do not weaken `tsa_assert` globally. Fix the checker or the assumption instead.
4. **Did the action phase parse the message?** `TvmTransactionInterpreter.parseAndPreprocessMessageAction`
   and `parseMessageInfo` read the action list and the message header with TL-B (`makeCellToSliceTlbNoFork`).
   - A `Dead` edge at `TsaArtificialActionParseInst` or `TsaArtificialHandleMessagesCostInst` points here.
   - So do soft failures such as `TvmSymbolicC5`.
   - So do action-phase failures (`ActionHandlingResult.RealFailure` / `SoftFailure`: insufficient funds,
     incompatible modes, double send of remaining value, constructed message cell overflow).
   - UNKNOWN here is usually TL-B or fee arithmetic. See [tlb-raw-fallback.md](tlb-raw-fallback.md).
5. **Was the state deprioritized or dropped by the selector?**
   - `addr_none` variants of `LDMSGADDR` are `SemanticPriority.LOW` and are **dropped by the CLI unless
     `--analyze-low-priority-states`** is given.
   - Loop limit drops, and timeout with live states: see
     [path-selection-and-stopping.md](path-selection-and-stopping.md).
6. **Did the state die in postprocessing?** See [postprocess-drops.md](postprocess-drops.md).

## Temporary instrumentation

Print the identifier parts next to the existing debug line in `TvmActionsInterpreter`: change
`"SENDRAWMSG with id ${id.hash()}"` to also print `id.callstack` and `id.timesCallStackWasSeen`.
Rebuild the CLI jar (`./gradlew :tsa-cli:shadowJar`) before rerunning. Remove the change afterwards.

## Causes and where to look

| Cause | Where |
|---|---|
| `on_out_message` not called (no handler, no action phase) | `doCallOnOutMessageIfRequired`, `visitActionPhaseInst`, `enableOutMessageAnalysis` |
| Failure after the send | the throwing instruction; `allowFailures` in `TvmInterpreter.step` |
| Checker pruning | the checker source; `TsaCheckerFunctionsInterpreter` |
| Action list or message header not parsed | `TvmTransactionInterpreter.parseAndPreprocessMessageAction`, `parseMessageInfo`, `TlbInternalMessageContent` |
| Same send site, different IDs | callstack contents, see Known limitations |
| LOW-priority states dropped | `TvmSemanticPriorityPathSelector`, `--analyze-low-priority-states` |

## Verification

- Write a small checker test in `tsa-test` (see existing checkers that declare the six-argument
  `on_out_message`, grep `int msg_id, int counter` in `tsa-test/src/test/resources`). Assert the exit
  code or the message count that proves the send reached the handler.
- For ID stability, assert that two paths through the same send site report the same `msg_id`.

## Known limitations

- **The call stack is not unwound on exceptions.**
  - `TvmExceptionsTryInst` saves only `c0`/`c2` into the handler continuation.
  - On a throw, `setFailure` jumps to `c2` (`TsaArtificialJmpToContInst`) without popping the
    `callStack` frames pushed by `CALLDICT` inside the `TRY` body. Only `doMethodReturnJump` pops frames.
  - As a result, a `SENDRAWMSG` in a catch handler or after it gets extra frames in its callstack, and
    one send site produces several different `MsgIdentifier` hashes.
  - Fix location: remember the call stack depth when `TRY` creates the handler and truncate to it
    when jumping to the handler (`TvmExceptionsInterpreter`, `TvmContinuationUtils.kt`). `TRYARGS`
    is not interpreted yet; when it is added, it needs the same treatment.
- **External-out (log) messages break action parsing.**
  - `parseMessageInfo` asserts that the first tag bit is `0` (`int_msg_info`).
  - An `ext_out_msg_info$11` action (for example a log emitted with `addr_none` destination) makes
    the assertion UNSAT, and the state dies in the action phase. Messages sent in the same transaction
    are lost with it.
  - Fix location: `TvmTransactionInterpreter.parseMessageInfo` / `parseAndPreprocessMessageAction`.
- **Failures after `COMMIT` are dropped by `tsa_forbid_failures`.**
  - `COMMIT` stores `c4`/`c5` in `lastCommitedStateOfContracts` (`TvmGasInterpreter`), and TON
    performs the committed actions even when the compute phase later fails.
  - Inside the assumption scope, however, the exceptional state is filtered at the throwing step
    (`allowFailures` in `TvmInterpreter.step`, `TvmStepScopeManager.stepResult`), so those committed sends
    never reach `on_out_message`.
  - Fix location: the `allowFailures` computation in `TvmInterpreter.step` (allow failures of the
    analyzed contract's compute phase after an explicit `COMMIT`). Document the change in
    `docs/reference/checker-functions.md`.
- `callstackCounter` is not rolled back. Two sends from the same callstack in one execution differ
  only by `timesCallStackWasSeen`, so their order matters for the ID.
