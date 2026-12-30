# edit

`@tatrman/edit` synthesizes TTR-M edits as LSP `WorkspaceEdit`s. It is pure (all reads are in memory, no
filesystem) and runs in Node and in the browser, so the Node LSP and the browser worker share it. Text stays
canonical: the caller applies the returned `WorkspaceEdit` and reparses its own cache. The LSP exposes the
synthesizer as the `modeler/edit` request (see [lsp](lsp.md) and
[the request manual](../../manual/lsp-requests.md#structured-authoring)).

## Build and test

```sh
pnpm --filter @tatrman/edit... build
pnpm --filter @tatrman/edit test
```

- The byte-for-byte vectors live in
  [`packages/edit/__tests__/synth/vectors/`](https://github.com/Collite/ttr-core/tree/master/packages/edit/__tests__/synth/vectors),
  one folder per operation (20 vectors). The `insert-entity/on-query/expected/` files are the portable output
  contract a demo checks against.
- A read-only check against a real model checkout, from the repo root after building the package and its
  dependencies: `node packages/edit/scripts/studio-synth-smoke.mjs <model-repo>` (default `../hartland`).
- CI job `edit-consumer-smoke` runs
  [`scripts/edit-consumer-smoke.mjs`](https://github.com/Collite/ttr-core/blob/master/scripts/edit-consumer-smoke.mjs):
  a publish dry run, a tarball install outside the workspace, a canonical four-file synthesis and a strict
  TypeScript consumer compile.

## Packaging and release

The published npm artifact bundles its runtime and declaration dependencies (`scripts/build-package.mjs` writes
`dist/package/`), so installing it needs no unpublished `@tatrman/*` package. Workspace builds keep the
unbundled entry points; `publishConfig` switches only the published `main`, `types` and `exports`.

`@tatrman/edit` is released only with its family, `@tatrman/{parser,tokens,edit,lsp}`, at one version under
the `lsp/v*` tag: a bare tag makes an internal GitHub release, `lsp/v<x.y.z>-RELEASE` also publishes to public
npm ([`publish-ts.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish-ts.yml)). An
`edit/v*` tag is refused, and `just publish edit` refuses too; use `just publish lsp set <version>`.

## API

```ts
import { synthesize, parseManifest, resolveManifest } from '@tatrman/edit';

const manifest = resolveManifest(parseManifest(files['modeler.toml']), rootUri);
const result = synthesize('insert-entity', {
  name: 'returns_review',
  file: 'model/er/returns-review.ttrm',
  on: 'er.query.returns_review',
  terms: { en: 'returns review', cs: 'přehled reklamací' },
}, { files, rootUri, manifest });
```

Inputs (`SynthContext`, `src/synth/types.ts`):

| Field | Meaning |
|---|---|
| `files` | A complete, immutable text snapshot, keyed by document URI or repo-relative path, including `model/tests/*.mjs`. |
| `rootUri` | The project root; `''` when the keys are relative paths. |
| `manifest` | The resolved `modeler.toml` manifest. `parseManifest` and `resolveManifest` are re-exported for standalone consumers. |

Result (`SynthResult`):

- `{ ok: true, edit, touched, diagnostics }`: `edit` is the `WorkspaceEdit`; new files come as explicit
  `CreateFile` operations; `touched` lists the changed keys in a fixed order; the pure API returns
  `diagnostics: []` (the LSP fills in semantic diagnostics when it applies the edit to its cache).
- `{ ok: false, code, message, refs? }`: a refusal; no edits.

The package also exports the older graph, layout, import, rename and lint-fix helpers (`buildAddObjectEdit`,
`buildSetLayoutEdit`, `buildRenameSymbolEdit`, `buildRenamePackageEdit`, `buildImportTextEdit`,
`applyWorkspaceEditToText` and others; see `src/index.ts`).

## Operations

| Operation | Arguments | Writes | Refusal codes |
|---|---|---|---|
| `insert-entity` | `name, file?, from?, on?, terms?` (`terms: { en?, cs? }`) | An entity whose attributes come from a table or a parameterless query, entity and attribute mappings, optional EN/CS terms | `entity-needs-binding`, `entity-exists`, `source-unknown`, `query-has-parameters` |
| `add-attribute` | `entity, name, type, column?` | An attribute and an optional physical-column mapping | `attribute-needs-binding`, `attribute-exists`, `column-unknown`, `entity-is-query-backed` |
| `add-relation` | `from, to, kind, fk?, name?` (`kind`: `one-to-many`, `many-to-one`, `one-to-one`) | A relation with cardinality and an optional inline FK binding | `relation-exists`, `entity-unknown`, `fk-needs-binding`, `source-unknown` |
| `set-source` | `nodeRef, text` | Replaces one validated top-level definition with `text` verbatim, guarding its identity and referenced members | `node-unknown`, `text-unparseable` |
| `remove-definition` | `qname, force?` | Removes a top-level definition; `force` also removes its dependent definitions, inline bindings and test-roster lines | `would-orphan`, `node-unknown` |
| `add-term` | `lang, term, target, file?` (`lang`: `en`, `cs`) | A canonical `def term` with `for` and `forms` | `term-exists`, `target-unknown` |

Every operation can also refuse with `invalid-args` or `ambiguous-reference`. Qualify references when package
names collide. A duplicate term for the same target returns an empty successful edit.

## Placement rules

**Entities.** `insert-entity` without `file` puts an entity stacked `on:` an er query into that query's file.
For a db query, a `from:` table or no source, it uses the package's first er file, otherwise
`model/er/<name>.ttrm`. Binding files are chosen within the source package, preferring an existing file with an
`er2db_entity` carrier.

**Packages.** A new file declares its package. In a folder such as `model/er/` the folder's package, `model.er`, cannot
be declared (`ttr/package-schema-word`): the file gets no `package` line, and references to what it holds are written
without a package, `er.entity.first`. Such files count as one package. Where that short path would name two
definitions, the operation refuses with `ambiguous-reference`.

**Terms.** Generated term ids end in `_en` or `_cs` and get a numeric suffix on a name collision. With `file`,
the term goes to `model/lexicon/<lang>/<file>`. Without `file` (inline `insert-entity.terms` and `add-term`
alike) it goes to the first of:

1. the target package's file that already holds a `def term` for the target in that locale;
2. the same path under this locale's folder as such a file in another locale (`en/topics/sales.ttrm` →
   `cs/topics/sales.ttrm`);
3. a file named after the target file's first hyphen-separated stem (`returns-review.ttrm` → `returns.ttrm`),
   or after the target's model code when the stem is empty or not a usable file name; created if absent. It goes
   in the folder of the package's first lexicon file in that locale; without one, in the folder of its first
   lexicon file in another locale with the locale folder swapped (`model/b/lexicon/cs/terms.ttrm` →
   `model/b/lexicon/en/`); and in `model/lexicon/<lang>/` when the package has no lexicon file.

A path from rule 2 or 3 that a file of another package, model or locale already holds gives way to the package's
first lexicon file in that locale, then to `<folder>/<model code>.ttrm`; if that is taken too, the edit refuses
with `invalid-args`. Inline terms are placed en first, then cs, and the cs term sees what the en term wrote, so
the two-step path (entity, then one `add-term` per locale) writes the same files as the inline one.

## Behaviour notes

- **Columns from queries.** DB input is parsed TTR-M, so column types, precision, optionality and keys carry
  over. A browser-safe SQL lexer pass derives query columns from loaded entities, tables and views, aliases,
  wildcards, typed arithmetic, literals and simple aggregates; outer joins make the nullable side optional.
  Unsupported or ambiguous shapes refuse `source-unknown` with a reason. This is projection analysis, not full
  SQL validation.
- **Removal** follows the semantic reference index, including member mappings and transitive dependents. Test
  rosters are matched by a single-quoted local-name regex over `model/tests/**/*.mjs`; only pure one-entry
  roster lines are removed, and any other match refuses `would-orphan` even with `force`. SQL text references
  and arbitrary JavaScript are outside the index.
- **Schema resolution** follows file schema → package `default-schema` → `[defaults].schema` → the
  conventional db default. An entity-level bare-id binding is ignored, as in the runtime loader; use a
  block-form entity binding.
- **Broken input.** Unrelated malformed or duplicated documents do not block safe creation operations. Writing
  a broken file refuses `text-unparseable`; `set-source` and removal need a complete reference picture and name
  any broken files. Lookups of duplicated definitions refuse `ambiguous-reference`.
- **Text fidelity.** Existing CRLF files keep their line endings; new files use CRLF when the whole snapshot
  does. Existing file keys are reused across encoded and decoded path spellings. `set-source` keeps the
  definition's kind and name (renames go through `textDocument/rename`) and keeps author comments, properties
  and spacing, trimming trailing whitespace after the definition. The other five operations print new text
  through the formatter.
