# ttr-report

The open report core: the `report.yaml` v1 reader, model validation, deterministic XLSX fill and an HTML-table
preview. Package `org.tatrman.report`. It holds no query runtime.

- `ProgramRunner` is the host seam that turns a program and its parameters into a `Table`; `RowsProgramRunner` binds
  offline CSV files by anchor.
- `RenderService` binds parameters, resolves scalars, projects and caps tables, and calls the same fill.
- `Caller` carries host-provided identity (`userId`, `roles`, `bearer`) without adding an authentication policy.

The report format, the Kotlin API and the CLI are described in the [reports manual](../../manual/reports.md). The
JSON Schema of `report.yaml` is
[`packages/package-sdk/schemas/report.schema.json`](https://github.com/Collite/ttr-core/blob/master/packages/package-sdk/schemas/report.schema.json).
The command line is [ttr-report-cli](ttr-report-cli.md).

## Build and test

```sh
./gradlew :packages:kotlin:ttr-report:test
just test-report   # both report modules, plus the CLI distribution checks
```

Published as `org.tatrman:ttr-report` in the grammar release bundle.
