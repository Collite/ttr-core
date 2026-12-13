# ttr-designer-server

A repo-attached backend for a graphical TTR Designer. It loads one model repo with `ttr-metadata` and serves it over
WebSockets on the loopback interface:

- `/ttrm`: the TTR-M model protocol, JSON-RPC 2.0 (model index, graphs, objects, search, worlds, `.ttrl` layouts,
  `.ttrg` graph edits, member catalog);
- `/lsp`: the TTR-P language server (`ttrp-lsp`) over the same engine;
- `GET /out/{name}`: one file from the current run's bundle `out/` directory.

The server is a Ktor CIO application (main class `org.tatrman.ttr.designer.server.ApplicationKt`). It is not
published as an artifact.

## Run

```sh
./gradlew :packages:kotlin:ttr-designer-server:run --args='--repo <path> [--port 7270]'
```

| Flag | Default | Meaning |
|---|---|---|
| `--repo <path>` | required | The model repo root. If `<repo>/models` exists it is the storage root (package = directory under `models`); otherwise `<repo>` itself. |
| `--port <n>` | `7270` | The listen port |

Every flag takes a value; a flag without one, or a bare argument, stops the start. Unknown flags are ignored. The server watches the storage root and
reloads the model on change.

Endpoints: `ws://127.0.0.1:7270/ttrm`, `ws://127.0.0.1:7270/lsp`, `http://127.0.0.1:7270/out/{name}`.

Test: `./gradlew :packages:kotlin:ttr-designer-server:test`.

## Security posture

- Binds `127.0.0.1` only, never `0.0.0.0`. No auth, no token, no TLS; single user. The loopback bind is the security
  boundary.
- Both WebSocket routes check the `Origin` header against cross-site WebSocket hijacking: a request with no `Origin`
  (a non-browser client) or a loopback origin (`localhost`, `127.0.0.1`, `::1`) is allowed; any other origin, and the
  opaque origin `null`, is closed with `VIOLATED_POLICY`.
- `/out/{name}` serves a single regular file from inside the out directory; path traversal answers 403, a missing
  file or no run output 404. No directory listing.

## The `/ttrm` protocol

JSON-RPC 2.0 over WebSocket, one text frame per message. `protocolVersion` is `1` (from `ttrm/getStatus`). Batches
(a JSON array) are refused with `-32600`. Inbound notifications (no `id`) are dropped.

### Model methods

| Method | Params | Result |
|---|---|---|
| `ttrm/getStatus` | — | `{protocolVersion, modelVersion, loadedAt, repoRoot, issues[{message, file}]}`. The handshake; answers before a model is loaded (`modelVersion: null`). |
| `ttrm/getModelIndex` | — | `{modelVersion, packages[], schemas[], areas[], counts{objects, schemas, areas}, writability}` |
| `ttrm/getModelGraph` | `{scope?: {package?, schema?}, edgeTypes?: string[]}` | `{nodes[], edges[{from, to, type}]}`. An unknown package or schema in `scope` is `-32002`. |
| `ttrm/getObject` | `{qname}` | `{object, sourceLocation, references}`; `references` is always `[]` |
| `ttrm/search` | `{query, algorithm?, limit?}` | `{hits[{qname, score, matchedField}]}`; `algorithm` defaults to `all` |
| `ttrm/refresh` | `{force?}` | `{outcome: "refreshed" \| "in-flight", modelVersion}` |
| `ttrm/getWorld` | `{qname?}` | No `qname`: `{worlds[]}`. With `qname`: `{qname, fingerprint, engines[], executors[], storages[], staging}`. |
| `ttrm/listSymbols` | `{kinds?: string[], limit?}` | `{symbols[{qname, kind, name, packageName}]}`; `limit` defaults to 500 |
| `ttrm/getSymbolDetail` | `{qname}` | `{qname, kind, name, sourceUri, referencedBy}`; `referencedBy` is always `[]` |
| `ttrm/getPackageGraph` | — | `{packages[{name}], dependencies[{from, to, citedBy[]}], cycles[[…]]}` |
| `ttrm/setProjectRoot` | — | `{projectRoot}`. Acknowledge only: the process is bound to `--repo` at start. |

A node (`nodes[]`, `object`) is `{qname, kind, label, schema, pkg}`; a db table adds `management` (default `data`)
and, when declared, `changeSemantics{mode, roles}`.

