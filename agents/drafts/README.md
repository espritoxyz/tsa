# Drafts

Prepared work that is not merged yet: tests, patches and notes for entries of [../tech-debt.md](../tech-debt.md).
Files here are not compiled or run: they are outside the Gradle source sets.

- One folder per tech-debt entry, with a `README.md` that says how to apply it.
- Inside a folder, files keep their paths relative to the repository root (`tsa-test/src/test/...`), so they can be
  copied back as is.
- When the entry is resolved, move the files into the source tree and delete the folder together with the entry.

| Folder | Tech-debt entry |
|---|---|
| [dictigetjmp/](dictigetjmp/README.md) | DICTIGETJMP is not supported |
| [gas-limit/](gas-limit/README.md) | Gas limit is not modeled |
| [model-guided-fallback/](model-guided-fallback/README.md) | Model-guided fallback for UNKNOWN solver results |
