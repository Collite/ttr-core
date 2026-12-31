// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.rules

import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.expr.Digits
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.resolve.ColumnType

/**
 * A type inside a rule set. The integer types are one (`bigint`), `float` and `real` are one, `datetime` and
 * `timestamp` are one. Text of a [closedList] reads a missing value as `unknown`, which is a member of every closed list.
 */
data class RuleType(
    val column: ColumnType,
    val closedList: String? = null,
) {
    val isNumeric: Boolean get() = column.kind in NUMERIC
    val isTemporal: Boolean get() = column.kind == ColumnType.Kind.DATE || column.isTimestamp

    /** How a diagnostic names it. */
    override fun toString(): String =
        closedList?.let { "closed_list.$it" } ?: when (column.kind) {
            ColumnType.Kind.BIGINT -> "int"
            ColumnType.Kind.DECIMAL -> "decimal(${column.precision},${column.scale})"
            else -> column.kind.name.lowercase()
        }

    companion object {
        private val NUMERIC = setOf(ColumnType.Kind.BIGINT, ColumnType.Kind.DECIMAL, ColumnType.Kind.FLOAT)
        const val MAX_SCALE = 10

        /** Decimal places of a quotient. Two integers divide the same way: `1 / 2` is `0.500000`, never `0`. */
        const val QUOTIENT_SCALE = 6

        val TEXT = RuleType(ColumnType(ColumnType.Kind.TEXT))
        val BOOL = RuleType(ColumnType(ColumnType.Kind.BOOL))
        val INT = RuleType(ColumnType(ColumnType.Kind.BIGINT))
        val FLOAT = RuleType(ColumnType(ColumnType.Kind.FLOAT))
        val DATE = RuleType(ColumnType(ColumnType.Kind.DATE))
        val TIMESTAMP = RuleType(ColumnType(ColumnType.Kind.TIMESTAMP))

        fun decimal(scale: Int): RuleType =
            RuleType(
                ColumnType(ColumnType.Kind.DECIMAL, precision = ColumnType.MAX_DECIMAL_PRECISION, scale = scale),
            )

        /** The rule type of a declared column type; null for one a rule set does not take (`time`). */
        fun of(t: ColumnType): RuleType? =
            when {
                t.isInteger -> INT
                t.isTimestamp -> TIMESTAMP
                t.kind == ColumnType.Kind.FLOAT || t.kind == ColumnType.Kind.REAL -> FLOAT
                t.kind == ColumnType.Kind.TIME -> null
                t.kind == ColumnType.Kind.TEXT -> TEXT
                else -> RuleType(t)
            }

        /** The rule type of a row's column, an item of a closed list too; null for one that is no type of a column. */
        fun of(t: TtrpType): RuleType? {
            val list = (t as? TtrpType.Named)?.name?.takeIf { it.startsWith(RuleSetChecker.CLOSED_LIST) }
            if (list != null) {
                return RuleType(TEXT.column, closedList = list.removePrefix(RuleSetChecker.CLOSED_LIST))
            }
            return ColumnType.of(t)?.let { of(it) }
        }

        /** The type both values widen to; null when they are of different kinds. A null type is the literal `null`. */
        fun common(
            a: RuleType?,
            b: RuleType?,
        ): RuleType? =
            when {
                a == null -> b
                b == null -> a
                a == b -> a
                a.isNumeric && b.isNumeric ->
                    when {
                        a == FLOAT || b == FLOAT -> FLOAT
                        else -> decimal(Digits.most(listOf(a, b).map { it.column.scale ?: 0 }) ?: 0)
                    }
                a.isTemporal && b.isTemporal -> TIMESTAMP
                a.column.kind == b.column.kind -> RuleType(a.column.copy(length = null))
                else -> null
            }

        fun comparable(
            a: RuleType?,
            b: RuleType?,
        ): Boolean = a == null || b == null || common(a, b) != null
    }
}

/** An expression of a rule set, resolved and typed. A null [type] is the literal `null`'s. */
sealed interface RuleExpr {
    val type: RuleType?

    /** [text] is the plain form: `12.50`, `true`, `2026-01-31`, the string itself; null for `null`. */
    data class Const(
        val text: String?,
        override val type: RuleType?,
    ) : RuleExpr {
        /** Equal for two spellings of one value, such as `1` and `1.0`; null for `null`. */
        val value: Any? get() = RuleCoverage.value(this)
    }

    /** An input declared as one value. */
    data class Input(
        val name: String,
        override val type: RuleType,
    ) : RuleExpr

    data class Binding(
        val name: String,
        override val type: RuleType?,
    ) : RuleExpr

    /** `risk.route` · `risk.because` · `risk.<value>` of the rule set the binding [binding] uses. */
    data class Used(
        val binding: String,
        val output: String,
        override val type: RuleType?,
    ) : RuleExpr

