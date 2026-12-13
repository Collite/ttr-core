# parser

`@tatrman/parser` is the TypeScript parser for TTR-M. It wraps the parser that `antlr-ng` generates from
[`TTR.g4`](grammar.md) and walks the parse tree into a typed AST with a source location on every node.
References stay opaque strings here; [semantics](semantics.md) resolves them. Comments are kept as trivia
(`leadingTrivia`, `trailingTrivia`) for the formatter, lint suppressions and edits.

## Build and test

```sh
pnpm --filter @tatrman/parser... build   # builds @tatrman/grammar first
pnpm --filter @tatrman/parser test
```

`prebuild` runs `packages/grammar/scripts/generate-typescript-parser.sh` (the generated parser goes to
`src/generated/`, which is gitignored) and `scripts/generate-yaml-resources.mjs`, which embeds the grammar
package's canonical YAML schema and metadata for Node and browser consumers. Run it alone with
`pnpm --filter @tatrman/parser run prebuild`.

`@tatrman/parser` is released with `@tatrman/{tokens,edit,lsp}` at one version under the `lsp/v*` tag. The
published tarball is built into `dist/package/`.

## API

```ts
import { parseString, parseFile, parseDirectory } from '@tatrman/parser';

const result = parseString(source, 'hartland/model/er/sales.ttrm');   // ParseResult
const fromDisk = await parseFile('/path/to/model.ttrm');      // Promise<ParseResult>
const all = await parseDirectory('/path/to/model');           // Promise<ParseResult[]>
```

```ts
interface ParseResult {
  ast?: Document;
  errors: ParseError[];   // { code?, message, severity: 'error' | 'warning' | 'info', source }
  sourceFile: string;
}

interface Document {
  packageDecl?: PackageDecl;
  imports: ImportDecl[];
  modelDirective?: ModelDirective;
  graph?: GraphBlock;          // .ttrg files
  definitions: Definition[];
  securityBlocks: SecurityBlock[];
  source: SourceLocation;
  leadingTrivia?: Trivia[];
  trailingTrivia?: Trivia[];
}
```

`Definition` is a union of one interface per definition kind (`TableDef`, `EntityDef`, `RelationDef`,
`QueryDef`, `Er2dbEntityDef`, `AreaDef`, `DimensionDef`, `WorldDef`, `ConceptDef` and others), all in
[`packages/parser/src/ast.ts`](https://github.com/Collite/ttr-core/blob/master/packages/parser/src/ast.ts).

`SourceLocation` is ANTLR style: `line` and `endLine` are 1-based, `column` and `endColumn` 0-based,
`offsetStart` and `offsetEnd` 0-based with `offsetEnd` exclusive.

Other exports of the main entry (`src/index.ts`): `parseYamlDocument` (canonical YAML input), `DiagnosticCode`
(the `ttr/*` diagnostic codes), the tag registries (`TAG_REGISTRY`, `resolveTag`, …), the conceptual-model
helpers (`conceptKeyword`, `conceptProperty`, …), `sqlPosToFile` and `fileToSqlOffset` for embedded SQL,
`attachTrivia`, and `decodeTtrString`, `encodeTtrString`.

## `@tatrman/parser/layout`

The layout document of graph views and its TTR form. It never imports the ANTLR runtime, so a host such as the
Studio viewer bundles it without the generated parser.

| Export | Purpose |
|---|---|
| `canonicalize`, `compareAlphabetical`, `sortAlphabetical`, `validateDocument` | The layout document, its canonical order and validation |
| `writeTtrg` | Writes `.ttrg` text; refuses a ref that is not a TTR `id` (`ttrUnwritable`) |
| `readTtrg`, `readTtrl`, `parseTtrg`, `mergeTtr` | Read a `.ttrg` graph and its `.ttrl` sidecar and merge them |
| `isTtrId`, `TTR_NON_ID_WORDS` | Whether a string is a TTR `id`, from the keyword list `prebuild` generates from `TTR.g4` |

The shared test vectors in
[`packages/package-sdk/schemas/layout-vectors/`](https://github.com/Collite/ttr-core/tree/master/packages/package-sdk/schemas/layout-vectors)
hold it to the JVM implementations in the Kotlin `ttr-parser` and `ttr-writer`.
