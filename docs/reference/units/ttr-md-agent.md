# ttr-md-agent

The agent-facing MD dot-path resolver, served over MCP (Model Context Protocol) streamable HTTP. A calling agent
splits natural language into path tokens; this service turns them into a canonical MD path, or reports ambiguity or
diagnostics. All language logic is in `ttr-md-resolver`; this module only adapts MCP to the resolver's DTOs. It has
no prompt logic and no fuzzy matching.

The server is a Ktor CIO application (main class `org.tatrman.ttr.md.agent.MainKt`, server name `ttr-md-agent`,
version `0.1.0`). It is not published as an artifact.

## Run

```sh
# model repo: one directory per model, each holding its .ttrm files (models/<name>/*.ttrm)
MD_AGENT_MODEL_ROOT=path/to/models \
MD_AGENT_DEFAULT_MODEL=md \
./gradlew :packages:kotlin:ttr-md-agent:run
# → ttr-md-agent 0.1.0 listening on http://127.0.0.1:3535/mcp
```

| Variable | Default | Meaning |
|---|---|---|
| `MD_AGENT_HOST` | `127.0.0.1` | Bind host (loopback only by default) |
| `MD_AGENT_PORT` | `3535` | Bind port |
| `MD_AGENT_MODEL_ROOT` | `models` | Model repo root; model `<name>` loads from the `.ttrm` files under `<root>/<name>/` |
| `MD_AGENT_DEFAULT_MODEL` | empty | The model behind `md_list_members`, which takes no `model` argument |

The MCP endpoint is `http://<host>:<port>/mcp`. A model name that resolves outside the model root is treated as
unknown. Files that fail to parse add no definitions.

Test: `./gradlew :packages:kotlin:ttr-md-agent:test` (`MdAgentHttpSpec` drives the tools over a real socket with
the MCP client). A client-side demo is in
[`scripts/agent-loop-demo.main.kts`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttr-md-agent/scripts/agent-loop-demo.main.kts).

## Tools

The server advertises `tools` only (`listChanged: false`). Each tool returns its result as JSON in one
`TextContent`; a bad argument returns an MCP tool error (`isError: true`) with the message as text.

### `md_resolve`

| Input | Type | Required | Meaning |
|---|---|---|---|
| `model` | string | yes | The model to resolve against |
| `tokens` | string[] | one of `tokens`, `raw` | Pre-split path components, one atom each |
| `raw` | string | one of `tokens`, `raw` | A raw dotted path (`raw` wins when both are given) |
| `mode` | `connected` \| `disconnected` | no | Member resolution mode; default `disconnected` |
| `asof` | string | no | ISO-8601 instant for calc and as-of tokens; default now |

Output: `{ status: "resolved" | "ambiguous" | "failed", path?, shape?, explanation?, alternatives?, diagnostics? }`.
`resolved` carries `path`, `shape` (the free dimensions) and `explanation`; `ambiguous` carries `alternatives` (the
candidate paths); `failed` carries `diagnostics[{code, detail, token?}]` with the stable `TTRP-MD-0NN` code.

### `md_explain`

| Input | Type | Required | Meaning |
|---|---|---|---|
| `model` | string | yes | The model |
| `raw` | string | one of `raw`, `path` | A raw dotted path |
| `path` | object | one of `raw`, `path` | A canonical path object, as `md_resolve` returns it |

Output: `{ explanation, shape }`. Explain resolves disconnected; an ambiguous or failed path is a tool error.

### `md_list_members`

| Input | Type | Required | Meaning |
|---|---|---|---|
| `domain` | string | yes | The domain; a qualified name is reduced to its last segment |
| `prefix` | string | no | Only members starting with this prefix |
| `limit` | integer | no | Default 100, clamped to 1 to 10 000 |

Output: `{ members, truncated }`, where `truncated` says more members exist beyond `limit`.

### Path text and DTOs

`raw` is split on `.` respecting quotes (`"…"`), brace sets (`{…}`) and ranges (`a..b`), with the same `PathText`
splitter the resolver uses; no other language processing happens here. `path`, `explanation` and `alternatives` are
the resolver's `@Serializable` types (`CanonicalPath`, `ExplainStep`) as they are, so their field names are a public
contract.

## Member sourcing

`mode: connected` resolves bare members against a live member snapshot; `disconnected` leaves bare members illegal
(`TTRP-MD-007`) and qualified pairs deferred. The tools take a member-snapshot seam (`MemberProvider`), but the
command-line start wires none (`MemberProvider.NONE`). So, from `Main`:

- `md_resolve` with `mode: connected` is a tool error ("no member catalog is available"), never a silent fall back
  to disconnected;
- `md_list_members` returns `{ members: [], truncated: false }`.

## Worked example (`md_resolve`)

Against a `sales` model, resolving `sales.name.Kaufland.net` (a `name`-qualified member, so it resolves
disconnected):

```json
// → md_resolve { "model": "md", "raw": "sales.name.Kaufland.net" }
{
  "status": "resolved",
  "path": {
    "cubelet": "sales",
    "coordinates": [ { "dimension": "Customer", "attribute": "Customer.name",
                       "selector": { "type": "Pinned", "member": { "text": "Kaufland", "deferred": true } } } ],
    "measure": "net",
    "agg": "SUM"
  },
  "shape": ["Time.day"],
  "explanation": [ { "token": "Kaufland", "slot": "customer.name", "via": "token" }, "…" ]
}
```

An unqualified measure that lives on two cubelets is ambiguous:

```json
// → md_resolve { "model": "md", "mode": "connected", "raw": "Kaufland.net" }   (net on both sales and plan)
{ "status": "ambiguous", "alternatives": [ { "cubelet": "plan", "…": "…" }, { "cubelet": "sales", "…": "…" } ] }
```

The second example needs a connected member catalog, which only an embedding host provides.
