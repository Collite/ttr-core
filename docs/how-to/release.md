# Release

Releases are tag-driven. `just publish` computes the next version, creates an annotated tag and pushes it; the
workflow that matches the tag prefix builds and publishes. Published registry versions are permanent.

## Internal cuts and releases

Every tag reaches the internal lane. Only a tag that ends in `-RELEASE` also reaches the public registry, and the
marker is stripped before the version is published (`grammar/v0.22.3-RELEASE` publishes `0.22.3`). The one
exception is `ts-grammar/v*`: every such tag publishes `@tatrman/grammar` to npmjs.

| Prefix | What it publishes | Internal lane (every tag) | Public lane (`-RELEASE` only) | Workflow |
|---|---|---|---|---|
| `grammar/v*` | the Kotlin toolchain bundle: `ttr-parser`, `ttr-writer`, `ttr-semantics`, `ttr-yaml`, `ttr-profile`, `ttr-metadata`, `ttr-metadata-git`, `ttr-snapshot`, `ttr-md-resolver`, the lexicon modules, `ttr-import`, `ttr-metadata-cli`, the report modules, the published TTR-P modules, the seven emit plugins, `ttr-concept` | GitHub Packages (Maven) | Maven Central | `publish.yml` |
| `ttr-parser/v*`, `ttr-semantics/v*`, `ttr-writer/v*` | that one Kotlin artefact | GitHub Packages | Maven Central | `publish.yml` |
| `translator/v*` | `ttr-plan-proto` and `ttr-translator` | GitHub Packages | Maven Central | `publish.yml` |
| `validator/v*` | `ttr-validator-spi` | GitHub Packages | Maven Central | `publish.yml` |
| `security-gen/v*` | `ttr-security-gen` | GitHub Packages | Maven Central | `publish.yml` |
| `ts-grammar/v*` | `@tatrman/grammar` | — | npmjs, on every tag | `publish-ts.yml` |
| `lsp/v*` | `@tatrman/parser`, `@tatrman/tokens`, `@tatrman/edit`, `@tatrman/lsp` at one version | a GitHub Release with the four tarballs | npmjs | `publish-ts.yml` |
| `python/v*` | the `ttr-parser` wheel | none (the workflow skips bare tags) | PyPI (trusted publishing) | `publish-python.yml` |
| `python-plan/v*` | the `ttr-plan-proto` wheel | none | PyPI | `publish-python.yml` |
| `vscode/v*` | the TTR-M VS Code extension (`.vsix`) | a GitHub Release | the VS Code Marketplace | `release-extensions.yml` |
| `intellij/v*` | the IntelliJ plugin | a GitHub Release | the JetBrains Marketplace | `release-extensions.yml` |

The authoritative module list of each Kotlin bundle is the `MODULES` list in `.github/workflows/publish.yml`; the
`grammar` bundle pins `ttr-translator` to its latest `translator/v*` tag. The grammar-coupled prefixes must carry
the grammar's `<major.minor>` ([Change the grammar](change-the-grammar.md#release-the-new-version)).
`ttr-designer-server`, `ttr-md-agent`, `ttr-import-schema` and `ttrp-lsp` have no publish lane.

## Steps

1. Merge the change to `master` and pull, so `HEAD` equals `origin/master`. `just publish` refuses a dirty tree and
   a checkout behind its remote; on a branch other than `master` it asks before tagging.
2. Cut the tag:

    ```sh
    just publish bundle grammar                 # internal cut, patch bump
    just publish bundle grammar release         # public release, patch bump (`release minor` goes with a new `@grammar-version`)
    just publish bundle translator release minor   # public release on the translator's own line
    just publish packages/python/ttr-plan-proto release   # path form: the bare name is also a Kotlin module
    # The lsp family's four packages carry one version and the tag must equal it: bump them, merge, then
    just publish lsp set "$(node -p 'require("./packages/lsp/package.json").version')"
    just publish vscode                         # bumps packages/vscode-ext/package.json, commits, tags
    just publish vscode release                 # promotes the current version to the Marketplace
    just publish intellij release minor

    # These carry the grammar's <major.minor>, so the first cut after a new minor names its version:
    #   just publish ts-grammar set <x.y.z>      PUBLIC npmjs, with or without `release`; cannot be withdrawn
    #   just publish packages/python/ttr-parser release set <x.y.z>
    #   just publish packages/kotlin/ttr-parser set <x.y.z>
    # The last one is rare: the grammar bundle publishes ttr-parser too, so its next cut must skip that number.
    ```

    The recipe prints the latest version, the new tag, the commit and the lanes, and asks before it pushes.
    A module that publishes only inside a bundle (for example `ttr-metadata`) is refused with the bundle to use.
3. Watch the workflow: `gh run watch`, or the repository's Actions tab.

## Use a release locally before tagging

```sh
./gradlew -Pversion=0.0.1-LOCAL :packages:kotlin:ttr-parser:publishToMavenLocal
```

A consumer build that lists `mavenLocal()` then resolves `org.tatrman:ttr-parser:0.0.1-LOCAL`.

## How to check it worked

The workflow run for the tag is green. For a `-RELEASE` tag the bare version appears on the public registry
(Maven Central, npmjs, PyPI or the marketplace); for an internal cut it appears in the repository's GitHub Packages
or Releases.
