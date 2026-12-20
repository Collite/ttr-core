# ttr-concept

The conceptual-model (`cn`) layer of TTR: it validates, lowers, explains and renders statements, assertions and
phase definitions over a TTR-M model, deterministically and without an LLM. It also builds the `ttr cn` command line.

`ErModelHandle` resolves an explicit `er2db` table mapping using its declared DB namespace and table name. For
example, `db.hartland.business` selects that table even when `db.dbo.business` also exists. A missing explicit
target leaves the entity unmapped. A short explicit target such as `business` means `db.dbo.business` and requires
a declaration there. Implicit same-name mappings use the default namespace, which also exposes legacy aliases
for uniquely named tables in other namespaces. A bare join that reads a table through both its declared name
and its default alias still needs an `ON` condition.

Reference: [ttr-concept](../../../docs/reference/units/ttr-concept.md).
