# ttr-emit-python

Automation recipe exporters for Python. The module registers two `TtrEmitPlugin` targets through
`META-INF/services/org.tatrman.ttrp.emit.spi.TtrEmitPlugin`:

| Target | Plugin | Emits |
|---|---|---|
| `python_client` | `PythonClientEmitPlugin` | A typed HTTP client, a CLI, a stdin/stdout service, a pinned Python/pytest project and one generated test per route |
| `python_offline` | `PythonOfflineEmitPlugin` | Manifest only; `emit` throws `UnsupportedOperationException` |

The Server executes the recipe; the generated package contains no SQL and no compiler code. The executor-type
manifests are in
[`src/main/resources/manifests/`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-emit-python/src/main/resources/manifests).
The automation language is in the manual, [chapter 19](../../manual/en/19-automation.md).

## Build and test

```sh
./gradlew :packages:kotlin:ttr-emit-python:test
```

- `PythonClientEmitSpec` runs the generated pytest suite with `uv run --python 3.13.9 --group dev pytest`, so `uv`
  must be on `PATH`.
- The synthetic package golden is
  [`src/test/resources/goldens/synthetic_client.txt`](https://github.com/Collite/ttr-core/blob/master/packages/kotlin/ttr-emit-python/src/test/resources/goldens/synthetic_client.txt);
  `UPDATE_AU_EXPORT_GOLDENS=1` rewrites it.
- The same spec checks that the generated README, the module README and the manual's chapter 19 contain the contract
  sentences on holds, answers, cleanup and stranded keys. Edit them together.
- The replay fixtures (`src/test/resources/python/server-perform.json`) are extracted from a Server component test at
  a pinned commit, never from its implementation. Regenerate them with
  `python3 scripts/au/regenerate-perform-fixtures.py <path to a Collite/ttr-server checkout>`; the script fails closed
  if the source changed. The fixtures are not a live HTTP recording.

## The generated package

```text
python-client.json
conformance.json
README.md
worker/
  pyproject.toml          # requires-python ==3.13.*, dev group pytest==8.3.5, no runtime dependencies
  .python-version         # 3.13.9
  <module>/{__init__,client,runtime,service,main}.py, config.json, py.typed
  tests/test_routes.py
```

Configuration (environment, read by `runtime.py`): `TTR_SERVER` (the Server origin) and `TTR_BEARER` (an
authorized bearer token).

### CLI

From `worker/`:

```sh
uv run python -m <module>.main --key 4711 --as-of now --dry-run
```

| Flag | Meaning |
|---|---|
| `--key <json>` | A JSON scalar, key array or composite key object |
| `--batch [<json>]` | An optional JSON keys array; with no argument it selects all |
| `--as-of <instant>` | Required: `now` or an ISO instant with offset |
| `--dry-run` | Preview without applying writes; omit it for a real run |

The chosen port must match the exported program. A real run of a run-clock program takes `now`; a literal instant
needs a debug deployment. On a dry-run-only deployment the client refuses a real run.

### Typed API and service

- The typed API defaults to `dry_run=True`; pass `dry_run=False` for a real run.
- `Run.parts.<name>()`, `Run.routes.<route>()`, `Run.actions.<action>.perform(keys)`, `outcome(items)` and
  `Run.close()` use paths from `RunApiMeta`. Perform keys are objects even for one column. Outcomes after seal refuse
  with HTTP 409.
- `execute` reads batch evidence before perform, compares answers as a multiset per preview entry, and returns
  `perform_effects`, including failed and not-applied reasons.
- An Open policy mismatch refuses at once: the client reads `dryRun` from the Open's 201 body, or GETs the status
  before any parts or evaluate.
- `service.py` reads `{"requests": [...]}` on stdin and writes `{"results": [...]}` in order, with errors per request.
  A stranded key carries `retryable: true`, `runId` and `retryAfter`. Polling honours `Retry-After` and allows one
  final status read.

Re-export after any change to the recipe text or values, the program, the deployment or the world fingerprint. Run
only trusted generated packages.

## The perform seam

`POST /automation/runs/{id}/actions/{a}/perform` with `{ keys: [ { keyColumn: value, … } ], group? }`: keys are
always objects, one call per action. The answer is `200 { performed: [{ key, batchRows }], skipped: [{ key, reason }] }`;
`performed[].key` and `skipped[].key` are the same objects as sent.

- **Holds are decided per preview entry.** The request sends each key once; the answer carries one `(key, reason)`
  per preview entry of that action (one key can have two entries: non-exclusive routes times wirings). An entry is
  `held` if any of its own `batchRows` carries an approval `group` (`GET …/batch` rows, and `batchRows` on the status
  preview action, carry it). An entry that shares a deduplicated grouped row with a held entry is held too. The
  export's `held_actions` list is a cross-check only.
- **Hold marks.** A batch row carries an approval `group` only for an action with `approval: required` on a native
  `transition`, `writer` or `obligation` sink. A route-level approval (a user task) marks no batch row.
- **Dry run.** `performed: []`; every held key is `skipped {reason: "held"}` (held comes before dry-run); every other
  selected key `skipped {reason: "dry-run"}`. Nothing is applied; the client closes a dry run after it has read the
  evidence.
- **Real run.** An unheld key answers `performed`, or `skipped {reason: "failed"}` (its row failed in Apply) or
  `skipped {reason: "not-applied"}` (still staged). These are legal results for the caller, reported with their
  reason, not client errors; the run continues and closes normally. Perform applies ahead of close and is idempotent
  per key; close never resends a performed row.
- **Lost perform response.** The client does not close; the run stays for inspection. Perform is idempotent per key,
  so an operator re-drives it or the abandonment clock ends it.
- **Failure mid-run.** A client that rejects evidence or fails does not close a real run while nothing has been
  performed on it. Once at least one perform returned a `performed` entry, the client closes the run (best effort)
  before re-raising, so the batch stays consistent with what was applied.
- **Foreign claims.** An Open that answers a foreign claim (`200` non-terminal or `202` with `Location`) is polled
  inside the client's own window (its budget plus 2 minutes). When the window ends the client POSTs the same Open
  once more: a `201` is a fresh claim; a `202` or a non-terminal `200` raises a distinct retryable error that carries
  the run id ("key held by run <id>; retry later") for the event system to redeliver. A stranded real run blocks its
  key until the Server abandons it.
- **Abandonment clock.** The contract: a run whose program `mode` is on-event is abandoned at `budget_sync` plus
  2 minutes, a batch run at `budget_batch` plus 2 minutes. The client's `retryAfter` uses the mode's budget plus
  2 minutes: 180 seconds for a default on-event run, 1920 seconds for a default batch run. A Server that compares
  every run against `COALESCE(budget_batch, budget_sync, default)` abandons an on-event run only after
  `budget_batch` plus 2 minutes, about 32 minutes by default (unverified: Server code, not in this repo).
