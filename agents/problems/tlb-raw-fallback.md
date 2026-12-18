# TL-B memory falls back to raw reads

TSA keeps a TL-B view of cells next to the raw bits. While a slice has a TL-B stack, a load returns
a value taken from typed TL-B fields: small, mostly concrete-width expressions. When the TL-B step
gives up, the load reads raw bits from the cell data with `extract`/shifts over a 1023-bit vector.
Raw reads make solver queries much heavier, and with a symbolic length they create shifts by
symbolic amounts that block int-blasting (see [int-blasting.md](int-blasting.md)). A raw fallback is often the real
cause of solver UNKNOWN. A raw read with a shift by a symbolic amount whose value takes part in hard
constraints (nonlinear arithmetic, divisions) must be removed before any other work on that query:
see the rule in [solver-unknown.md](solver-unknown.md). Reads at constant positions are cheap.

## Symptoms

- Debug log contains `Fallback to raw <kind>` (`int load`, `coins read`, `bit array load`, `address load`,
  `little-endian int load`, `maybe bit load`).
- Debug log contains `No TL-B structure for builder ...` or `No TL-B structure for appended builder ...`:
  a cell built by the contract has no TL-B, so reads from it will be raw.
- Solver UNKNOWN, slow forks or native memory growth right after loads from message bodies, `c4`
  or dictionary values.
- Tests resolved with `collectTlbMemoryStats = true` report `debugInfo.tlbMemoryMisses > 0`.

## How to confirm

1. Run with debug logging and count `Fallback to raw` by kind:
   `grep -o 'Fallback to raw [a-z -]*' LOG | sort | uniq -c`. Every raw branch after
   `makeSliceTypeLoad` logs through `logRawFallback` (`tsa-core/.../machine/state/TvmSliceUtils.kt`);
   when adding a new load with a raw branch, call it there too.
   The message is printed only when the raw value is **not** concrete (`value !is KInterpretedValue`):
   raw reads of concrete data are harmless and silent. Loads that bypass `makeSliceTypeLoad`
   (direct `slicePreload*` calls) are not TL-B loads and never log, so the absence of the message
   does not prove that TL-B worked.
2. Count misses: with `TvmOptions.collectTlbMemoryStats = true`, `makeSliceTypeLoad`
   (`TvmDataCellTypesHandlers.kt`) adds every load without a TL-B value to
   `debugInfo.tlbMemoryMisses` (hits go to `tlbMemoryHits`). `TvmSymbolicTestFull.debugInfo.tlbMemoryMisses`
   exposes the count per test.
3. Check the order of events. A raw read is often a **consequence** of an earlier UNKNOWN:
   `StackFrameOfUnknown.step` calls `scope.checkSat(assumeValue) ?: return defaultResult`, and
   `checkSat` returns null on UNKNOWN as well as on UNSAT. The frame then becomes
   `StackFrameOfUnknown(hasOffset = true)`, the cell stays unlabelled and all later loads from it
   are raw. Typical log order: the load instruction → `Forked with status: UNKNOWN` →
   `Fallback to raw int load`. In that case fix the UNKNOWN first ([solver-unknown.md](solver-unknown.md)).
4. Cell addresses in logs (`0x...` concrete heap refs) are local to one run and one state.
   Correlate events across runs by instruction, message identifier or action order, not by address.

## How the TL-B memory works

- **Labels** (`tsa-core/.../org/ton/TlbLabel.kt`): `TlbCompositeLabel` (has an `internalStructure`),
  builtin labels such as `TlbIntegerLabelOfConcreteSize`, `TlbIntegerLabelOfSymbolicSize`,
  `TlbBitArrayOfConcreteSize`, `TlbCoinsLabel`, `TlbBasicMsgAddrLabel`, `TlbMaybeRefLabel`, and
  builder-only `TlbBitArrayByRef` / `TlbAddressByRef` (a stored slice kept by reference).
  `compositeLabelOfUnknown` is a label whose structure is entirely `TlbStructure.Unknown`.
- **Structures** (`org/ton/TlbStructure.kt`): `KnownTypePrefix`, `SwitchPrefix`, `LoadRef`,
  `Unknown`, `Empty`. `Unknown` means "no knowledge yet"; it can be refined by inference.
