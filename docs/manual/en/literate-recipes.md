# Literate recipes

A literate recipe's Markdown document is its source. `ttrp build` derives canonical TTR-P, a `.ttrd` provenance
map, a recipe bundle, and an explanation README. Commit the document and its derived artifacts together.

```sh
ttrp build releasing-a-placed-order.md
ttrp build releasing-a-placed-order.md --check
ttrp build releasing-a-placed-order.cs.md --lang cs --out generated
```

`--check` derives in memory, compares canonical bytes, semantic `.ttrd` content including `documentSha`, and every derived README's bytes in the requested `--lang`, and exits **3** with
`TTRP-DOC-003` on drift or missing artifacts. It writes no files. Every Markdown edit requires a rebuild, including prose-only edits. Checks compile against the current model, render explanations in memory, and write no artifacts.

Start with a `ttrp preamble` fence containing `uses world` and imports, and before them, if you want one, the
[`package`](18-recipes.md#the-package-of-a-recipe), which holds for every recipe on the page. Without a preamble, these lines are read
from the first skeleton. Put a `ttrp` skeleton before its containers:

````markdown
# Releasing an order

Consider every placed order.

```ttrp preamble
uses world "hartland.worlds.demo"
import hartland.*
import hartland.automation.*
```

```ttrp
recipe: release_order
recipe {
    key: order.order_number
    as of: now
    parameters: [tolerance]
}
```

Read the placed orders.

```sql candidates placed_orders(out orders) target erp
SELECT o.order_number FROM er.entity.order o WHERE o.state = 'placed'
```
````

Fence tags are `ttrp`, `sql`, `ttrb`, `ttrb-cs`, and `python`. A fence's info string supplies the complete
container header; without one, its first body line supplies the header. A `ttrp` fence may instead contain a
complete canonical decision or container block. The canonical parser validates headers. Fragment
interiors remain verbatim; the Markdown walker and formatter never rewrite them.

Each container belongs to the preceding skeleton and implements the nearest preceding paragraph. The derived
`.ttrd` records container identities, fence indices, Markdown spans, canonical spans and sentence associations.
Containers before a skeleton are `DOC-001`; duplicate skeleton/container names are `DOC-002`; unsupported fence
languages are `DOC-004`.

For several recipes, give **each** skeleton a `recipe: <name>` line. Outputs are `<name>/<name>.ttrp` and
`<name>/<name>.ttrd` beside the document, plus `<name>/README.md` and `<name>.bundle/README.md`. A single unnamed
skeleton derives `<document-basename>.ttrp` and `.ttrd`. Its recipe identifier drops an `.en`/`.cs` language suffix, normalizes punctuation to underscores, and prefixes a leading digit with `_`. `--out` changes the output root. Plain `.ttrp` recipes also
receive the explanation README inside their bundle. READMEs list every route's reason and detail contexts, reads
with catalogue labels, the pieces the recipe names, parameter values and labels, and the mode verdict.
`--lang en|cs` changes presentation; identifiers and canonical recipe bytes remain unchanged.

## One recipe in several languages

A document may stand in several languages, such as `releasing.md` and `releasing.cs.md`, and each derives the same recipe. The
prose, the comments and the spaces, also those of an SQL text, and the language of the sentences (`ttrb` or `ttrb-cs`) may
differ, and so may an import that changes nothing. What counts is what the recipe compiles to: its fingerprints, and those of
the rule sets, shared queries and LLM calls it uses, and the package it names. The reasons after `because:` have a fingerprint too, so they are not
translated.

`ttrp build` compares a document with the others that derive a recipe of its name: those in its directory, and those whose
recipe stands derived in the project or in `--out`. When two of them differ, the build writes nothing and names both
(`TTRP-DOC-002`). Change the documents alike, then build each of them; the order does not matter. A document with an error of its
own is not compared.

One case is not seen: two documents in two directories with one `--out`, when the one built last is changed and built again.
What stands derived names that document only, so its recipe and bundle replace those of the other. The next build of the other
document finds it. A pipeline that builds every document is safe; so is a directory for both, or an `--out` for each.

`ttrp check` compares the derived recipes that stand in the project in the same way, so build every language after a change.
`--derive-only` compares alike, and writes no bundle. When the model is not there yet, it compares the texts as they are
written, and sentences in two languages not at all. An editor does not compare them.

A recipe of the same name written by hand is a second one, and an error (`TTRP-PRS-010`).

## Annotations

Annotations are immutable per document SHA. Readers ignore unknown fields and types; unknown types are skipped with a warning. The producer JSON schema remains strict. The optional `<recipe>.annotations.json` lives beside the source
or derived recipe. Its published [schema](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttrp-doc/src/main/resources/annotation-record.schema.json)
and `org.tatrman:ttrp-doc` types describe proposals and human reviews. A human `Verdict` rejecting a `Link` removes
only that block/sentence association from `.ttrd`; it cannot edit recipe code. A record for another document SHA
is refused. The Platform resolver owns annotation synthesis.

Recipe conformance with `--engines pg,duckdb,polars` uses unscoped SQL fixtures such as
`--fixture schema.sql --fixture sample.sql`. Cross-storage fixtures such as `--fixture erp_db=erp.sql` and
`--fixture automation_db=automation.sql` support `pg,duckdb`. Requesting Polars with storage-scoped fixtures
returns exit 2 and `polars does not run cross-storage recipes yet` before any fixture is read or engine opened.
Staged-input support is tracked in [#283](https://github.com/Collite/ttr-core/issues/283).

For Hartland and ai-models CI, use the reusable `ttrp-check.yml` workflow with a pinned toolchain version. It checks
all matching Markdown recipes after checking out the consumer repository. Both consumer repositories can use the same job (replace `TOOLCHAIN_TAG` and `PUBLIC_VERSION` with the reviewed release pin):

```yaml
jobs:
  recipes:
    uses: Collite/ttr-core/.github/workflows/ttrp-check.yml@TOOLCHAIN_TAG
    with:
      toolchain-version: PUBLIC_VERSION
      recipes: 'recipes/**/*.md'
      exclude: '**/README.md'
      lang: en
```

The `exclude` glob (default `**/README.md`) removes generated READMEs from the source matches; a literate recipe is not named README.md. The `lang` input (default `en`, also `cs`) must match the committed README language.

The workflow installs the pinned public CLI distribution from Maven Central and executes every matched source;
no matched files is an error. Hartland can point `recipes` at its literate automation directory; ai-models can point
it at the corresponding package documents. For an already installed toolchain:

```sh
find recipes -name '*.md' ! -name README.md -print0 | while IFS= read -r -d '' file; do
  ttrp build "$file" --check
done
```

The AU fixture documents in `packages/kotlin/ttrp-doc/src/test/resources/docs/` show the complete H-1 and the three
H-2 recipes, with committed derived programs and provenance. The canonical writer fixes member separators while
preserving each block interior; executable statement goldens prove equivalence to the original `17` fixtures.

TTR-B recipe examples:

```text
Keep the latest snapshot per item and warehouse.
Keep only rows where placed_date is within the last 30 days.
Compute days_open as the working days since decided_date.
Decide hold_sales when n_short > 0, because "stock shortfall", showing shortfall.
Decide; a row may take several routes.
Otherwise decide release.
```

A latest-snapshot sentence infers only a unique temporal key attribute in the imported model (including a calendar
surrogate key). If the date is ambiguous, write `Keep the latest snapshot by captured_on per item and warehouse.`
Parameter mentions such as `the price tolerance` resolve through imported parameter labels; `:tolerance` remains
available. A decision's pipeline precedes its route sentences. Fixed Czech `Rozhodni`, `protože`, `s detailem`,
`Rozhoduj výlučně` and `Jinak nic` forms share the same AST; morphology-dependent forms remain with LM/NLS (D-64).
The optional `TtrbRecipeWiring.parse` API reads `Do release with order as order_number.` with explicit routes
supplied by the canonical skeleton. It never invents which verdict routes trigger the action (D-30).
