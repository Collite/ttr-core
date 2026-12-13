# @tatrman/parser

The TypeScript parser for TTR-M, generated from `TTR.g4` with `antlr-ng`. It returns a typed AST with source
locations and comment trivia; the `@tatrman/parser/layout` subpath reads and writes graph layouts without the
ANTLR runtime.

API and build: [parser](https://github.com/Collite/ttr-core/blob/master/docs/reference/units/parser.md).
