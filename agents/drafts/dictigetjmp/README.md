# DICTIGETJMP

Entry: [DICTIGETJMP is not supported](../../tech-debt.md#dictigetjmp-is-not-supported).

Files:

- `tsa-test/src/test/resources/dict/dictigetjmp/Dictigetjmp.fif` — a contract whose method selector uses
  `DICTIGETJMP` (the `}END-JMP>c` word replaces `}END>c`). Methods: 0 returns 7; 1 calls method 0 through `c3`;
  2 calls the missing method 100 through `c3` and must exit with code 11.
  Expected `fift` results (`runvmx`): `7 0`, `42 7 0`, `42 11`.
- `tsa-test/src/test/kotlin/org/ton/examples/dict/DictigetjmpTest.kt` — compares TSA with `fift` on methods 0..2
  (`compareSymbolicAndConcreteFromResource`).
- `interpreter.diff` — the change in `TvmInterpreter.visitDictControlFlowInst`.

How to apply:

1. Update `Versions.tvmDisasm` to a `ton-disassembler` release that supports the selector.
2. Copy both test files to the same paths in the repository and run `DictigetjmpTest`: it must fail on the current
   interpreter (`Unknown stmt` or a wrong result), not with `NoSelectedMethodsToAnalyze`.
3. Apply `interpreter.diff`, run the test again, then delete this folder and the tech-debt entry.
