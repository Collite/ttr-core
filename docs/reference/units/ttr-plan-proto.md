# ttr-plan-proto

The canonical wire formats of the TTR-P plan pipeline and the conceptual-model frames, as Protocol Buffers. This
module owns the `.proto` files. It publishes them as `org.tatrman:ttr-plan-proto` (Maven: generated Kotlin/Java
classes plus the `.proto` files as jar resources); the `ttr-plan-proto` PyPI wheel is built from the same files in
`packages/python/ttr-plan-proto`.

The protos are message-only: no `service` blocks, no gRPC stubs.

## The protos

Nine files under
[`src/main/proto/org/tatrman/`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-plan-proto/src/main/proto/org/tatrman):

| File | Package | Holds |
|---|---|---|
| `plan/v1/plan.proto` | `org.tatrman.plan.v1` | The RelOp plan tree: `PlanNode`, `Expression`, `AggregateCall`, `SchemaCode`, row writes, procedure calls, … |
| `plan/v1/context.proto` | `org.tatrman.plan.v1` | `PipelineContext` (user, roles, schema code) and `Warning` |
| `plan/v1/parameters.proto` | `org.tatrman.plan.v1` | `ParameterBinding`, `Value` |
| `transdsl/v1/transdsl.proto` | `org.tatrman.transdsl.v1` | The Transformation DSL AST |
| `dfdsl/v1/dfdsl.proto` | `org.tatrman.dfdsl.v1` | The DataFrame DSL pipeline |
| `concept/v1/refs.proto` | `org.tatrman.concept.v1` | `ConceptRef` and candidate references |
| `statement/v1/statement.proto` | `org.tatrman.statement.v1` | `statement.v1`, the cn read frame |
| `assertion/v1/assertion.proto` | `org.tatrman.assertion.v1` | `assertion.v1`, the cn write frame |
| `translate/v1/translator.proto` | `org.tatrman.translate.v1` | Enums only: `Language`, `SqlDialect` |

Each proto's `java_package` equals its `package`. The Kotlin helpers `parseSchemaCode` and `schemaCodeToToken`
(`org.tatrman.plan.v1`) ship in the same jar.

Consumers in this repo: [ttr-translator](ttr-translator.md) (island to RelNode to SQL and `plan.v1`),
[ttr-concept](ttr-concept.md) (the cn frames), and `ttrp-emit`.

## Build and test

```sh
./gradlew :packages:kotlin:ttr-plan-proto:check
```

`check` runs the round-trip specs and `verifyProtosInJar`, which fails unless exactly 9 `.proto` files are bundled in
the jar. The bundled files are the import-path contract: a consumer's protoc include path extracts them from the
dependency jar without regenerating. Adding or removing a proto means updating that count in
[`build.gradle.kts`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttr-plan-proto/build.gradle.kts).

## Evolution

Field numbers and types are append-only within `v1`; the protos mark reserved ranges and the next free number. A
breaking wire change needs a new `v2` package.

A reader built before a `PlanNode` member existed sees `NODE_NOT_SET` for it, not an error of its own. Update every
reader on the path before the first plan with a new member is sent. The newest member is `procedure_call` (19).

## Release

The Maven artifact is released together with `ttr-translator` under the tag `translator/v<x.y.z>` (lane `translator`
in [`.github/workflows/publish.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish.yml)).
The Python wheel is released under `python-plan/v<x.y.z>-RELEASE`
([`.github/workflows/publish-python.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish-python.yml)).