### Graph (`.ttrg`) and layout (`.ttrl`) methods

| Method | Params | Result |
|---|---|---|
| `ttrm/listGraphs` | — | `{graphs[{uri, name, schema, objectCount, missingObjectCount}]}` for every `.ttrg` under the repo (skips `.modeler`, `node_modules`, `.git`, `build`, `dist`) |
| `ttrm/getGraph` | `{uri}` | `{schema, nodes[], edges[], missingObjects[]}` |
| `ttrm/createGraph` | `{uri, name, schema, packages?, objects?, description?, tags?}` | `{ok: true, uri}`; a `uri` not ending `.ttrg` gives `{ok: false, reason: "uri-must-end-with-ttrg"}`; an existing file is `-32602 already-exists` |
| `ttrm/addObjectToGraph` | `{uri, qname, autoImport?}` | `{ok: true, objectCount}` |
| `ttrm/removeObjectFromGraph` | `{uri, qname, pruneUnusedImport?}` | `{ok, objectCount?}` |
| `ttrm/applyGraphEdit` | — | Always `{ok: false, reason: "edit-mode-not-available-in-v1"}` |
| `ttrm/getLayout` | `{uri}` | `{exists, version, canvases[], orphaned[], errors[]}` from the sibling `.ttrl` of the graph file |
| `ttrm/setLayout` | `{uri, canvases[]}` | `{ok}`; rewrites the sibling `.ttrl` |

The graph and layout writers change files on disk themselves and answer a plain acknowledgement; there is no
`WorkspaceEdit` on this wire. A canvas is `{key, skin, mode: "auto" | "manual", nodes[{qname, x, y}], collapsed[]}`.

### Member-catalog methods

These read members of published md domains through a JDBC `DataSource` (`DesignerServerDeps.memberDataSource`).
The command-line start configures none, so from the CLI they answer `-32000` with `data.kind`
`member-db-not-configured`; a host that embeds the module supplies the data source.

| Method | Params | Result |
|---|---|---|
| `ttrm/getMemberDomains` | — | `{domains[{qname, attribute, dimension, count, fingerprint}]}` |
| `ttrm/getMembers` | `{domain, prefix?, cursor?, limit?}` | `{members[], nextCursor, fingerprint}`; `limit` 1 to 10 000 (default 10 000); the fingerprint spans the whole domain |
| `ttrm/getMaterializationStatus` | `{cubelet?}` | `{statuses[{cubelet, table, status: "materialized" \| "declared-only" \| "drifted", detail?}]}` |

### Notifications (server to client)

- `ttrm/modelChanged` `{modelVersion}`: sent on every model swap (a file-watch reload, or a `ttrm/refresh` that
  produced a new version).

### Errors

`{code, message, data: {kind, …}}`:

| Code | Meaning |
|---|---|
| `-32700` | Parse error (malformed JSON) |
| `-32600` | Invalid request, including a batch |
| `-32601` | Method not found |
| `-32602` | Invalid params |
| `-32603` | Internal error |
| `-32000` | Model not loaded (or member catalog not configured) |
| `-32001` | Not found (object, world, graph file, domain); `data.kind` names the failure |
| `-32002` | Bad scope (unknown package or schema in `getModelGraph.scope`) |

## The `/lsp` route

`ws://127.0.0.1:7270/lsp` hosts the same Kotlin TTR-P language server as the stdio launcher
(`org.tatrman.ttrp.lsp.TtrpLanguageServer`); no language logic lives here. The wire is LSP JSON-RPC, one message per
WebSocket text frame, with no `Content-Length` headers (`WsJsonRpcBridge` converts to the framed streams lsp4j
expects). Each connection gets its own server session, so reconnecting works. The project root is found by walking up
from each document URI, as the stdio server does.

It serves the standard LSP features plus the custom `ttrp/*` requests: `getGraph`, `getWorld`, `getLayout`,
`setLayout`, `applyGraphEdit`, `transpile`, `run`, `explain`, `validate`, `authoringContext`.

## Embedding

`Application.designerServerModule(deps)` installs the WebSockets plugin once, then calls `installTtrmProtocol(deps)`,
`installTtrpLsp()` and `installOutRoute(outDir)`. Each installer only adds routes, so they compose on one engine
without a plugin clash (`CoexistingProtocolInstallersSpec`). `DesignerServerDeps.forRepo(repoRoot, memberDataSource)`
builds the dependencies.