- **Stack** (`types/memory/stack/TlbStack.kt`): every slice with TL-B info maps to a `TlbStack`
  in `dataCellInfoStorage.sliceMapper` (`TvmSliceToTlbStackMapper`). No entry means no TL-B: the
  load goes raw. Frames are built by `buildFrameForStructure` (`TlbStackFrame.kt`):
  - `KnownTypeTlbStackFrame` — a builtin label; accepts a read if the read type matches
    (`TlbBuiltinLabel.accepts` in `TvmTypeUtils.kt`), otherwise returns `StepError`.
  - `ConstTlbStackFrame` — a constant bit string (single-variant switch, constants from builders).
  - `SwitchTlbStackFrame` — a switch with several constant prefixes.
  - `StackFrameOfUnknown` — unknown data; on the first read it **infers** a label from the read
    type via `TvmCellDataTypeRead.defaultTlbLabel(dataSuffix)`, which returns a list of
    `InferredTlbLabel` variants (`TypeLabel` or `Const`, each with a `guard` and a `priority`).
    Each satisfiable variant becomes its own `GuardedResult`; the variant's side effects
    (inferred structure, field writes, `semanticPriority`) are applied in `doWhenForked` once the
    state is forked. The inferred structure is stored in `TlbInferenceManager`; once a cell is
    `fixateRef`-ed (its `UnknownBlockField` got into constraints), inference stops for it.
    The fields of an inferred label are written as **constant slices of the cell data**
    (`writeToNextLabelFields`; `UnknownBlockField` of an input cell is the whole data, written in
    `TvmReferenceToLabelMapper.generateStructuralConstraints`), not as fresh symbols. This is
    intended: until shifts by symbolic amounts appear, separate symbols give no gain and add
    overhead when the analysis falls back to raw data later (e.g. a read from the end of the cell).
    So `extract`/`(mod (div data 2^k) 2^w)` over the cell data in a query does not mean a TL-B fallback.
- **Loads**: `makeSliceTypeLoad` steps the stack. Outcomes are `NewTlbStack`, `Error`, or
  `NoTlbStack`. A `TlbStack.Error` is turned into `NoTlbStack` (silent raw fallback) when
  `Error.ignore` holds: TL-B checks are off (`turnOnTLBParsingChecks = false`, CLI `--no-tlb-checks`),
  the error comes from mutable (inferred) TL-B, or the cell is allocated and
  `tlbOptions.performTlbChecksOnAllocatedCells = false` (the default). So a mismatch on a cell
  built by the contract does not fail the state; it just loses TL-B from that point. Integer
  reads first retry as a bit-array read (`retryWithBitvectorRead`).
- **Builders**: stores add labels to the builder's `TlbStructureBuilder`
  (`dataCellInfoStorage.mapper.getTlbBuilder`): `storeIntTlbLabelToBuilder` (concrete value and
  size → `addTlbConstantToBuilder`), `storeCoinTlbLabelToBuilder`, `storeCellDataTlbLabelInBuilder`
  (concrete data → constant), `storeSliceTlbLabelInBuilder` (a slice → `TlbAddressByRef` if it is
  an address; a constant if all its bits are concrete — a constant tail of a `ConstTlbStackFrame` or
  concrete data of an allocated cell; otherwise `TlbBitArrayByRef(sliceLength)`). `builderToCell` copies the builder
  structure into the new cell; `makeCellToSlice` creates the slice's initial stack.
  A builder has a structure only if it was created with one (`allocEmptyBuilderWithTlb`, `NEWC`) and every
  store on the way kept it; a store that does not support TL-B leaves the result builder without a structure.
  Then the cell is created without TL-B and every later read from it is raw. The debug log shows
  `No TL-B structure for builder ...: cell ... is created without TL-B` (only for non-concrete data) or
  `No TL-B structure for appended builder ...` (`STB`). Find the store that lost the structure between `NEWC`
  and `ENDC`.
- **Transactions/actions** use no-fork wrappers in `state/TransactionUtils.kt`:
  `makeCellToSliceTlbNoFork`, `sliceLoadIntTlbNoForkAndNoRegister`, `sliceLoadAddrTlbNoFork`,
  `sliceLoadGramsTlbNoFork`.

## Typical causes and where to look

