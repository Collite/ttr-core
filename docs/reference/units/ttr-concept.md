# ttr-concept

The conceptual-model (`cn`) layer of TTR. A caller proposes a frame over concept IDs: a `statement.v1` (a read),
an `assertion.v1` (a write) or a phase to render. The module validates, lowers, explains and renders that frame:

- a statement lowers to a `plan.v1` through the md path;
- an assertion lowers to an E-R row payload;
- `definitionRender` renders a phase or defined quality on the md layer (a TTR-P predicate for `ttrp-emit`) or on the
  er layer (SQL over entities in the shared dialect).

It calls no LLM and no server, and does no I/O while it lowers. The same model and frame always give the same bytes.
The language side of the conceptual model is in the manual, [chapter 20](../../manual/en/20-conceptual-model.md).

Package: `org.tatrman.concept`. The wire messages (`statement.v1`, `assertion.v1`, `concept.v1`) come from
[ttr-plan-proto](ttr-plan-proto.md).

## Build and test

```sh
./gradlew :packages:kotlin:ttr-concept:test
./gradlew :packages:kotlin:ttr-concept:check   # also runs verifyNoLlmDependency and verifyLineageCharset
```

| What | How |
|---|---|
| Rewrite the oracle-made golden expectations | `./gradlew :packages:kotlin:ttr-concept:test -Pcn.goldens.regen` (a Gradle property; a `-D` does not reach the test JVM) |
| Run the live PostgreSQL suite (`ConceptLiveSpec`) | `TTR_CONN_ERP_PG=postgresql://user:pass@host:port/db ./gradlew :packages:kotlin:ttr-concept:test --tests 'org.tatrman.concept.ConceptLiveSpec'`; with `TTRP_CONFORM_PG=1` instead it uses the local ttrp-pg. Without either it skips. CI runs it in [`conformance-ttrp.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/conformance-ttrp.yml). |

The goldens live in
[`src/test/resources/goldens/`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-concept/src/test/resources/goldens)
(format in its README). Each expectation comes from an oracle that is independent of the code under test, and all
of them run in `check`. Cases that wait on a primitive that does not exist yet are pinned in
`ConceptGoldenSpec.PENDING`; adding one is a deliberate edit.

## Loading a model

`ConceptService` works over a `ResolvedCnModel`: the reconciled ttr-metadata `Model`, every `definition:` /
`members:` / `filter:` block parsed and name-resolved, the snapshot hash every lower echoes, and the md tier a
statement lowers through.

```kotlin
val snapshot = FileBasedSource("models", 100, LocalFsStorage(id = "models", rootPath = root)).load()
val model = ModelReconciler(ModelDescriptor(id = "models", name = "models")).reconcile(listOf(snapshot)).model
val cn = ResolvedCnModel.of(model, md = MdRepo.loadFrom(root)) // snapshotHash defaults to the model version
val svc: ConceptService = CnConceptService(cn) // clock: Clock = Clock.systemUTC()
```

`md` is null when the root declares no cubelet; `statementLower` then refuses. The clock gives "today" only where a
frame names no day (a statement without `as_of` whose phase reads `:as_of`, an md rendering without `asOf`). Pass a
fixed clock to pin it.

## ConceptService

| Call | Returns |
|---|---|
| `statementValidate(s)` | `cn/*` findings: references, ambiguity, missing time, reachability per consumer |
| `statementLower(s)` | `LowerResult`: the `plan.v1`, the md dot-path it came from, and the provenance (binding paths, inlined definitions, bound parameters, as-of, grammar and catalog versions, snapshot hash) |
| `statementExplain(s, locale)` | `Explanation`: the sentence in `en` or `cs`, with a phase filter's definition in words |
| `assertionValidate(a)` | `cn/*` findings: everything `assertionLower` would refuse |
| `assertionLower(a)` | `RowObjects`: the event's row (`entity`, attribute to value text), `assertedAsOf`, `meta`, `obligations` |
| `assertionExplain(a, locale)` | `Explanation`: the inspector's line |
| `definitionRender(target, layer, dialect, options)` | `Rendering`: the text, the placeholders it reads, the definitions it inlined |
| `materialize(phase, dialect)` | `ModelText`: a `def query` and the entity stacked on it, as model text |
| `hygieneReport()` | `HygieneReport`: grade, `via`, groundings, hop, redundant terms, definitions |

A frame the service cannot serve is refused with error-grade findings (no plan, no rows, no text), never with an
exception. Every lower calls its validate first.

- **Statements** bind each slot through its `cn2md` grounding, inline phases transitively (rendered on md), bind
  `:name` from the world and `:as_of` from the frame.
- **Assertions** lower to one row, the event's. They carry FK values only: a participant carries a resolved member,
  and a two-hop participant becomes an `Obligation` the writer checks. Instants are written as the frame writes them
  (cn never converts); an imprecise stored upper bound becomes the next granule; an absent end is NULL with its end
  state in `meta`. The module never writes: the payload is data, and `PuritySpec` checks that it has no JDBC and no
  DML.
- **Explanations** come from the frame, never from a lowering. Labels resolve by locale label, then locale lexicon
  term, then English label, then the name in words. A definition the verbaliser cannot say reads as its source in
  quotes. A refused frame is still explained and ends `— refused: <slug> (<subject>)`. Any other locale reads
  English, with `cn/explain-locale-fallback`.

## Rendering definitions

`RenderOptions`:

| Field | Default | Meaning |
|---|---|---|
| `mode` | `PREDICATE` | `PREDICATE`: `SELECT <bearer key> FROM <bearer> WHERE …`. `CONTEXT`: the bearer joined to `candidates`, sub-terms lifted to joins and projected. |
| `placeholderStyle` | `CURLY` | `{name}` (the translator's style) or `COLON` (`:name`) |
| `asOf` | null | The evaluation instant; null means today on the clock (an er `latest(…, by:)` is then unbounded) |
| `candidates` | null | In `CONTEXT` mode: the phase whose bearer keys the context |
| `columns` | `[]` | What the projection carries after the keys: a participant, a grounded quality, a defined quality |

A caller translates an er rendering over `ErModelHandle`, the model's er and db tiers and their `er2db` mappings as
the translator's `ModelHandle`:

```kotlin
val phase = ConceptRef.newBuilder().setQname("cn.ShortLine").build()
val r = svc.definitionRender(phase, Layer.ER, "postgresql", options)
val plan = Translator(ErModelHandle(model)).parseToRelNode(r.text, Language.SQL,
    targetSchema = SchemaCode.DB, sourceSchema = SchemaCode.ER, parameters = /* r.parametersRead, bound */)
