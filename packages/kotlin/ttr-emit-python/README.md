# ttr-emit-python

Automation recipe exporters for Python: `python_client` emits a typed HTTP client, CLI, stdin/stdout service and
pinned pytest project per recipe; `python_offline` is manifest-only.

Reference: [ttr-emit-python](../../../docs/reference/units/ttr-emit-python.md).

`PythonClientEmitSpec` requires the contract sentences below in this README; keep them verbatim.

Hold marks: a batch row carries an approval `group` only for an action with `approval: required` on a native `transition`/`writer`/`obligation` sink; a route-level approval (D-145's user task) marks no batch row. An entry sharing a deduplicated grouped row with a held entry is held too.

On a dry-run-only deployment the client refuses a real run; pass `--dry-run` (typed API: `dry_run=True`). A real run of a run-clock program takes `now`; a literal instant needs a debug deployment.

Dry run: `performed: []`; every held key `skipped {reason: "held"}` (held precedes dry-run); every other selected key `skipped {reason: "dry-run"}`. Nothing is applied; the client closes a dry run after its evidence is read.

Real run: an unheld key answers `performed`, or `skipped {reason: "failed"}` (its row failed in Apply) or `skipped {reason: "not-applied"}` (still staged). Perform applies ahead of close and is idempotent per key; close never resends a performed row.

A lost perform response on a real run: the client does **not** close; the run stays for inspection and perform is idempotent per key, so an operator re-drives it or the abandonment clock ends it. A client that rejects evidence or fails mid-run does **not** close a real run while nothing has been performed on it (the run stays for inspection; the Server's abandonment ends it). Once at least one perform returned a `performed` entry, the client closes the run (best effort) before re-raising, so the batch stays consistent with what was applied.

An Open that answers a foreign claim (`200` non-terminal or `202 + Location`) is polled inside the client's own window (its budget + 2 min). When the window ends the client POSTs the same Open **once** more; a `201` is a fresh claim, a `202` or a non-terminal `200` raises a distinct retryable error that carries the run id ("key held by run <id>; retry later") for the event system to redeliver. A stranded real run blocks its key until the Server abandons it.

Abandonment clock (Server behaviour, unverified here): the Server compares every run against `COALESCE(budget_batch, budget_sync, default)` and Open stores `budget_batch`, so an on-event run is abandoned after `budget_batch` + 2 min (~32 min by default). **Contract:** a run whose program `mode` is on-event abandons by **`budget_sync` + 2 min**; a batch run by `budget_batch` + 2 min.
