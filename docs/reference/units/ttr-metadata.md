# ttr-metadata

The Kotlin model loader, reconciler, typed model graph and metadata query library, and the projections that export a
model to other formats. Package root: `org.tatrman.ttr.metadata`. The command line over it is `ttr-metadata`
(module `ttr-metadata-cli`), described in the [metadata CLI manual](../../manual/metadata-cli.md).

## Build and test

```sh
./gradlew :packages:kotlin:ttr-metadata:test
./gradlew :packages:kotlin:ttr-metadata:renderTtrMdg   # writes build/distributions/ttr-mdg.xml
```

`KindListSpec` compares the export kind decisions with the generated grammar property map; regenerate the map with
`pnpm --filter @tatrman/grammar prebuild` before the tests.

## World host packages

A consumer with reconciled loader files constructs
`WorldResolver(snapshot, LayoutResolver.packagesFromFiles(files))`. The provider uses each file's declared package,
or the loader's computed package for files without a declaration. Host prefixes match whole package segments,
including descendants. A supplied provider is authoritative: missing entries refuse, and checkout directories never
add scope. Engine and storage overlays and world fingerprints keep their own rules.

The one-argument `WorldResolver(snapshot)` constructor stays for existing consumers. It keeps path-based host
validation: whole directory segments match, with dots read as directories (`acme.sales` matches `/acme/sales/`). It
depends on the checkout, because the snapshot alone does not keep the loader's package identity. Use the provider
constructor to resolve worlds independently of checkout paths; the TTR-P checker and the native export CLI do.

## Schema bindings: a db table's physical address

`SchemaBindings.read(<checkout>/modeler.toml)` reads `[schemas.<handle>]` (`database`, `db-schema`, `dialect`) and
the manifest's issues. Pass the result to the source it belongs to, `FileBasedSource(…, schemaBindings = bindings)`:
each `DbTable` then carries `database` / `dbSchema` from the binding of its own namespace (`model db schema dbo`
reads `[schemas.dbo]`), so one handle can mean different schemas in different sources.

- A key that is absent or blank reads as unbound (null).
- A table whose handle has no binding, or a binding without `db-schema`, stays unbound; the source reports each such
  namespace once as an INFO notice.
- A missing manifest, or one without `[schemas.<handle>]` (the legacy `declared` / `namespaces` keys are not
  bindings), is no binding and no issue.
- Malformed TOML, or a binding of the wrong shape, is a `manifest-invalid` error. `dialect = "mssql"` reads as
  `tsql` with a `manifest-schema-dialect` warning.

`ttr-metadata load` and `lint` pass the checkout's bindings, so `lint --strict` on a `.ttrm` checkout matches
`load --strict`; `export` does not, as its outputs carry no address. Kotlin does not read package
`default-schema`, `[defaults].schema` or slot resolution; refs and qnames keep the handle (`db.dbo.Studium`). Those
stay with the TypeScript editor (`@tatrman/semantics`).

## Bindings: which ones are those of an entity

`EntityBindings(model)` in `org.tatrman.ttr.metadata.world` is the one place that compares the names of `er2db`
bindings. `of(entity)` and `of(attribute)` give the bindings, `ofEntity(name)` and `ofAttribute(name)` do so by name,
and `target(name)` gives the object that a target leads to.

- A binding may write the package in front, `shop.er.entity.order`, and the package may have several parts. The
  binding of an entity counts for the entity of that package, the binding of an attribute for every one of the name.
- A target may have its package and its kind in front, `shop.db.dbo.table.orders`.
- `check(entity)` throws an `IllegalArgumentException` if a binding means the entity or an attribute of it and does not
  lead to it, or if two bindings lead to two different targets. A different `whereFilter` is a different target.
- A package with the name of a schema as its first or second part, `db.retail` or `shop.db`, is not recognised in front
  of a name: `shop.db.er.entity.order` is an object of the schema `db`.

`MetadataQuery.erToDb` answers by it: `dbQname` is the name of the object in the model, or the name as written if the
model has none.

## Export: projections

There are two export sources:

- `GraphDotExporter` reads the typed `ModelGraph` for diagrams.
- The external metadata projections read `DefinitionSet.from(load.files, load.model, grammar, snapshot)`: every
  parsed definition, including MD, CN, lexicon and binding definitions. `LoadResult.files` keeps the loader's
  `LoadedFile` objects.

### Identity and the definition graph

`DefinitionSet.entries` is sorted by UTF-8 qname, then kind. Identity is kinded and independent of the package:

| Kind | Identity |
|---|---|
| DB | `db.<schema>.<table>[.<column>]` |
| ER entity, attribute | `er.entity.<entity>[.<attribute>]` |
| ER relation | `er.relation.<relation>` |
| MD | `md.<kind>.<name>` (dimension attributes append `.<attribute>`) |
| CN | `cn.<stereotype>.<name>` |
| Binding | `<binding_kind>.<name>` |
| Area | `area.<name>` |

DB and ER entity and attribute identities agree with `QualifiedName.dotted()`. Typed ER relations without a kinded
spelling inherit their file namespace; external relations always use the kinded spelling. The original AST, package,
relative file and schema stay available to writers.