```

The handle carries no saved-query bodies. An entity stacked on a logical query (what `materialize` writes) therefore
does not translate over it; the translator reports `saved_query_body_missing`. A host that serves materialized phases
supplies its own handle with the bodies.

## Extraction types

`org.tatrman.concept.extract.SchemaRenderer` renders an er entity's document-extraction annotation types as JSON
Schema 2020-12, from the model:

- `Statement[<entity>]`: one extracted assertion (`spans`, `verbatim`, `concept`, `attributes`, `modifiers`,
  `confidence`);
- `Record.<entity>`: the consolidated shape (`attributes`, `modifiers`, `evidence` with roles, `history`, `conflicts`,
  `consolidationRun`).

Attributes are typed from the er model. Keys are excluded. A decimal's scale is `x-ttr-scale`, not `multipleOf`. A
single-column relation join (a `join:` pair, or an fk-only relation's FK read through the `er2db` bindings) becomes a
`Ref`. A closed vocabulary becomes an `enum`; a data-backed one `x-ttr-vocabulary`. `modifiers` are the attributes
behind the grounded concept's qualities tagged `tags: ["modifier"]` (its own or inherited) that land on the entity.
Entities are named `review` or `er.entity.review`; a name two entities share is refused.

`TypeRegistryRenderer.renderPack` writes `types/generated/Statement.<e>.schema.json`, `Record.<e>.schema.json` and an
`index.json` (each file's sha256 and the model's content hash, `cli.ModelContentHash.of(<model root>)`, which is the
same on every clone). The output is canonical JSON (`SchemaJson.canonical`: keys in code-point order, two-space
indent, no exponent numerals); `src/test/resources/canonical.sample.json` pins the bytes. The goldens are in
`src/test/resources/worlds/hartland-dx/expected/`.

## Candidates

`org.tatrman.concept.candidate` reads and writes `cn-candidate.v1` proposals for the conceptual model (a concept, a
term or an open-tier relation, with provenance and status) and turns a promotion into a model text change. The
contract is
[`cn-candidate.v1.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttr-concept/src/main/resources/schemas/cn-candidate.v1.schema.json).

