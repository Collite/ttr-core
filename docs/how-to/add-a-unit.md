# Add a unit

A unit is a module the catalog lists: a Kotlin module under `packages/kotlin/`, a TypeScript package under
`packages/`, the Python packages under `packages/python`, or the IntelliJ plugin. The roots are in
`docs/catalog/catalog.toml`.

## A Kotlin module

1. Create `packages/kotlin/<name>/` with a `build.gradle.kts`; copy the shape of a sibling of the same kind (a
   library, or an `application` with `applicationName`).
2. Add `include(":packages:kotlin:<name>")` to `settings.gradle.kts`.
3. If the module is published, add `:packages:kotlin:<name>:publish` to the `MODULES` list of its bundle in
   `.github/workflows/publish.yml`. Two root tasks run under `./gradlew check`: `grammarBundleClosure` fails when the
   `grammar` bundle misses a module that a listed module depends on at run time, and `libraryCliEdges` fails when a
   module that is not a `-cli` module depends on one (outside its allow-list).
4. Every Kotlin source file starts with `// SPDX-License-Identifier: Apache-2.0` (`bash scripts/check-spdx.sh`).

## A TypeScript package

1. Create `packages/<name>/` with a `package.json` named `@tatrman/<name>` (`"type": "module"`) and a
   `tsconfig.json` that extends `../../tsconfig.base.json`. `pnpm-workspace.yaml` already includes `packages/*`.
2. Depend on other workspace packages with `"workspace:*"`.
3. Add the directory to `[units] roots` in `docs/catalog/catalog.toml`; the TypeScript packages are listed one by one.

## Then, for every unit

1. Write `<unit>/docs/unit.toml` with one sentence:

    ```toml
    description = "What the unit does, in one sentence."
    ```

    Add `lifecycle`, `owner`, `type` or `title` only when they differ from the repo default; nothing else is accepted.
2. Regenerate the catalog and commit the result with the unit:

    ```sh
    just docs-gen
    ```

3. If the unit needs more than a paragraph of explanation, add a page `docs/reference/units/<name>.md`, list it in the
   `nav` of `mkdocs.yml`, and keep the unit's `README.md` to a short paragraph that links to that page.

## How to check it worked

`just docs-check` exits 0, `docs/catalog/units.md` lists the new unit with its dependencies, and `just test <name>`
runs its tests. The catalog rules are in [The generated catalog](../catalog/README.md).
