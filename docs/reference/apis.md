# APIs

ttr-core serves no gRPC service and calls none. Its interfaces are wire formats (protos), two language servers, one
WebSocket protocol, one MCP server, JSON schemas and command-line tools. The catalog entities for the protos and the
MCP server are generated; see [Units](../catalog/units.md).

## Wire formats (protos)

All nine files live in the `ttr-plan-proto` unit under
[`packages/kotlin/ttr-plan-proto/src/main/proto/org/tatrman/`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-plan-proto/src/main/proto/org/tatrman).
They declare messages and enums only, no `service`. They ship as the `org.tatrman:ttr-plan-proto` jar (generated
classes plus the `.proto` files as resources) and the `ttr-plan-proto` wheel.

| Package | Files | Holds |
|---|---|---|
| `org.tatrman.plan.v1` | `plan.proto`, `context.proto`, `parameters.proto` | the plan wire format: the relational plan tree, the pipeline context, parameter bindings |
| `org.tatrman.transdsl.v1` | `transdsl.proto` | the transformation DSL wire form |
| `org.tatrman.dfdsl.v1` | `dfdsl.proto` | the DataFrame DSL wire form |
| `org.tatrman.concept.v1` | `refs.proto` | the references the conceptual-model frames share: concepts, members, confidences, instants, periods |
| `org.tatrman.statement.v1` | `statement.proto` | the read frame of the conceptual model, which `ttr-concept` validates and lowers to `plan.v1` |
| `org.tatrman.assertion.v1` | `assertion.proto` | the write frame of the conceptual model, which `ttr-concept` validates and lowers to E-R rows |
| `org.tatrman.translate.v1` | `translator.proto` | the engine enums (language, SQL dialect) of the translator library |

The `ttr-plan-proto` build fails unless exactly nine `.proto` files are packed into the jar. Unit page:
[ttr-plan-proto](units/ttr-plan-proto.md).

## The TTR-M language server (`@tatrman/lsp`)

One server for every host: a stdio entry for VS Code and IntelliJ, a Web Worker entry for browser hosts. It
implements the standard LSP methods plus 23 custom `modeler/*` requests, all registered in
[`packages/lsp/src/server.ts`](https://github.com/Collite/ttr-core/blob/master/packages/lsp/src/server.ts).
The list with parameters is on the unit page [lsp](units/lsp.md); the structured-authoring requests are described in
the manual, [LSP requests](../manual/lsp-requests.md).

## The TTR-P language server (`ttrp-lsp`)

Standard LSP plus ten custom requests under the `ttrp/` prefix, declared in
[`TtrpCustomApi.kt`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttrp-lsp/src/main/kotlin/org/tatrman/ttrp/lsp/protocol/TtrpCustomApi.kt):

| Request | Answers |
|---|---|
| `ttrp/getGraph` | the authored graph and the derived orchestration overlay |
| `ttrp/getWorld` | the resolved world (engines and targets) of the document |
| `ttrp/getLayout`, `ttrp/setLayout` | read or rewrite the `.ttrl` view-state sidecar |
| `ttrp/applyGraphEdit` | a structured edit, answered as a `WorkspaceEdit` |
| `ttrp/transpile`, `ttrp/run`, `ttrp/explain`, `ttrp/validate` | compile, run, explain or validate a recipe |
| `ttrp/authoringContext` | the prompt-ready authoring context; its JSON schema is [`authoring-context.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttrp-lsp/src/main/resources/authoring-context.schema.json) |

A versioned request whose document version is stale is refused with `ContentModified` (-32801). Transports: stdio
(the `ttrp-lsp` launcher) and WebSocket at `/lsp` on the Designer backend.

## The Designer backend protocol (`ttr-designer-server`)

JSON-RPC 2.0 over WebSocket at `ws://127.0.0.1:<port>/ttrm` (default port 7270), one message per frame, loopback
only and without authentication. Methods use the `ttrm/` prefix (`ttrm/getStatus`, `ttrm/getModelIndex`,
`ttrm/getObject`, `ttrm/search`, `ttrm/getWorld`, layout, graph-edit and member methods, and the notification
`ttrm/modelChanged`). The table with parameters is on the unit page
[ttr-designer-server](units/ttr-designer-server.md).

## MCP (`ttr-md-agent`)

MCP over streamable HTTP at `http://127.0.0.1:3535/mcp`, with three tools: `md_resolve`, `md_explain` and
`md_list_members`. Shapes: [ttr-md-agent](units/ttr-md-agent.md).

## JSON schemas

| Schema | Describes |
|---|---|
| [`packages/grammar/schemas/model-yaml.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/grammar/schemas/model-yaml.schema.json) | canonical YAML model documents (generated from the grammar) |
| [`packages/grammar/schemas/profile.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/grammar/schemas/profile.schema.json) | YAML dialect profiles |
| [`packages/grammar/schemas/pieces-yaml.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/grammar/schemas/pieces-yaml.schema.json) | a workflow, a recipe or a rule set in YAML (written by hand) |
| [`packages/package-sdk/schemas/layout.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/package-sdk/schemas/layout.schema.json) | the layout document |
| [`packages/package-sdk/schemas/report.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/package-sdk/schemas/report.schema.json) | the open report format |
| [`annotation-record.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttrp-doc/src/main/resources/annotation-record.schema.json) | annotation records of literate recipes (shipped in the `ttrp-doc` jar) |
| [`authoring-context.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttrp-lsp/src/main/resources/authoring-context.schema.json) | the `ttrp/authoringContext` answer |

The lexicon, skill, bundle-manifest and concept-candidate schemas ship as resources of `ttr-lexicon`, `ttrp-emit` and
`ttr-concept`. The canonical YAML schemas are described in the manual:
[Canonical YAML schemas](../manual/en/canonical-yaml-schemas.md).

## Command-line tools

The launchers and how to build them: [Run the tools locally](../how-to/run-locally.md#the-command-line-tools).
