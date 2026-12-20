# Changelog

## 0.1.6

- A project whose `modeler.toml` has a table where a word belongs, such as `[packages.layout]`, loads again. It failed with
  "Cannot convert object to primitive value" where 0.1.5 was installed together with `smol-toml` 1.9.
- `modeler.toml` is read with `smol-toml` 1.9.1, which fixes a denial of service by a crafted file. A file that begins with
  a byte order mark is now read; before, the defaults applied. Some messages for a broken file change their words, and
  some point one or a few characters further:

  | in the file | before | now |
  |---|---|---|
  | `name =` | incomplete key-value declaration: no value specified | invalid value |
  | `name = "shop` (never closed) | newlines are not allowed in strings | control characters are not allowed in strings |
  | `strict` (no `=`) | incomplete key-value: cannot find end of key (column 1) | illegal character in key (column 7) |
  | `[project` (never closed) | incomplete key-value: cannot find end of key (column 2) | illegal character in key (column 9) |
  | `["db", "er"` (never closed) | unexpected character encountered | expected comma or end of structure |
  | `root = "C:\dev"` | unrecognized escape sequence (column 11) | unrecognised escape sequence (column 12) |

## 0.1.5 and earlier

- Avoid duplicate indexing/linting on document open when the host does not load manifests
  asynchronously (including the browser worker). The document manager already fires content changed.

- Accept `modeler.toml` text in `modeler/setProjectRoot` for browser workers;
  return the resolved manifest and keep one missing-manifest warning published while omitted.
  Malformed TOML loads defaults with a located `lsp/manifest-invalid` error.
- Add `modeler/listSchemaSubjects` for renderable er/db/md/cnc models, with object and package counts.
- Page `modeler/listSymbols` with `{ symbols, total, nextCursor? }` instead of
  an array capped at 500. Preserve `kinds` and `includeMembers`; add singular
  `kind` and exact `package` filters. Hosts must read until `nextCursor` is absent.
- Resolve `[bindings].required` (default false) for the upcoming edit synthesizer;
  report unknown binding configuration keys as manifest warnings.

- Cache symbol pages per model generation and reject stale cursors; the Designer restarts one stale read.
- Include effective packages on model graph nodes without changing saved-position qnames.
- Share project-wide lint results during full revalidation instead of recomputing them for every file.
