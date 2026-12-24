# States die in postprocessing

A state that finished execution is not a result yet. It reaches the artificial instruction
`TsaArtificialPostprocessInst` (mnemonic `postprocess`), and `TvmInterpreter.postProcessState`
turns it into zero or more final states. Everything that is hard to solve symbolically — hashes,
signatures, forward fees, cell depth, random addresses — is fixed here against a concrete model.
Any failure in this phase silently drops the state.

## Symptoms

- An expected execution (exit code, message set) is missing although the path was reached.
- In the `StateHistoryGraph` dump (debug log, printed in `onMachineStopped`) the state has a
  `-> Dead by (...) (inst postprocess)` edge and no children.
- The final `States: N` count is much lower than the number of states that reached `postprocess`.

## How to confirm

Enable debug logging and look at the lines between the state's `Executing: postprocess` and its
death. Messages in `TvmPostProcessor.postProcessState` (`tsa-core/.../interpreter/TvmPostProcessor.kt`):

| Log line | Meaning |
|---|---|
| `Death in hashEqualityTransformer` | the hash-equality rewrite killed the state (UNSAT while building cell equality) |
| `Contradicting constraints after hashEqualityTransformer` | rewritten constraints are trivially false |
| `Cannot get model after hashEqualityTransformer (solver result: ...)` | new constraints UNSAT or UNKNOWN |
| `Changing state after solving constraints from hashEqualityTransformer` | constraints were rewritten; postprocess restarts on a clone |
| `Cannot assert random address constraints` / `public key` / `signature` / `structural constraints` | the corresponding fixation failed |
| `Cannot create fixation constraint for <symbol class>` | a deferred symbol could not be fixed from the model |
| `Cannot assert fixation constraints for deferred symbols: {<symbol class>=<count>, ...}` | the fixation of a layer of deferred symbols is UNSAT or UNKNOWN |

Timing heuristic: with `LoggingSolver` (enabled in debug) every check prints
`Forked with status: SAT|UNSAT|UNKNOWN`. If the gap between `Changing state ...` (or the last
fixation step) and the next status line is about the solver timeout (`--solver-timeout`,
default 1 s), the state died on UNKNOWN — a solver problem, see [solver-unknown.md](solver-unknown.md). A fast
`UNSAT` means a real contradiction: usually a fixed value that is inconsistent with the rest of
the constraints.

Important: `TvmStepScopeManager.assert` and `checkSat` return null for both UNSAT and UNKNOWN,
and every postprocess step treats null as death. UNKNOWN is never kept as "maybe".

## Flow and where to look

1. `TvmInterpreter.postProcessState`: filters uninteresting exit codes, runs
   `manualStateProcessor.postProcessBeforePartialConcretization` (a custom processor may return
   an empty list on purpose, e.g. the opcode extractor), then `TvmPostProcessor.postProcessState`
   for each state, then `postProcessAfterPartialConcretization`. If the state uses address
   randomization or functional-independence assertions, `processAddressRandomization` /
   `processFunctionalIndependenceAssertion` re-run postprocessing on a clone of the pre-postprocess
   state with refs fixed by `setModelsFromDescendantStateAndFixateRefs`.
2. `TvmPostProcessor.postProcessState`:
   - `TvmHashConstraintsResolver.generateNewPathConstraints()` (`state/hash/TvmHashContraintsResolver.kt`)
     rewrites `hash(a) == hash(b)` into cell equality (`HashEqualityTransformer.tryRewriteHashEquality`)
     and `TsaAccountId` equalities. If constraints changed, it checks them (reusing the current
     model if it still holds), clones the state and recurses.
   - random address constraints, public keys, then `postprocessDeferredEvalSymbols`, signatures,
     structural constraints, auth values.
3. Deferred evaluation symbols (`interpreter/DeferredEvaluationSymbol.kt`): `HashSymbol`,
   `DepthSymbol`, `Sha256Symbol`, `FwdFeeSymbol`, `CDataSizeSymbol`. A forward fee of a sent message is a
   `FwdFeeSymbol` only when its state init or body is not fully concrete; otherwise
   `TvmTransactionInterpreter.handleSingleMessage` computes it during execution, and no symbol is created.
   They are split into layers by
   dependency (`splitIntoLayers`); each layer is fixed from the current model with
   `createFixation` (e.g. `fixateValueAndHash`: fix the cell to its model value and the
   hash to the concrete hash of that value) and asserted. If fixing one symbol changes what
   another symbol may be, the assertion becomes UNSAT.
   Fixing functions return a `FixationResult` (`machine/postprocess/FixationResult.kt`): `fixations` are
   constants for bits of free values (mock symbols, fallback mocks of hashes, input fields of static refs
   without writes at the same address), `residual` holds the rest (dictionary membership, random addresses,
   a failed signature check). `TvmValueFixator.fixation` builds them while it walks the model value;
   `fixateConcreteValue` returns the same fixation as one constraint for the callers outside postprocessing.
4. Substitution of fixed values (`TvmOptions.substituteFixedValuesInPostprocess`, on by default):
   `TvmFixationAsserter` accumulates the fixations into a `TvmFixationSubstitution`, rewrites the path
   constraints with `TvmPartialComposer` (fixed values become constants, a partially fixed value becomes a
   concatenation of constants and extracts). `TvmPartialComposer` extends `UComposer` over an empty symbolic
   memory: a collection reading is rebuilt by replaying its updates with composed keys, values and guards, so
   writes that cannot hit the read key are dropped, a write that surely hits it gives its value, and the rest
   stays a reading of the same initial collection. `TvmFixationAsserter` also adds short binding equalities
   `atom == constant` (`TvmPathConstraints.fixationBindings`, never rewritten) so that models keep satisfying
   the original constraints. It checks the solver only if the current
   models violate the new equalities or the residual. With the flag off, fixations are asserted as constraints.
   With `TvmOptions.performAdditionalChecksWhileResolving` it checks after every substitution that the model
   satisfies the original constraints together with the fixation, and fails with
   `Substitution of fixed values is unsound` otherwise. Debug logger
   `org.usvm.machine.interpreter.PostprocessStats` prints per state the outcome, the time of postprocessing and
   the number of collection readings left in the constraints.
