# Gas limit

Entry: [Gas limit is not modeled](../../tech-debt.md#gas-limit-is-not-modeled).

Files:

- `patchGas.ts` — `cheapGasConfig(config, factor)` divides the basechain gas prices (config param 21) by `factor`,
  so that the message value TSA picks buys enough gas.

How to use: copy it to `tsa-test/build/resources/test/sandbox/tests/`, import it in a generated spec and wrap the
config of every test: `Blockchain.create({ config: cheapGasConfig(await cellFromHex(...)) })`. Then run the spec
with `npx jest` from `tsa-test/build/resources/test/sandbox`. Failures that remain are not caused by gas.

When the gas limit is modeled, delete this folder together with the entry.
