# Run the conformance suites

Two suites keep the toolchain honest:

- **Three-runtime parity.** The TypeScript, Kotlin and Python parsers are generated from one grammar
  (`packages/grammar/src/TTR.g4`). They parse the shared fixtures in `tests/conformance/fixtures/` and must produce
  the same AST and semantics dumps. CI: `conformance.yml`.
- **The live PostgreSQL suites.** TTR-P bundles, the row-write SQL of the translator and the conceptual-model goldens
  run against a real PostgreSQL. CI: `conformance-ttrp.yml`.

## Three-runtime parity

1. Build the TypeScript workspace: `pnpm install && pnpm -r build`.
2. Run the whole comparison:

    ```sh
    just conformance
    ```

    It dumps the fixtures with the TS harness (`pnpm --filter @tatrman/conformance dump-all`), runs the Kotlin
    `*ConformanceSpec` suites of `ttr-parser` and `ttr-semantics`, diffs TS against Kotlin, dumps with the Python
    parser and diffs TS against Python.

3. After adding or changing a fixture, refresh the committed TS dumps and the YAML twins, then review and commit them:

    ```sh
    pnpm --filter @tatrman/conformance dump-all          # tests/conformance/out-ts/, out-ts-sem/
    ./gradlew :packages:kotlin:ttr-yaml:generateTwins     # the .yaml twin beside every positive fixture
    ./gradlew :packages:kotlin:ttr-yaml:test
    ```

    CI never generates expected bytes; it only reads what is committed. The fixture rules (projects, negative
    directories, YAML cases, dialect trees) are in
    [`tests/conformance/README.md`](https://github.com/Collite/ttr-core/blob/master/tests/conformance/README.md).

**Check it worked:** `just conformance` exits 0 and `git status` shows only the dumps and twins you meant to change.

## The live PostgreSQL suites

1. Start PostgreSQL 16 with the database and password the suites expect:

    ```sh
    docker run -d --name ttrp-pg -e POSTGRES_PASSWORD=ttrp -e POSTGRES_DB=ttrp -p 5432:5432 postgres:16
    ```

2. Seed it, and install the Python packages the Polars path needs:

    ```sh
    psql "postgresql://postgres:ttrp@localhost:5432/ttrp" \
      -f packages/kotlin/ttrp-conform/src/test/resources/seed/hero_seed.sql
    pip install "polars>=2.0.0" "adbc-driver-postgresql>=1.13.0" pyarrow
    ```

3. Run the suites with the live switches on:

    ```sh
    export TTRP_CONFORM_PG=1 TTRP_CONFORM_POLARS=1
    export TTR_CONN_ERP_PG=postgresql://postgres:ttrp@localhost:5432/ttrp
    ./gradlew :packages:kotlin:ttrp-conform:test :packages:kotlin:ttrp-cli:test
    ./gradlew :packages:kotlin:ttr-translator:test --tests 'org.tatrman.translator.codec.sql.RowWriteUnparserSpec'
    ./gradlew :packages:kotlin:ttr-translator:test --tests 'org.tatrman.translator.codec.sql.DecimalsBesideWholeNumbersSpec'
    CN_LIVE_REQUIRED=1 ./gradlew :packages:kotlin:ttr-concept:test --tests 'org.tatrman.concept.ConceptLiveSpec'
    ```

    Without the switches the live cases skip; `CN_LIVE_REQUIRED=1` makes the conceptual-model suite fail instead of
    skipping when the database is not reachable.

**Check it worked:** the JUnit reports under `packages/kotlin/<module>/build/test-results/test/` show the live cases
as passed, not skipped.