`DefinitionGraph.build(set)` derives bodiless nodes and edges, harvests concept sugar, keeps binding identities on
edges, and attaches every lexicon term form by locale. Concept IRIs may override `urn:ttr:<world>:<qname>`.
Expression text stays in the definition set; graph nodes and binding edges link to it through `hasDefinition` and
`definitionRef`. Missing references become minimal `unresolved` stubs. Structural package and physical-schema
endpoints are minimal external nodes too.

`ExportKinds` records which kinds export. Node kinds: schema, table, view, column, foreign_key (grammar `fk`),
entity, attribute, relation, domain, dimension, map, hierarchy, measure, cubelet, kind, role, phase, quality, event,
relation_type and area. Bindings become edges; lexicon terms become synonyms. Excluded: world plumbing (storage,
engine, executor, project, worldSchema, world), query, index, constraint, procedure, process, automation and all six
automation definition kinds, deprecated CNC roles and `er2cnc_role`, and `drill_map`. Adding a grammar kind needs an
explicit export decision (`KindListSpec` fails until it has one).

### Scope

`ExportScope(packages, areas).apply(graph, set)` selects nodes before projection. Areas select their packages and
the entities (and attributes) they name. Selectors form a union; null is unrestricted and an empty selector selects
nothing. Package selectors include descendants. Edges that touch a selected endpoint stay, and every other endpoint
becomes a stub with only `id`, `kind` and `external`. `scope.header` supplies the deterministic header value.

### The `Exporter` facade

`Exporter` returns one of `ExportResult.Single` (a named UTF-8 file), `Bundle` (files for the caller to archive),
`CannotCarry` (a stable lossiness id), `SinceUnknown` (a `since` without the previous ids) or `NotBuilt` (a registered
format that has no writer yet). Unknown model, format or profile names are usage errors.

| Format | Output | Profiles |
|---|---|---|
| `graph.json` | `graph.json` | — |
| `defs.json` | `defs.json` | — |
| `dot` | Graphviz | — |
| `ttr` | Canonical TTR | `canonical` |
| `ttl` | `cn.ttl` | `both` (default), `owl`, `skos` |
| `xmi` | `model.xmi` | `ttr-mdg/1`; `ea-erd/1` is `NotBuilt` |
| `yaml`, `ossie`, `uc`, `tmdl`, `pdm`, … | — | `NotBuilt` |

Models: `world`, `cn`, `md`, `er`, `db`, `lexicon`, `bindings`; binding families such as `cn2md`, `cn2er`, `cn2db`,
`md2er`, `md2db`, `er2db` can be selected separately.

### Writers

- **JSON.** Explicit builder insertion order, compact UTF-8, one trailing LF. `defs.json` follows the checked-in
  grammar property order (an exact drift test guards it), then sorts kept free-form and structural AST keys
  bytewise. Nested definitions carry `id`; lexicon definitions carry `locale`. Embedded language text is opaque
  `{block, tag}` data. Reference resolution is shared with the graph, including implied concepts; scalar identifier
  enums stay scalars. It projects the kept parsed AST, without source spans or trivia.
- **Turtle.** `TurtleWriter` emits `cn.ttl` for `cn` or `world`. Every profile keeps the ontology header and the
  asserted `ttr:` semantics; standard aliases follow the profile. Grounding targets stay IRIs only. Schemes and area
  membership are kept; scoped-out concepts keep their authored identity without exposing their definition.
  Definitions and members are opaque text; lexicon forms and examples keep their language tags. Classes, properties
  and serialization rules are in the [TTR RDF vocabulary](../rdf-vocabulary.md). Jena is test-only; the runtime
  dependency rules ban it.
- **XMI.** JDK StAX and UUIDv5 identities: one UML model with TTR packages, standard stereotype applications, and EA
  extension tags and connectors. The versioned YAML profile generates the installable MDG through `renderTtrMdg`.
  Installing and checking it in Enterprise Architect: [Import to Enterprise Architect](../../how-to/import-to-enterprise-architect.md).
  The local oracle covers UML and EA shapes, a Sparx MDG reference, byte goldens and all local references; a live
  EA import is not part of the test suite.

No writer adds timestamps.

### What callers supply

- Connections: callers read `connections.toml` and pass `ConnectionDescriptor` values with only `id`, `database`,
  `schema` and public `locators`; the library has no TOML runtime dependency.
- Renames and deltas: callers read authored `renames.yaml` with `Rename.read` and supply the previous graph's node
  and binding-edge ids for `since`. `ExportDelta` compares snapshot version strings lexically, so versions must sort
  lexically in version order (for example zero-padded sequential ids). Renamed-from ids are excluded from `removed`.
- The snapshot ring, the previous-graph reader and tar.gz assembly belong to the callers.

### Registry

Registry callers pass the reconciled `files` and merged `exportSidecars` to `swap`; `MetadataRefresher` does so on
refresh. Capture one snapshot per request, including its eight-version id history. Snapshot ETags derive from ordered
source versions. Export identity collisions are errors on the projection path and do not block a model refresh; the
id history deduplicates identities.
