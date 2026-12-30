# migrate

`@tatrman/migrate` is the model migration CLI (private package, bin `modeler-migrate`). Each command rewrites a
model project from an older layout or syntax to the current one. Canonical YAML migrations go through the Kotlin
canonical YAML codec; the TypeScript side does not parse YAML.

## Run it

From the repo root, after building the package and its dependencies:

```sh
pnpm --filter '@tatrman/migrate...' build
pnpm --filter @tatrman/migrate cli -- <command> [options]
```

`cli` runs `src/cli.ts` with `tsx`; the built bin is `dist/cli.js`.

## Commands

All commands are defined in
[`packages/migrate/src/cli.ts`](https://github.com/Collite/ttr-core/blob/master/packages/migrate/src/cli.ts).

| Command | Arguments and options | What it does |
|---|---|---|
| `migrate-yaml` | `<files...>`, `--from <major.minor>`, `--to <major.minor>`, `--bridge <executable>` (default `$TTR_YAML_BRIDGE`), `--dry-run` | Normalizes canonical YAML through the Kotlin bridge. Only registered version pairs are accepted (below). |
| `migrate-to-packages` | `<project-root>`, `--dry-run`, `--commit-ttrl-removal`, `--wildcard-threshold <N>` (default 3), `--verbose` | Moves a project without packages to packages, imports and one `.ttrg` file per graph. Files in a folder such as `model/er/` stay as they are, for `model.er` cannot be declared (`ttr/package-schema-word`); the report lists such folders. |
| `resolve-packages` | `<project-root>`, `--out <file>` (default `<project-root>/.modeler/resolved-packages.json`), `--check`, `--verbose` | Writes the deterministic `resolved-packages.json` artifact (packages, entities, areas); `--check` exits non-zero on drift. |
| `phase0` | `<project-root>`, `--dry-run` | Moves a project from the pre-3.0 file layout: `*.ttr` → `*.ttrm`, schema map → binding, inline `mapping:` → `binding:`, `.ttrd` domain blocks → `def area` in `.ttrm`. |
| `migrate-qnames` | `<project-root>`, `--dry-run`, `--verbose` | Rewrites legacy canonical keys to the uniform `package.model.schema?.kind.name` shape in graph objects and `.ttrg` layout keys. |
| `migrate-lexicon` | `<project-root>`, `--dry-run` | Rewrites legacy `search {}` vocabulary (aliases, patterns, examples) into inline `lexicon {}`. Locale-keyed keywords and entity top-level aliases stay for manual migration; deprecation warnings point at them. |
| `migrate-to-ttrl-sidecar` | `<project-root>`, `--dry-run`, `--verbose` | Moves `.ttrg` files off their in-file `layout` property onto a paired `.ttrl` sidecar. Idempotent. |

## Canonical YAML

`migrate-yaml` sends each input file to the bridge, the `ttr-yaml-migrate` launcher of the Kotlin module
`packages/kotlin/ttr-yaml` (`YamlMigrationCli`). The bridge recognizes the required `ttr:` marker and refuses
unmarked YAML, profile declarations, unsupported marker versions and unregistered version pairs.

Registered pairs (`YamlMigration.kt`):

| From → to | Effect |
|---|---|
| `0.23` → `0.23` (current → current) | Normalizes spelling and layout; idempotent. |
| `0.21` → `0.23`, `0.22` → `0.23` | Rewrites only the `ttr:` marker (neither 0.22 nor 0.23 changed a shape an older document carries), then normalizes as 0.23. |

Versions are grammar `major.minor` strings; a bundle patch such as `0.21.0` is not a syntax version. A future
grammar change must register and test its own transform.

Build the bridge (Java 21) and run a migration:

```sh
./gradlew :packages:kotlin:ttr-yaml:installDist
pnpm --filter '@tatrman/migrate...' build
export TTR_YAML_BRIDGE="$PWD/packages/kotlin/ttr-yaml/build/install/ttr-yaml-migrate/bin/ttr-yaml-migrate"
pnpm --filter @tatrman/migrate cli -- migrate-yaml path/to/model.yaml --from 0.23 --to 0.23 --dry-run
pnpm --filter @tatrman/migrate cli -- migrate-yaml path/to/model.yaml --from 0.23 --to 0.23
```

Bridge protocol: one UTF-8 JSON request on stdin, one JSON result (`source`, `changed`) on stdout; errors go to
stderr with a location and exit status 2. A request is limited to 64 MiB, and the codec's YAML limit of
6,000,000 code points applies. The launcher path is executed directly, also when it contains spaces.

Write behaviour:

- All input files are validated before any change is staged; `--dry-run` validates and prints diffs only.
- Writes use a temporary file in the same directory and an atomic replace per file, keeping permissions;
  unchanged files are not touched. Symlinked and hard-linked inputs are refused.
- Each file is checked again right before its own replace, but an edit that lands while that file is being
  replaced can still be lost. A batch is not a transaction: an I/O failure during the replace phase is reported
  and may leave earlier files migrated; running again is safe. Temporary files are removed on failure.
- A file whose typed parse reports errors (for example a repeated property) is refused; fix it first.

## Tests

```sh
pnpm --filter @tatrman/migrate test
node --test scripts/yaml-migration.integration.test.mjs
```

The second command runs the built CLI with the packaged JVM bridge. The conformance workflow
([`conformance.yml`](https://github.com/Collite/ttr-core/blob/master/.github/workflows/conformance.yml)) builds
both and runs it.