5. `TvmTestStateResolver` checks that the model satisfies the path constraints and throws
   `Resolving contradicting state!` otherwise. Seeing it means postprocessing produced a state whose
   model and constraints disagree — a bug in a fixation step, not a solver issue.

## Fix approaches

- **UNKNOWN in postprocess**: make the query solvable (int-blasting, simplifications, no raw
  TL-B reads) instead of raising the timeout. Check what new constraints the hash rewrite added:
  a raw TL-B read inside `makeCellToSliceTlbNoFork`/`slicesDataBitsAreEqual` makes the equality
  heavy (see [tlb-raw-fallback.md](tlb-raw-fallback.md)).
- **UNSAT after fixation**: find which symbols are fixed independently but are related (two hashes
  of equal cells, a hash and a forward fee over the same body). Express the relation before
  fixation — rewrite it into constraints on cells in `HashEqualityTransformer` or fix dependent
  values in one layer — rather than relaxing the fixation.
- **A new kind of deferred value**: add a `DeferredEvaluationSymbol` with correct dependent refs,
  so `splitIntoLayers` orders it after the cells it depends on.
- **A fixed value is not substituted** (the solver still gets the original expression): return it from the
  fixing function through `fixationOf` (an equality to a constant) rather than as a residual constraint.
  `fixationOf` decomposes extracts, concatenations, zero extensions, constant shifts and `ite`s with a
  constant branch; another form stays residual.

## Related: UNKNOWN while asserting input constraints

`ReceiverInput.assertArgConstraints` (`state/input/ReceiverInput.kt`) asserts message constraints
when the full input message is constructed. On UNKNOWN the branch is dropped silently. On UNSAT it
calls `error("Cannot assert recv_internal constraints")`: this is an engine bug. The exception is
caught only inside an interpreter step with `TvmOptions.quietMode = true`, where it is logged as
`Exception is thrown during the interpretation of ... dropping the state.`; otherwise the analysis
fails.

## Verification

- `org.ton.examples.hash.HashEqualityTest`, `HashCalculationTest`, `org.ton.examples.cell.NestedPostprocessTest`.
- Tests that use signatures, forward fees, cell depth or address randomization
  (`signature`, `fees`, `intercontract`, `checkers` packages).
- Substitution of fixed values: `org.usvm.machine.postprocess.TvmPartialComposerTest` and
  `TvmPartialComposerDictTest` (`tsa-core`, equivalence checked by the solver), the `hash of ...` tests of
  `org.ton.examples.dict.DictComplexTest` (generated tests are executed). Run the postprocess packages with
  `performAdditionalChecksWhileResolving = true` and with `substituteFixedValuesInPostprocess` on and off:
  the results must match.
- On the target: the state now ends with `Terminated` instead of `Dead` at `postprocess`.

## Known limitations and failed approaches

- **`hash(cellA) == hash(cellB)` for two input cells with symbolic refs count.**
  `tryRewriteHashEquality` rewrites only when one side is a fully concrete cell
  (`extractFullCellIfItIsConcrete`) or one side has a concrete refs count
  (`transformToCellEqualityWhenOneRefsLengthIsConcrete`). Otherwise the equality stays on hash
  symbols, and postprocessing fixes each `HashSymbol` independently from the model: the two cells
  get different concrete values, the hashes differ, and the state dies as UNSAT.
  Attempts inside postprocessing that failed:
  1. Recursive rewriting of child cells — `StackOverflowError`.
  2. Rewriting into cell equality only — the address-randomization pass
     (`processAddressRandomization` → `setModelsFromDescendantStateAndFixateRefs`) then hit
     `Resolving contradicting state!`.
  3. Asserting both cell equality and hash equality — endless re-rewrites and
     `StackOverflowError` in the recursive `postProcessState`.
  4. Tracking already rewritten pairs in a guard set — the hashes were still fixed independently.
  Untried ideas: rewrite the hash equality into cell equality during execution (at the comparison
  instruction) instead of in postprocessing; or, in postprocessing, fix the second cell as a copy
  of the first before fixing hashes.
- **Hash equality of dictionaries is rewritten only for dictionaries allocated during the analysis.**
  `compareAllocatedDicts` compares two allocated dictionaries with the same concrete key length entry by entry:
  the same set of keys and equal values (data bits and child cells; nested dictionaries recursively).
  An input dictionary, a dictionary with input entries, or a value that cannot be compared
  (symbolic refs count, non-allocated child cell) leaves the equality on hash symbols.
  `extractFullCellIfItIsConcrete` returns `null` for dictionaries: their content is not in the cell data fields,
  so treating them as data cells gives a wrong constant hash.
- **The hash of an empty dictionary cannot be fixed.** `transformTestDictCellIntoCell` fails with
  `Check failed` on a dictionary without entries (an empty `HashmapE` has no root cell), so postprocessing a
  state that hashes a dictionary whose model is empty throws.
- **Substitution keeps registers and type constraints.** `TvmPartialComposer` has no state memory, so
  `URegisterReading`, `UIsSubtypeExpr` and `UIsSupertypeExpr` stay as they are.
