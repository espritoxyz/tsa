# Diagnosing a bad analysis run

Start here when [evaluating-quality.md](evaluating-quality.md) found a red flag. Find the symptom, check the likely cause,
then open the linked file. How to read logs and state graphs is in [debugging-tools.md](debugging-tools.md).

## General rule

Fix the cause, not the limit. Raising `--timeout`, `--solver-timeout`, `-Xmx`
or switching off a check hides the problem and makes every other run slower.
A limit is the right fix only when the analysis is correct and simply needs more of it, and you can show that.
`--iteration-limit` and `--max-recursion-depth` are the usual exception: they bound the analysis by design,
and raising them is the normal fix when meaningful paths are cut (see [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md)).

## Triage order

1. **Is this the code you think it is?** Rebuild the jar (`./gradlew :tsa-cli:shadowJar`) after every change
   and make sure the run used it. A run on a stale jar is the most common reason a fix "does not work".
2. **TL-B fallbacks** (`Fallback to raw ...`). Raw loads turn structured input into bit arithmetic and make
   every later query heavier. Check whether the first fallback comes before or after the first UNKNOWN.
3. **Int-blasting.** Check that queries with multiplication or division go to the int-blasted solver.
   A query that falls back to the bit-vector solver is the usual source of timeouts and native memory growth.
4. **The exact heavy expression.** Find which expression makes the query hard and add a simplification for it.
5. **Path selection and stopping**, only after the queries are healthy: what was alive at the stop,
   what was dropped by limits or priority.
6. **Missing results** that remain: message identity, checker logic, action-phase handling.

## Narrow the problem down

- Cut the contract to the smallest code that shows the symptom (one handler, one load, one send).
  A FunC or Fift snippet in `tsa-test/src/test/resources` with a test next to the similar ones in
  `tsa-test/src/test/kotlin/org/ton/examples` is the best reproducer.
- Make the test fail on the symptom (an exit code is missing, `tlbMemoryMisses > 0`, a message-ID set is absent),
  fix the cause, keep the test. See [development.md](development.md).
- Compare with the same run with one option changed (`--no-int-blasting`, `--analyze-low-priority-states`,
  `--no-iteration-limit`) to confirm which mechanism is involved; do not keep that option as the fix.

## Symptom → cause → file

| Symptom | Likely cause | Read |
|---|---|---|
| `Forked with status: UNKNOWN`, branches lost | Heavy query: raw TL-B data, not int-blasted, nonlinear arithmetic | [problems/solver-unknown.md](problems/solver-unknown.md) |
| UNKNOWNs on `MUL*`/`DIV*`/shifts; no `retrying with random_seed` lines | Expression rejected by the int-blasting filter (symbolic shift, raw bit-vector op) | [problems/int-blasting.md](problems/int-blasting.md) |
| Queries contain large `ite` trees, repeated `zero_extend`/`extract`, shifts by `ite` | Missing simplification in `TvmContext` | [problems/simplifications.md](problems/simplifications.md) |
| `Fallback to raw <kind>`, `No TL-B structure for builder ...`, `tlbMemoryMisses > 0` | TL-B label lost or not assigned for this slice | [problems/tlb-raw-fallback.md](problems/tlb-raw-fallback.md) |
| RSS grows far above `-Xmx`, OOM kill, one solver check never returns | Native solver memory on a heavy query; solver hang in assert or check | [problems/native-memory-oom.md](problems/native-memory-oom.md) |
| `Stop reasons` present, expected branches alive at the stop, timeout reached | Exploration order, seed strategy, time extension | [problems/path-selection-and-stopping.md](problems/path-selection-and-stopping.md) |
| `Drop state <id> \| iteration limit exceeded` or `Maximum recursion depth of method ... is reached`, and the code after the loop or recursion is not reached | The property needs more iterations or a deeper recursion (drops alone are normal) | [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md) |
| `Dead` on `inst postprocess`, `Cannot assert ... constraints`, hash transformer messages | Postprocessing constraints (hashes, fixation, addresses) unsatisfiable or UNKNOWN | [problems/postprocess-drops.md](problems/postprocess-drops.md) |
| An expected exit code or message-ID set is absent, `msgIds` split or empty | Message identity, action-phase parsing, checker pruning, dropped low-priority states | [problems/missing-messages.md](problems/missing-messages.md) |
| `Exception is thrown during the interpretation of ...` | TSA bug in an instruction handler; the state is dropped in quiet mode | Fix the handler; reproduce with a test |
| Result with an impossible input | Missing constraint (TL-B, address, signature) or checker too weak | [problems/tlb-raw-fallback.md](problems/tlb-raw-fallback.md), checker source |

## Things that look like problems but are not

- A `user-defined-error` result from a checker is how a property is reported, not a failure of the analysis.
- Results that are prefixes of longer executions come from early checker executions.
- An `opcodes` run that does not fix a top-level opcode on some path: the path does not start with a concrete opcode.