- **A stored symbolic slice labelled by reference.** `TlbBitArrayByRef(len)` accepts only a
  bit-array read of exactly `len` bits. The first narrower read (e.g. a 1-bit flag) is a `StepError`;
  for an allocated cell it is ignored and the rest of the cell is read raw. Fully concrete slices
  are stored as constants and do not have this problem. Look at `storeSliceTlbLabelInBuilder`
  (`TvmDataCellTypesHandlers.kt`).
- **Fresh symbolic slices without labels.** Freshly made symbolic slices have no TL-B stack, so
  every load from them is raw. Values of input dictionaries get `compositeLabelOfUnknown` in
  `assignTlbToInputDictValue` (`TvmDictOperationInterpreter`); a new source of fresh slices needs
  the same treatment.
- **Coins/VarUInteger with a symbolic length.** In the raw branch of `sliceLoadGramsTlb` the
  4-bit length is raw. `slicePreloadCoinsValue` reads the value as an ITE over all 15 lengths, each
  with a concrete shift, and binds it to a fresh symbol (so the ITE is not copied into every later
  term). A read with the size `length << 3` would be a shift by a symbolic amount, which
  `Bv2IntExprFilter` rejects (`excludeNonConstShift = true` in `TvmComponents.kt`).
- **Comparison of slices (`SDEQ`).** `slicesDataBitsAreEqual` reads the data of both slices;
  if exactly one length is concrete, `SDEQ` first forks on equal lengths, so the branch with
  different lengths reads nothing.
- **Early UNKNOWN in `StackFrameOfUnknown.step`** (see "How to confirm", step 3).
- **Read type not accepted by the label** — check `accepts`/`passBitArrayRead` in
  `TvmTypeUtils.kt` for the label and read pair.

## Fix approaches

- **Add a "do not fall back" case at the store side.** If the stored data is fully concrete,
  store it as a constant (`addTlbConstantToBuilder`) instead of a by-reference label, the same way
  `storeIntTlbLabelToBuilder`, `storeCellDataTlbLabelInBuilder` and `storeSliceTlbLabelInBuilder`
  do for concrete values. `ConstTlbStackFrame` then serves reads of any width.
- **Give a fresh slice a label.** Map it to a stack built from `compositeLabelOfUnknown`
  (`TlbStack.new(ctx, label)` via `sliceMapper.allocateInitialSlice`/`mapSliceToTlbStack`) so the
  first load goes through `StackFrameOfUnknown` inference instead of raw bits.
- **Teach inference a new read type**: implement `defaultTlbLabel` on the `TvmCellDataTypeRead`
  and an `InferredTlbLabel` (`labelSize`, `sizeIsBad`, `writeToNextLabelFields`). Return several
  guarded variants when the data admits several shapes; put state changes in `doWhenForked`.
- **Make the raw fallback cheap** when it cannot be avoided: replace a shift by a symbolic amount
  with an ITE over the finitely many concrete amounts, so every shift has a constant amount.
- **Fix the UNKNOWN** that made `StackFrameOfUnknown` give up, rather than the raw read itself.
- To find where TL-B is lost, temporarily log at the boundaries: `makeCellToSliceTlbNoFork`
  (does the slice get a stack?), the first tag read after it, `StackFrameOfUnknown.step` (which
  variants, result of `checkSat`), and the solver check of the action list. Remove the logging
  before committing.

## Verification

- `org.ton.examples.tlb.TlbTest` (`tsa-test/.../tlb/TlbExampleTest.kt`) runs a FunC method with
  `collectTlbMemoryStats = true` and asserts `debugInfo.tlbMemoryMisses == 0` on successful
  executions (`assertNoTlbMissesInAnalysis`). Add a small `.fc` resource reproducing the pattern
  under `tsa-test/src/test/resources/tlb/` and a test calling that helper.
- Run the TL-B-heavy test packages after any change to stacks or labels:
  `org.ton.examples.tlb`, `cell`, `types`, `messages`, `checkers`, `intercontract`, `hash`.
- On the real target: `Fallback to raw` disappears from the relevant path and UNKNOWN count drops.

## Known limitations and failed approaches

- `StackFrameOfUnknown` infers only at the start of unknown data with no offset, on an
  unconditional load (`loadData.guard` true), and only until the cell is fixated.
- Allocated-cell TL-B errors are silent by default, so lost TL-B on contract-built cells shows up
  only as raw reads, never as a structural error.
- Do not drop the "length/value fits" constraints of a label to make queries lighter: they keep
  models consistent with the TL-B scheme.
