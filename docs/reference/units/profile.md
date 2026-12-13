# profile

`@tatrman/profile` is the TypeScript implementation of the YAML profile contract: it reads YAML in a foreign
dialect, applies a profile chain and emits canonical TTR documents, keeping the authored source location on
every diagnostic and emitted value. The Kotlin implementation shares the same contract. Operations read
immutable input, and profile resolution uses an explicit root and catalogue with no network lookups. The
[lsp](lsp.md) uses it for YAML model workspaces.

## API

```ts
import { ForeignTree, ProfileResolver, DeclarationReader, ProfileEngine } from '@tatrman/profile';

const declaration = DeclarationReader.readTree(treeMarkerText, 'ttr.yaml');
const chain = new ProfileResolver(root, catalogue).resolve(declaration);
const result = ProfileEngine.apply([ForeignTree.read(text, 'entities.yaml')], chain, root);
for (const document of result.documents) console.log(document.write());
```

| Entry | Content |
|---|---|
| `@tatrman/profile` | Input (`ForeignTree`, `ForeignData`, `Coordinates`), loading (`DeclarationReader`, `ProfileReader`, `ProfileResolver`, `FileSelector`, `ProfileException`), the engine (`ProfileEngine`, `ApplyResult`, `EmittedDocument`, …) and `diagnosticCodes` |
| `@tatrman/profile/node-only` | Disk file input (`src/file-input.ts`); the browser build maps it to a no-disk stub |

A declaration without a profile reference resolves to `canonical/1`.

## Values

Numeric input values are `NumericScalar { value, text }`: `value` is an approximate JavaScript number, and
`text` keeps the Kotlin side's resolved decimal spelling without rounding. The canonical reader also exposes
numeric `text` on its AST. Generic output mappings are `Map<string, Json>`, so integer-like keys keep canonical
UTF-8 ordering. Use `document.write()` for canonical bytes; `JSON.stringify` does not serialize these values
losslessly.

## Build and test

Build the workspace dependencies first (`pnpm --filter '@tatrman/profile...' build`), then:

```sh
pnpm --filter @tatrman/profile test        # resource staleness check, then vitest
pnpm --filter @tatrman/profile typecheck
pnpm --filter @tatrman/profile lint
```

`prebuild` runs `scripts/generate-resources.mjs`, which copies the grammar's schemas, the canonical profile
from the Kotlin `ttr-profile` module and the CLI diagnostic catalogue from `ttr-metadata-cli` into
`src/generated/resources.ts`. `test` starts with `scripts/generate-resources.mjs --check`, a local staleness guard for
those copies. It does not detect drift between the TypeScript and Kotlin engines; the shared dialect fixtures
and glossary profile vectors, which act as the Kotlin parity oracle, do that.
