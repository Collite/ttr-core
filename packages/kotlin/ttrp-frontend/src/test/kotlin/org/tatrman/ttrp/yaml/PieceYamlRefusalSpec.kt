// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.parser.TtrpParser

/** What YAML can bring that a piece may not hold, and what a text may not bring past its own place. */
class PieceYamlRefusalSpec :
    StringSpec({
        fun found(yaml: String) =
            TtrpParser
                .parseString(yaml, "piece.ttrp.yaml")
                .diagnostics
                .filter { it.severity == Severity.ERROR }
                .map { "${it.location.line}:${it.location.column} ${it.message}" }

        fun refused(
            name: String,
            yaml: String,
            vararg expected: String,
        ) = name { withClue(yaml) { found(yaml) shouldBe expected.toList() } }

        /** A rule set whose condition, reason or route is the text under test, at line 3. */
        fun rule(
            condition: String = "a = 1",
            then: String = "go",
            more: String = "",
        ) = "rules r:\n  if:\n    - if: $condition\n      then: $then\n$more  else: {then: stop}\n"

        "the piece the others change is read" { found(rule()) shouldBe emptyList() }

        // ---- the document ----------------------------------------------------------------

        refused("an empty file", "", "1:0 Expected one canonical document")
        refused("a file of comments", "# nothing\n", "1:0 Expected one canonical document")
        refused("a list at the top", "- a\n", "1:0 Expected a canonical document mapping")
        refused("two documents", rule() + "---\n" + rule(), "6:0 a second document; a YAML file holds one")
        refused("an anchor", rule(condition = "&x a = 1"), "3:10 Anchors and aliases are not supported")
        refused(
            "an alias",
            rule(condition = "&x a = 1", more = "    - {if: *x, then: go}\n"),
            "3:10 Anchors and aliases are not supported",
        )
        refused(
            "a merge key",
            "<<: {a: 1}\n" + rule(),
            "1:0 Mapping keys must be strings; merge keys are not supported",
        )
        refused(
            "a tag that makes a text of a number",
            rule(condition = "!!str 5"),
            "3:10 a tag has no place in a piece; write the value alone",
        )
        refused("a tag on a map", "!!map\n" + rule(), "1:0 a tag has no place in a piece; write the value alone")
        refused(
            "a tag on a key",
            rule(more = "      !!str because: x\n"),
            "5:6 a tag has no place in a piece; write the value alone",
        )
        refused("a tag of the reader's own", rule(condition = "!mine a"), "3:10 Unsupported YAML tag !mine")
        refused("a key written twice", rule(more = "      then: other\n"), "5:6 Duplicate mapping key then")
        refused(
            "a number as a key",
            "1: x\n" + rule(),
            "1:0 Mapping keys must be strings; merge keys are not supported",
        )
        refused("a null as a key", "~: x\n" + rule(), "1:0 Mapping keys must be strings; merge keys are not supported")
        refused(
            "a tab for indentation",
            "rules r:\n\tif: []\n",
            "2:0 found character '\\t(TAB)' that cannot start any token. (Do not use \\t(TAB) for indentation)",
        )

        // ---- what YAML reads as no text --------------------------------------------------

        fun read(
            written: String,
            asWhat: String,
        ) = refused(
            "`$written` as a condition",
            rule(condition = written),
            "3:10 YAML reads `$written` as $asWhat; write what you mean in quotes",
        )
        read("~", "nothing")
        read("True", "`true`")
        read("0x1F", "`31`")
        read("0o17", "`15`")
        read("1e3", "`1E+3`")
        read("+5", "`5`")
        refused("no value", rule(condition = ""), "3:9 `if` has no value")
        "a null as a route" { found(rule(then = "null")).single() shouldStartWith "4:12 mismatched input 'null'" }
        refused("a list for a text", rule(condition = "[a, b]"), "3:10 `if` is one text")
        refused(
            "a number as a reason",
            rule(more = "      because: 12\n"),
            "5:15 `because` is a text; write it in quotes",
        )
        refused(
            "a flag as a reason",
            rule(more = "      because: true\n"),
            "5:15 `because` is a text; write it in quotes",
        )

        "words older YAML reads as flags are names" {
            for (word in listOf("yes", "no", "on", "off", "y", "n")) {
                found(rule(condition = "$word = 1", then = word)) shouldBe emptyList()
            }
        }

        // ---- a text TTR cannot write -----------------------------------------------------

        refused(
            "a double quote in a reason",
            rule(more = "      because: he said \"no\"\n"),
            "5:15 `because` is one line without a double quote, as in TTR",
        )
        refused(
            "two lines in a reason",
            rule(more = "      because: |\n        a\n        b\n"),
            "5:15 `because` is one line without a double quote, as in TTR",
        )

        // ---- a text that reaches past its place ------------------------------------------

        refused(
            "a condition that closes the rule set",
            rule(condition = "'a = 1 then go else stop } rules s() { if true'"),
            "3:17 `then` is not part of this text, which ends before it",
        )
        refused(
            "a route with a reason in it",
            rule(then = "go because \"x\""),
            "4:15 `because` is not part of this text, which ends before it",
        )
        refused(
            "an import that brings a second one",
            "import: [a.* import b]\n" + rule(),
            "1:13 `import` is not part of this text, which ends before it",
        )
        refused(
            "a comment that is not closed",
            rule(condition = "a = 1 /* more"),
            "3:16 `/` is not part of this text, which ends before it",
        )
        refused(
            "a name with a call's brackets",
            "workflow w:\n  steps:\n    - name: a\n      call b(x): {}\n",
            "4:12 `(` is not part of this text, which ends before it",
        )

        // ---- keys ------------------------------------------------------------------------

        refused(
            "a key the block does not have",
            rule(more = "      reason: x\n"),
            "5:6 `reason` is no key of an `if`, which has `if`, `then`, `because`, `set`",
        )
        refused(
            "two decisions",
            rule() + "  switch: [a]\n  cases: []\n",
            "2:2 `if` does not go with the other keys here",
        )
        refused("no `else`", "rules r:\n  if:\n    - {if: a, then: b}\n", "1:0 a rule set has no `else`")
        refused("two pieces", rule() + "workflow w: {steps: []}\n", "6:0 a second piece; a YAML file holds one")
        refused(
            "no piece",
            "import: [a]\n",
            "1:0 the file holds no piece: `rules <name>`, `recipe` or `workflow <name>`",
        )
        refused("an empty list", "import: []\n" + rule(), "1:8 `import` is empty; leave it out")
        refused("a map for a list", "import: {a: b}\n" + rule(), "1:8 `import` is a list; write each item after a `-`")
        refused("a list for a map", "rules r: [a]\n", "1:9 `rules r` is a map of names and values")
        refused(
            "a second call in a step",
            "workflow w:\n  steps:\n    - {name: a, call b: {}, call c: {}}\n",
            "3:28 a second call; each step makes one",
        )
        refused(
            "a `let` with a name beside it",
            "workflow w:\n  steps:\n    - {name: a, let b: 1}\n",
            "3:7 `name` does not go with the other keys here",
        )
        refused("a call without a name", "workflow w:\n  steps:\n    - call b: {}\n", "3:6 a step has no `name`")
        refused(
            "a role that says nothing of how it runs",
            "recipe:\n  context c: {ports: [out a]}\n",
            "2:2 `context c` says how it runs by one of `target`, `builtin`, `foreign`, `call`, `query`, " +
                "`given schema`, `llm <name>`, `turn`",
        )
        refused(
            "three double quotes in a tagged text",
            "recipe:\n  context c:\n    target: erp\n    sql: |\n      a\"\"\"b\n",
            "4:9 `sql` holds no `\"\"\"` and does not end in a double quote, as in TTR",
        )
    })