## Guarantees, tested

| Guarantee | Check |
|---|---|
| Deterministic: every golden's result is byte-identical twice over one model and over an independent reload with shuffled file order and shuffled maps; a frame that fixes its day never reads the clock | `DeterminismSpec` |
| Pure: no `java.net`, file I/O, resource read, `getenv` or process outside `cli/`; no wall clock but the injected one; no randomness | `PuritySpec` (over the compiled classes) |
| No LLM: no LLM, gateway or HTTP-client artifact on the runtime classpath | `verifyNoLlmDependency` (in `check`), `NoLlmDependencySpec` |

## CLI: `ttr`

The module is also an application, `applicationName = "ttr"`, main class `org.tatrman.concept.cli.MainKt`. It carries
the `cn` commands and the `md hop` command from `ttr-metadata-cli`. Other modules also build a launcher named `ttr`;
there is no umbrella launcher.

```text
ttr cn hygiene <model-dir> [--format text|json] [--fail-on error|warning]
ttr cn materialize <model-dir> <cn.Phase> [--dialect postgresql] [--out <dir>]
ttr cn render-types --model <model-dir> --entities review,claim --out <pack-dir>
ttr md hop <model-dir> [--all] [--format text|json] [--fail-on error|warning]
```

| Command | Does | Exit codes |
|---|---|---|
| `cn hygiene` | Prints the hygiene report per concept (grade, `via`, grounding, hop and landing, core vs open, dangling groundings, redundant terms, phase-as-default, retired codes), then the definition-level findings. Load errors go to stderr. | 0 report printed, nothing at or above `--fail-on`; 1 a finding at or above `--fail-on`; 2 usage, or the model could not be read |
| `cn materialize` | Writes the phase's er rendering as model text: a `def query <phase>_q` and the entity stacked on it, in the phase's package. Printed, or written under `--out` as `<phase>.ttrm`. A definition that reads a `:name` parameter or `:as_of` is refused (`cn/materialize-parametric`). `--dialect` defaults to `postgresql`. | 0 written; 1 refused (diagnostic on stderr); 2 usage, or the model could not be read in full |
| `cn render-types` | Writes `Statement.<e>.schema.json`, `Record.<e>.schema.json` and `index.json` under `<pack-dir>/types/generated/`. A `*.schema.json` there that the new index does not list is deleted first; nothing else under `--out` is touched. | 0 written; 2 usage, the model could not be read in full, or an entity is unknown or cannot be rendered |

A usage error (unknown flag, missing argument) exits 2, not Clikt's default 1.

From the repository root, the `just` recipes build the launcher (`installDist`) and run it, with paths relative to the
repo root:

```sh
just cn-hygiene <model-dir> [--format text|json] [--fail-on error|warning]
just cn-materialize <model-dir> <cn.Phase> [--dialect …] [--out <dir>]
just render-types --model <model-dir> --entities review,claim --out <pack-dir>
```

The launcher is at `packages/kotlin/ttr-concept/build/install/ttr/bin/ttr`.
