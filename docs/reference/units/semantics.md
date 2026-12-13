# semantics

`@tatrman/semantics` is the semantic layer of TTR-M: the project symbol table, the reference resolver, the
reverse reference index, the package graph, manifest handling and the per-area analyses (conceptual model, md,
lexicon, SQL references, worlds, security). The [lsp](lsp.md) uses it for diagnostics, hover, go-to-definition,
find references, workspace symbols and the `referencedBy` lists. Lint-style diagnostics live in the private
`@tatrman/lint` package, not here.

## Build and test

```sh
pnpm --filter @tatrman/semantics... build
pnpm --filter @tatrman/semantics test
```

`src/__tests__/readme-example.test.ts` compiles and runs the worked example below against the live API.

## Entry points

| Entry | Use |
|---|---|
| `@tatrman/semantics` | Browser-safe: no `node:fs`, no `node:path`. The browser worker of the LSP imports only this entry. |
| `@tatrman/semantics/node-only` | Disk helpers: `findProjectRoot`, `loadProject`, `loadStockVocabularies`, `loadAutomationStdlib`. The stdio LSP entry wires them in. Importing them into a browser bundle breaks the build. |

## Main API

**`ProjectSymbolTable`**: the project-wide symbol store. `upsertDocument(uri, ast, schemaCode, namespace,
packageName?)` indexes one document and replaces its earlier entries; `removeDocument(uri)` rolls them back.
`get(qname)`, `all()` (de-duplicated by qname), `findByName(name)` and `duplicates()` (qname collisions) read
it.

**`Resolver`**: `new Resolver(table, root?, manifest?)`. `resolveReference(ref, context)` resolves a dotted
reference or a bare id. The context carries the document's `schemaCode` and `namespace` and an optional
`enclosingQname`, so a bare `nameAttribute: id` inside `def entity artikl` resolves to the entity's own
attribute. The result is either resolved (with the symbol) or unresolved (with the attempts tried).

**`ReferenceIndex`**: the reverse index keyed by target qname. `upsertDocument(uri, ast, schemaCode, namespace,
resolver, packageName?)` indexes a document; `findByQname(qname)` returns `ReferenceLocation`s, each with the
referring definition's qname and the location of the reference. It backs `textDocument/references` and
`referencedBy` in `modeler/getSymbolDetail`.

**Manifest helpers**: `parseManifest(tomlText)` reads `modeler.toml`; `resolveManifest(parsed, projectRoot)`
fills in defaults (pass `undefined` for an all-defaults manifest); `validateManifest` reports configuration
problems. `ResolvedManifest` holds `name`, `projectRoot`, `preferredLanguage`, `declaredSchemas`, `namespaces`,
`stockVocabularies`, `lint`, `packages`, `schemas`, `packageConfigs`, `defaults` and `bindings`.

**`loadProjectFromOpenDocuments(documents, rootUri, manifest)`**: the browser-safe project loader; builds a
`Project` (`{ root, manifest, ttrFiles }`) from documents in memory.

**Node-only loading**:

```ts
import { findProjectRoot, loadProject, loadStockVocabularies } from '@tatrman/semantics/node-only';

const root = await findProjectRoot(documentPath, workspaceFolder); // walks up looking for modeler.toml
const project = await loadProject(root);                            // finds the .ttrm files on disk
const stock = await loadStockVocabularies(['cnc-roles']);           // Map<name, Document>
```

The stock vocabularies ship in `src/stock/` (`cnc-roles.ttrm`, `automation-stdlib.ttrm`).

The full export list (package graph, areas, qnames, md, conceptual model, lexicon, SQL references, world and
security validation, the md-to-er hop report) is in
[`packages/semantics/src/index.ts`](https://github.com/Collite/ttr-core/blob/master/packages/semantics/src/index.ts).

## Worked example

```ts
import { parseString } from '@tatrman/parser';
import { ProjectSymbolTable, Resolver, ReferenceIndex } from '@tatrman/semantics';

const result = parseString(
  `model er schema entity
def entity artikl {
  nameAttribute: id_artiklu,
  attributes: [
    def attribute id_artiklu { type: int, isKey: true },
  ],
}`,
  'artikl.ttrm',
);
const ast = result.ast!;
const schemaCode = ast.modelDirective?.modelCode ?? 'db';
const namespace = ast.modelDirective?.schema ?? '';

const table = new ProjectSymbolTable();
table.upsertDocument('artikl.ttrm', ast, schemaCode, namespace);

// A bare id, resolved inside the enclosing entity.
const resolver = new Resolver(table);
const res = resolver.resolveReference(
  { path: 'id_artiklu', parts: ['id_artiklu'] },
  { schemaCode, namespace, enclosingQname: 'er.entity.artikl' },
);
console.log(res.resolved); // true

const refIndex = new ReferenceIndex();
refIndex.upsertDocument('artikl.ttrm', ast, schemaCode, namespace, resolver);
```
