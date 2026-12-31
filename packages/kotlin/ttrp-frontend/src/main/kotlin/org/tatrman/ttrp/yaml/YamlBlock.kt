// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

/**
 * The blocks of a piece in YAML and the keys each may have. [words] are keys as they stand; [named] are the words a
 * name follows (`context lines:`). `pieces-yaml.schema.json` holds the same keys, and a test compares the two.
 */
internal enum class YamlBlock(
    val title: String,
    val words: List<String>,
    val named: List<String> = emptyList(),
) {
    FILE(
        "a piece's file",
        listOf("package", "uses world", "import", "recipe"),
        listOf("def schema", "param", "rules", "workflow"),
    ),
    PARAM("a `param`", listOf("type", "default")),

    RULES("a rule set", listOf("inputs", "values", "switch", "mode", "cases", "if", "else")),
    CASE("a `case`", listOf("case", "then", "because", "set", "cases", "else")),
    BRANCH("an `if`", listOf("if", "then", "because", "set")),
    OUTCOME("an `else`", listOf("then", "because", "set")),

    RECIPE(
        "a recipe",
        listOf(
            "key",
            "as of",
            "parameters",
            "document",
            "protocol",
            "write_may_follow_typing",
            "recipe",
            "actions",
        ),
        listOf("candidates", "context", "decision"),
    ),
    ROLE(
        "`candidates` and `context`",
        listOf(
            "ports",
            "target",
            "builtin",
            "config",
            "foreign",
            "call",
            "query",
            "per",
            "given schema",
            "turn",
            "ask",
            "answer",
            "grain",
            "schema",
            "on failure of",
            "absorbs",
            "retries",
            "window",
            "statements",
            "from",
        ) + TAGS,
        listOf("llm"),
    ),
    WINDOW("a `window`", listOf("by", "over")),
    DECISION(
        "a `decision`",
        listOf("ports", "statements", "switch", "mode", "routes", "else") + TAGS,
        listOf("rules"),
    ),
    ROUTE("a route", listOf("route", "when", "because", "detail")),
    ELSE_ROUTE("the `else` of a decision", listOf("route", "because", "detail")),

    WORKFLOW("a workflow", listOf("request", "result", "llm", "steps")),
    STEP(
        "a step",
        listOf(
            "name",
            "settings",
            "if",
            "steps",
            "else",
            "switch",
            "cases",
            "for each",
            "in",
            "while",
            "return",
            "fail",
        ),
        listOf("call", "decide", "do", "let"),
    ),
    STEP_CASE("a `case` of a step", listOf("case", "steps")),
    ;

    /** As a finding lists them. */
    val spelled: String
        get() = (words.map { "`$it`" } + named.map { "`$it <name>`" }).joinToString(", ")
}

/** What a tagged text can be tagged with. */
internal val TAGS = listOf("sql", "pandas", "ttrb", "ttrb-cs", "python")
