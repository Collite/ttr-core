// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.bundle

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** A piece the bundle names, with the fingerprint that piece is approved on. */
@Serializable
data class UsedPiece(
    /** `rule_set` · `context` · `llm_call` · `closed_list` · `template_list`. */
    val kind: String,
    val name: String,
    val fingerprint: String,
)

@Serializable
data class NamedFingerprint(
    val name: String,
    val fingerprint: String,
)

@Serializable
data class RecipeRuleSet(
    val name: String,
    val fingerprint: String,
    /**
     * The closed list that an input of it is an item of: by the input's name, or `<input>.<column>` where the input is a
     * set. Null (omitted) where it has none, and in a manifest of an earlier version.
     */
    val lists: Map<String, String>? = null,
    /** What it decides by, for whoever reads the bundle. Null (omitted) in a manifest of an earlier version. */
    val table: RecipeRuleTable? = null,
)

/**
 * A rule set as its author would write it, with every short form of a row written out. Cells, conditions and values are
 * texts in the language's own spelling. [RecipeRuleSet.fingerprint] covers all of it, so no other fingerprint does.
 */
@Serializable
data class RecipeRuleTable(
    val inputs: List<RecipeRuleInput>,
    /** The named values, as written; null (omitted) without any. */
    val bindings: List<RecipeRuleValue>? = null,
    /** `if`: the rows are its branches, each with its condition as the one cell. Null (omitted) for a `switch`. */
    val form: String? = null,
    /** The columns of a `switch`; none of an `if`. */
    val columns: List<String>,
    /** `exclusive` · `first` · `all`; an `if` is `first`. */
    val mode: String,
    val rows: List<RecipeRuleRow>,
    /** The `else`. Where the decision gives the number of its row, it is the one after the last of [rows]. */
    val otherwise: RecipeRuleOutcome? = null,
)

@Serializable
data class RecipeRuleInput(
    val name: String,
    /** As written; of a set, the name of its schema. */
    val type: String,
    val set: Boolean,
)

@Serializable
data class RecipeRuleValue(
    val name: String,
    val value: String,
)

@Serializable
data class RecipeRuleRow(
    /** From 1: the number that `ttr_explain` and the verdict's row have for it. */
    val row: Int,
    /** One for each column; `-` always passes. */
    val cells: List<String>,
    val route: String,
    /** The reason with its `{fills}`; null (omitted) where none is written. */
    val because: String? = null,
    /** The values that the row sets; null (omitted) without any. */
    val values: List<RecipeRuleValue>? = null,
)

@Serializable
data class RecipeRuleOutcome(
    val route: String,
    val because: String? = null,
    val values: List<RecipeRuleValue>? = null,
)

/** How the decision decides. A decision that ends with its own `switch` has no rule sets and no engine of its own. */
@Serializable
data class RecipeDecision(
    /** The rule sets lowered into the decision island: the one it names first, then those that one uses, by name. */
    val ruleSets: List<RecipeRuleSet>,
    /** `duckdb`, where a rule set decides; null (omitted) for a `switch`, which its island's engine runs. */
    val engine: String? = null,
    /** The island has the columns `ttr_refused`, `ttr_refused_names` and `ttr_explain`. */
    val explain: Boolean,
    /** Table → `exclusive` · `first` · `all`: a rule set by its name, a `switch` by the decision's. */
    val mode: Map<String, String>,
)

/** One call per row of [input]; the answers are the rows of [output]. */
@Serializable
data class RecipeLlmCall(
    val island: String,
    val llmCall: NamedFingerprint,
    /** The JSON schema the answer is asked for in. */
    val schema: JsonObject,
    @kotlinx.serialization.SerialName("in") val input: RecipeLlmInput,
    @kotlinx.serialization.SerialName("out") val output: RecipeLlmOutput,
)

@Serializable
data class RecipeLlmInput(
    /** The island whose rows it is asked for: the candidates' or a context's. */
    val island: String,
    val params: List<RecipeLlmParam>,
)

@Serializable
data class RecipeLlmParam(
    val name: String,
    val column: String,
    val type: String,
)

@Serializable
data class RecipeLlmOutput(
    /** The answer is a list: several rows for one call. */
    val rows: Boolean,
    /** The table's columns: the recipe's key, then the answer's fields. */
    val columns: List<RecipeLlmColumn>,
)

@Serializable
data class RecipeLlmColumn(
    val name: String,
    val type: String,
    /** `key` · `closed` · `templated` · `free`. Of a templated field the column holds the template's name. */
    @kotlinx.serialization.SerialName("class") val fieldClass: String,
)

/** A set handed to the recipe: a table of the context's name with these columns. */
@Serializable
data class RecipeGiven(
    val name: String,
    /** The `def schema` its rows are of. */
    val schema: String,
    val columns: List<OutputColumn>,
)

/** A shared context: the query, the entity that describes it, and what it is read per. */
@Serializable
data class RecipeSharedContext(
    val query: String,
    val entity: String,
    val per: List<RecipePer>,
    val fingerprint: String,
)

@Serializable
data class RecipePer(
    /** The entity's key attribute. */
    val key: String,
    /** The candidates' column bound to it. */
    val candidate: String,
)
