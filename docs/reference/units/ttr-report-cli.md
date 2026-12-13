# ttr-report-cli

The standalone `ttr-report` command line over [ttr-report](ttr-report.md): it creates a report pair
(`report.yaml` and `template.xlsx`) from a saved query, and renders a report to XLSX or to an HTML preview. It loads
one permissive metadata snapshot, compiles named queries through the translator to check their output columns, and
passes CSV rows to the report core. It executes no SQL.

Application name `ttr-report`, main class `org.tatrman.report.cli.MainKt`. The reports manual has the full
walk-through: [Reports](../../manual/reports.md). There is no umbrella launcher; other modules' `ttr` binaries are
separate applications.

## Build and run

```sh
just build-report-cli        # ./gradlew :packages:kotlin:ttr-report-cli:installDist
packages/kotlin/ttr-report-cli/build/install/ttr-report/bin/ttr-report --help
```

The checkout passed as `<root>` must contain `modeler.toml` and a `model/` directory; reports live under
`model/reports/<id>/`. `language.preferred` in `modeler.toml` (default `en`) sets the preferred language.

## Commands

```text
ttr-report new [root] --from <query> --id <id> --title "<en>" [--title-cs "<cs>"] [--title-lang LANG=title]…
               [--role <role>]… [--out <dir>] [--force]
ttr-report render <root> <id> --rows ANCHOR=file.csv… [--param k=v]… [--out report.xlsx | --html]
```

### `new`

| Option | Meaning |
|---|---|
| `[root]` | Checkout root; default `.` |
| `--from <query>` | Required: the saved ER or DB query's qualified name |
| `--id <id>` | Required: the new report id |
| `--title <text>` | Required: the English title |
| `--title-cs <text>` | Optional Czech title |
| `--title-lang LANG=title` | An additional title language; repeat for each |
| `--role <role>` | An explicit report role; repeat as needed; default none |
| `--out <dir>` | Output directory; default `<root>/model/reports/<id>`. Its last segment must equal `--id`. |
| `--force` | Replace an existing `report.yaml` or `template.xlsx` |

Generated numeric query outputs stay numeric Excel cells; text identifiers keep leading zeroes.

### `render`

| Option | Meaning |
|---|---|
| `<root>` | Checkout root |
| `<id>` | Report folder id under `model/reports/` |
| `--rows ANCHOR=file.csv` | Required, repeatable: an offline table per anchor; paths relative to the current directory |
| `--param k=v` | A named parameter; repeat for each value |
| `--out <file>` | Output workbook; default `<id>.xlsx` in the current directory |
| `--html` | Print the first declared table as escaped HTML on stdout; not with `--out` |
| `--door`, `--bearer` | Reserved for a future server runner; refused today |

The workbook is written to a temporary file and moved into place, so a refused render leaves an existing file intact.
Shared program results are reused across sheets; offline CSV inputs stay scoped by anchor.

### Exit codes

| Code | Meaning |
|---|---|
| 0 | Done (`--help` too) |
| 1 | A report refusal (`ttr-report: <code>: <message>`) or an I/O error |
| 64 | Usage error |

## Tests

```sh
./gradlew :packages:kotlin:ttr-report-cli:test       # unit tests
./gradlew :packages:kotlin:ttr-report-cli:distTest   # shipped-jar logging and fresh-process checks
just test-report                                      # both report suites and distTest
```

`distTest` builds `installDist` and is part of `check` and `build`; `just test` stays a unit gate. The process test
invokes Java against `<dist>/lib/*` on all platforms, with the main class and default JVM arguments from
`application {}`. Only `JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` and `JDK_JAVA_OPTIONS` are removed from the child JVM's
environment; the direct Java invocation does not read the start script's `JAVA_HOME`, `JAVA_OPTS` or
`TTR_REPORT_OPTS`.

The distribution spec has no shared test-resource root. To run it from an IDE, build `installDist` and set these VM
options:

- `-Dttr.report.dist=<installDist directory>`
- `-Dttr.report.world=<module>/src/test/resources/worlds/reports`
- `-Dttr.report.main=org.tatrman.report.cli.MainKt`
- `-Dttr.report.jvmArgs=[]` (the configured default JVM arguments as a JSON array)

## Release

Published as `org.tatrman:ttr-report-cli`, with its `dist` ZIP and tar, in the grammar release bundle.
