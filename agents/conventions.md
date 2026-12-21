# Code conventions of the engine

Rules that the code relies on but that the compiler does not fully enforce. Follow them when you change
`tsa-core`.

## Cell data is accessed only through `TvmCellDataFieldManager`

The raw bits of a cell are stored in a private memory field of `TvmCellDataFieldManager`
(`tsa-core/.../machine/fields/TvmCellDataFieldManager.kt`). The field is private on purpose: reading it
directly is wrong in many places.

- For an input cell with TL-B, the data is tied to the typed TL-B fields only by data constraints, and they are
  added lazily. `readCellData` asserts them on the first read of the cell and records the cell as one whose data
  was requested and asserted. A direct read skips both: the value is unconstrained, and the test resolver does
  not check it against the TL-B fields.
- `readCellDataWithoutAsserts` is for the TL-B core itself (generation of the data constraints, the unknown
  block), where the asserts are produced. `readCellDataForBuilderOrAllocatedCell` is for builders and allocated
  cells, which have no lazy constraints.

So do not make the field public and do not read or write it with `memory.readField` / `writeField`. If new code
needs to know something about cell data (for example, constraint slicing needs to recognize readings of it in
expressions and its region in a model), add a narrow method to the manager that answers exactly that question,
as `isCellDataReading` and `isCellDataRegion` do.
