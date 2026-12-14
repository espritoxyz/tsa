import { beginCell, Cell, Dictionary } from '@ton/core'

// Lowers the basechain gas price so that the minimal message value buys enough gas:
// used to check generated tests independently of the gas limit, which TSA does not model.
export function cheapGasConfig(config: Cell, factor: bigint = 100n): Cell {
    const dict = Dictionary.loadDirect(Dictionary.Keys.Int(32), Dictionary.Values.Cell(), config)
    const param = dict.get(21)!
    const s = param.beginParse()
    const flatTag = s.loadUint(8)
    const flatLimit = s.loadUintBig(64)
    const flatPrice = s.loadUintBig(64)
    const extTag = s.loadUint(8)
    const gasPrice = s.loadUintBig(64)
    const patched = beginCell()
        .storeUint(flatTag, 8).storeUint(flatLimit, 64).storeUint(flatPrice / factor, 64)
        .storeUint(extTag, 8).storeUint(gasPrice / factor, 64)
        .storeSlice(s)
        .endCell()
    dict.set(21, patched)
    return beginCell().storeDictDirect(dict).endCell()
}
