#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# check-docs-site-boundary.sh — CI gate: the public docs site never reaches into
# the engineering record. Companion to the `docs-site` --strict build job.
#
# The rule (RO-27): the repository's `docs/` (the engineering site, built from the
# root mkdocs.yml) is NOT product-site content. The product site is product
# documentation; `docs/` is how the repository is built and worked on. A site page
# may *distill* that material into an explanation — it may never mirror it, and it
# may never relative-link into it.
#
# Two reasons this is a gate and not a guideline:
#   1. Correctness — a relative link from `docs-site/docs/**` into `docs/**` is
#      broken the instant the site is served standalone. It resolves on someone's
#      laptop and 404s in production. `mkdocs build --strict` does not catch it,
#      because the path escapes the docs dir it knows about.
#   2. Rot — the mirror is the wiki-rot mechanism. Two homes for one concept means
#      one of them is silently wrong, and the reader cannot tell which.
#
# If a site page genuinely needs to point at the engineering record, link OUTWARD
# to a GitHub URL (https://github.com/Collite/ttr-core/blob/master/docs/...): that
# is an explicit, durable handoff off the site rather than a hidden dependency.
#
# Run locally before opening a PR:  bash scripts/check-docs-site-boundary.sh
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

site_docs='docs-site/docs'

if [ ! -d "$site_docs" ]; then
  echo "check-docs-site-boundary: no $site_docs — nothing to check"
  exit 0
fi

# Markdown links/images whose target is a relative path climbing out of the site
# tree into the repo's docs/. Matches `](...)` targets only, so prose naming the
# directory (as the landing page does, deliberately) is fine. Absolute https://
# links are untouched by design — those are the sanctioned form.
pattern='\]\([^)]*(\.\./)+docs/'

offenders=$(grep -rnE --include='*.md' "$pattern" "$site_docs" || true)

if [ -n "$offenders" ]; then
  echo "::error::a docs-site page relative-links into the engineering record."
  echo "$offenders"
  echo
  echo "The repo's docs/ is the engineering record, not site content."
  echo "These links break the moment the site is served standalone. If the page truly"
  echo "needs to point there, use an absolute GitHub URL instead:"
  echo "  https://github.com/Collite/ttr-core/blob/master/docs/<...>"
  exit 1
fi

echo "check-docs-site-boundary: clean"
