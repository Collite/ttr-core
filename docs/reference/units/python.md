# python

`packages/python` holds the two Python packages of the repo. Both are pure-Python wheels (`py3-none-any`) for
CPython 3.13 or newer, released to public PyPI.

| Wheel | Folder | What it is |
|---|---|---|
| `ttr-parser` | `packages/python/ttr-parser` | Parser, walker and reference resolver for TTR-M |
| `ttr-plan-proto` | `packages/python/ttr-plan-proto` | Generated protobuf message classes for the plan pipeline wire formats |

## ttr-parser

A Python parser for TTR-M `.ttrm` files. It parses into a typed, frozen AST with a source location on every node
and resolves references through the same six-step chain as the TypeScript and Kotlin implementations. The ANTLR
parser is generated from [`TTR.g4`](grammar.md) at build time and bundled into the wheel, so installing and
running it needs no JVM.

```sh
pip install ttr-parser
```

The wheel's `major.minor` version equals the TTR-M grammar version (the `@grammar-version` marker in
`packages/grammar/src/TTR.g4`); the publish workflow refuses a tag that does not match.

```python
from ttr_parser import parse_file, load_project
from ttr_parser.semantics import ResolutionContext

result = parse_file("hartland/model/er/sales.ttrm")
for definition in result.definitions:
    print(definition.kind, definition.name)

# Parses every *.ttrm under the root and loads the stock CNC vocabulary into one symbol table.
project = load_project("hartland")

result = project.resolve("customer", ResolutionContext(schema_code="er", namespace="entity"))
print(result)  # Resolved(symbol=..., via_step=...) or Unresolved(...)

for diagnostic in project.diagnostics():
    print(diagnostic.code, diagnostic.message)
```

| Module | Content |
|---|---|
| `ttr_parser` | `parse_string`, `parse_file`, `parse_directory` (walks `*.ttrm` files, skips `.modeler`, `node_modules`, `.git`), the AST model, `DiagnosticCode`, and `Project`, `load_project` |
| `ttr_parser.semantics` | `SymbolTable`, `Resolver` and `ResolutionContext`, the portable `Validator` subset, `StockLoader`, `PackageGraph`, `Project` and `load_project(root, *, with_stock=True)` |

The resolution steps are `lexical`, `same-package`, `named-import`, `wildcard-import`, `auto-import` and
`fully-qualified` (`semantics/resolver.py`).

The AST and the resolution output match the TypeScript implementation byte for byte; `just conformance` and the
[`conformance.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/conformance.yml) workflow
compare the Python dumps (`tests/conformance/dump.py`, `dump_sem.py`) with the TypeScript ones.

### Build and test

Building needs Java: the build hook (`hatch_build.py`) runs `scripts/generate-python-parser.sh`, which downloads
the reference ANTLR 4.13.2 jar to `~/.cache/antlr/` and generates the parser into `src/ttr_parser/_generated/`
(gitignored); the hook also copies the stock vocabulary from `packages/semantics`. A standalone sdist is
therefore not buildable; only the wheel is published.

```sh
just build-py packages/python/ttr-parser   # uv sync
just test-py packages/python/ttr-parser    # pytest
just lint-py packages/python/ttr-parser    # ruff
```

Use the path form: a bare `ttr-parser` is ambiguous with the Kotlin module of the same name.

## ttr-plan-proto

Generated Python message classes for the wire formats `plan.v1`, `transdsl.v1`, `dfdsl.v1`, the conceptual
model frames (`concept.v1`, `statement.v1`, `assertion.v1`) and the translator enums (`translate.v1`:
`Language`, `SqlDialect`). Import them at their canonical module paths:

```python
from org.tatrman.plan.v1 import plan_pb2
```

The source of truth is the `.proto` files of the Kotlin module
[`packages/kotlin/ttr-plan-proto`](https://github.com/Collite/ttr-core/tree/master/packages/kotlin/ttr-plan-proto/src/main/proto);
this wheel and the Maven jar `org.tatrman:ttr-plan-proto` are the per-language artifacts. The protos hold
messages only, no gRPC services. Field numbers and types are append-only within `v1`.

### Build and test

The build hook runs the `protoc` bundled with `grpcio-tools` (pinned in `pyproject.toml` to keep the generated
code on the protobuf 6.33 line) over the sibling `.proto` files; no JVM is needed. The generated `src/org/**`
tree is gitignored and rebuilt on every build.

```sh
cd packages/python/ttr-plan-proto
uv build --wheel
uv run --with protobuf --with pytest pytest tests/
```

## Release

[`publish-python.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/publish-python.yml)
publishes through PyPI trusted publishing (no token):

| Tag | Wheel |
|---|---|
| `python/v<x.y.z>-RELEASE` | `ttr-parser` |
| `python-plan/v<x.y.z>-RELEASE` | `ttr-plan-proto` |

Bare tags without `-RELEASE` push the tag but publish nothing; the marker is stripped from the published
version. Recipes: `just publish packages/python/ttr-parser release …` and
`just publish packages/python/ttr-plan-proto release …`. By convention `ttr-plan-proto` is versioned with the
Maven `translator/v*` bundle (`ttr-plan-proto` and `ttr-translator`); nothing enforces it.