    /** A column of the set a summary's condition looks at. */
    data class Member(
        val column: String,
        override val type: RuleType,
    ) : RuleExpr

    /** `+ - * /`, a comparison, `and`, `or`, `not`, `neg`. */
    data class Op(
        val op: String,
        val args: List<RuleExpr>,
        override val type: RuleType,
    ) : RuleExpr

    data class Call(
        val function: String,
        val args: List<RuleExpr>,
        override val type: RuleType?,
    ) : RuleExpr

    data class Case(
        val branches: List<Pair<RuleExpr, RuleExpr>>,
        val otherwise: RuleExpr?,
        override val type: RuleType?,
    ) : RuleExpr

    data class In(
        val value: RuleExpr,
        val items: List<RuleExpr>,
        val negated: Boolean,
    ) : RuleExpr {
        override val type = RuleType.BOOL
    }

    data class IsNull(
        val value: RuleExpr,
        val negated: Boolean,
    ) : RuleExpr {
        override val type = RuleType.BOOL
    }

    data class Summary(
        val kind: SummaryKind,
        val set: String,
        val column: String?,
        val condition: RuleExpr?,
        override val type: RuleType,
    ) : RuleExpr
}

enum class SummaryKind(
    val spelling: String,
) {
    COUNT("count"),
    SUM("sum"),
    MIN("min"),
    MAX("max"),
    THE("the"),
    EXISTS("exists"),
    EVERY("every"),
    ;

    companion object {
        fun of(name: String): SummaryKind? = entries.firstOrNull { it.spelling == name }
    }
}

data class CheckedInput(
    val name: String,
    /** The columns of a set's schema, in its order; null for an input declared as one value. */
    val columns: Map<String, RuleType>?,
    /** The type of an input declared as one value. */
    val type: RuleType?,
) {
    val isSet: Boolean get() = columns != null
}

sealed interface CheckedBinding {
    val name: String

    data class Value(
        override val name: String,
        val expr: RuleExpr,
    ) : CheckedBinding

    /** The binding uses another rule set: its inputs by name, a set as the name of this rule set's own set input. */
    data class Use(
        override val name: String,
        val ruleSet: CheckedRuleSet,
        val values: Map<String, RuleExpr>,
        val sets: Map<String, String>,
    ) : CheckedBinding
}

enum class RuleMode {
    EXCLUSIVE,
    FIRST,
    ALL,
    ;

    val spelling: String get() = name.lowercase()

    companion object {
        fun of(spelling: String): RuleMode? = entries.firstOrNull { it.spelling == spelling }
    }
}

/** A row: the condition that fires it, as one test per column that is tested at all; none = it always fires. */
data class CheckedRow(
    val tests: List<CheckedTest>,
    val outcome: CheckedOutcome,
    val location: SourceLocation,
)

sealed interface CheckedTest {
    /** A whole condition (`if`); [text] is how the author wrote it. */
    data class Condition(
        val expr: RuleExpr,
        val text: String,
    ) : CheckedTest

    /** Any of [any] holds for [column]; [name] and [text] are how the author wrote the column and the cell. */
    data class Cell(
        val column: RuleExpr,
        val any: List<CheckedCellTest>,
        val name: String,
        val text: String,
    ) : CheckedTest
}

sealed interface CheckedCellTest {
    data class Compare(
        val op: String,
        val value: RuleExpr,
    ) : CheckedCellTest

    data class Range(
        val from: RuleExpr,
        val fromIncluded: Boolean,
        val to: RuleExpr,
        val toIncluded: Boolean,
    ) : CheckedCellTest

    data object Missing : CheckedCellTest

    data class Not(
        val any: List<CheckedCellTest>,
    ) : CheckedCellTest
}

data class CheckedOutcome(
    val route: String,
    /** The reason in pieces, in order; empty when none is written. */
    val because: List<BecausePart>,
    val values: Map<String, RuleExpr>,
)

sealed interface BecausePart {
    data class Text(
        val text: String,
    ) : BecausePart

    data class Fill(
        val value: RuleExpr,
    ) : BecausePart
}

/** A rule set that every check passed. [bindings] are in an order in which each uses only earlier ones. */
data class CheckedRuleSet(
    val name: String,
    val inputs: List<CheckedInput>,
    val bindings: List<CheckedBinding>,
    val mode: RuleMode,
    val rows: List<CheckedRow>,
    val otherwise: CheckedOutcome?,
    /** Every value a row sets, with its type; a row that does not set it leaves it null. */
    val values: Map<String, RuleType>,
    /** `sha256:…` over the rule set's text, the schemas it names and the fingerprint of every rule set it uses. */
    val fingerprint: String,
    /** The names of the rule sets it uses itself. */
    val uses: Set<String>,
    val location: SourceLocation,
    /** The text it was checked from, as a tree, for whoever shows it. Null for what is no rule set of an author's. */
    val written: RulesDecl? = null,
)
