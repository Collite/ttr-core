# Build and test

The repo has three build lanes that share one grammar file, `packages/grammar/src/TTR.g4`:
TypeScript (pnpm workspace), Kotlin (Gradle) and Python (uv). `just` wraps all three.

## Prerequisites

| Tool | Version | Where it is pinned |
|---|---|---|
| Node.js | 20 or newer (CI uses 22) | `package.json` `engines`; `.github/workflows/ci.yml` |
| pnpm | 12.16.1 | `package.json` `packageManager` |
| JDK | 21 | `jvmToolchain(21)` in the Kotlin builds; CI and the images of `ttr-server` use Temurin 21 |
| Gradle | 9.8.1, through the wrapper | `gradle/wrapper/gradle-wrapper.properties` |
| uv and Python | uv 0.14.0, Python 3.13 | `.github/workflows/ci.yml`; `requires-python` in `packages/python/*/pyproject.toml` |
| just | any recent | `justfile` |
| Docker | only for the live PostgreSQL suites | see [Run the conformance suites](run-conformance.md) |

## Steps

1. Install the workspace:

    ```sh
    pnpm install
    ```

2. Only when you run the Kotlin lane without building the TS lane first: generate the grammar resources one
   Kotlin spec reads (CI's `kotlin` job does the same):

    ```sh
    pnpm --filter @tatrman/grammar prebuild
    ```

3. Build and test everything, or one lane:

    ```sh
    just build          # TS, then Kotlin, then Python
    just test           # the same order; the TS lane also runs pnpm test:family
    just lint           # ESLint, ktlint, ruff
    just typecheck      # pnpm -r typecheck
    ```

4. Build or test one module by name or path:

    ```sh
    just test ttr-metadata                    # packages/kotlin/ttr-metadata
    just test packages/parser                 # the TypeScript parser
    just test packages/python/ttr-parser      # path form: the bare name is also a Kotlin module
    ```

    The lane recipes take the same argument: `just build-ts`, `just test-kt`, `just lint-py` and so on.

5. Run the gates CI runs before a pull request:

    ```sh
    just check          # lint, test, then docs-check
    ```

## Underneath the recipes

| Lane | Everything | One module |
|---|---|---|
| TypeScript | `pnpm -r build`, `pnpm -r test`, `pnpm -r lint` | `pnpm --filter @tatrman/<name> test` |
| Kotlin | `./gradlew build`, `./gradlew test`, `./gradlew ktlintCheck` | `./gradlew :packages:kotlin:<module>:test` |
| Python | `uv sync`, `uv run --extra dev python -m pytest`, `uv run --extra dev ruff check .` in each `packages/python/*` | the same, in one package |

Cross-package LSP tests live in `tests/integration` (`pnpm --filter @tatrman/integration-tests test`).

## How to check it worked

`just check` ends without an error. On a pull request the same lanes run in CI; see
[Run the CI locally](run-the-ci.md).
