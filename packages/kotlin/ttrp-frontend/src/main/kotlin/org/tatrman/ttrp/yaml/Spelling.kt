// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.ConfigEntry
import org.tatrman.ttrp.ast.ControlBlock
import org.tatrman.ttrp.ast.ControlDep
import org.tatrman.ttrp.ast.ControlKind
import org.tatrman.ttrp.ast.CubeletLhs
import org.tatrman.ttrp.ast.CubeletOp
import org.tatrman.ttrp.ast.CubeletStmt
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.Grain
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.RelationArg
import org.tatrman.ttrp.ast.RuleCell
import org.tatrman.ttrp.ast.SchemaColumn
import org.tatrman.ttrp.ast.SchemaLiteralArg
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.WindowOver
import org.tatrman.ttrp.ast.Wiring
import org.tatrman.ttrp.ast.WiringArg
import org.tatrman.ttrp.ast.WiringValue
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ConceptForm
import org.tatrman.ttrp.expr.DurationLiteral
import org.tatrman.ttrp.expr.DurationParam
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.MdPath
import org.tatrman.ttrp.expr.MdPathAtom
import org.tatrman.ttrp.expr.MdPathComponent
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType

/** A tree that has no canonical text, with what to say of it. */
class NotPrintable(
    message: String,
) : RuntimeException(message)

/**
 * The one-line parts of a piece in TTR's own spelling: expressions, cells, statements. A `.ttrp` and a YAML piece
 * print them alike. Unlike [org.tatrman.ttrp.expr.ExprText], whose text goes into manifests and fingerprints and may
 * not change, this one writes a parenthesis only where the grammar needs it, and reads back as the same tree.
 */
internal object Spelling {
    private enum class Level { OR, AND, NOT, PREDICATE, ADD, MULTIPLY, UNARY, PRIMARY }

    private val INFIX =
        mapOf(
            "op.or" to ("or" to Level.OR),
            "op.and" to ("and" to Level.AND),
            "op.eq" to ("=" to Level.PREDICATE),
            "op.neq" to ("<>" to Level.PREDICATE),
            "op.lt" to ("<" to Level.PREDICATE),
            "op.lte" to ("<=" to Level.PREDICATE),
            "op.gt" to (">" to Level.PREDICATE),
            "op.gte" to (">=" to Level.PREDICATE),
            "op.add" to ("+" to Level.ADD),
            "op.sub" to ("-" to Level.ADD),
            "op.mul" to ("*" to Level.MULTIPLY),
            "op.div" to ("/" to Level.MULTIPLY),
        )

    private fun infix(e: FunctionCall) = INFIX[e.function.value].takeIf { e.args.size == 2 }

    private fun level(e: Expression): Level =
        when (e) {
            is FunctionCall ->
                infix(e)?.second ?: when (e.function.value) {
                    "op.not" -> Level.NOT
                    "op.neg" -> Level.UNARY
                    else -> Level.PRIMARY
                }
            is InList, is IsNull -> Level.PREDICATE
            // A negative number is a sign and a number to the grammar.
            is Literal ->
                if ((e.value as? LiteralValue.Num)?.raw?.startsWith("-") ==
                    true
                ) {
                    Level.UNARY
                } else {
                    Level.PRIMARY
                }
            else -> Level.PRIMARY
        }

    fun expression(e: Expression): String =
        when (e) {
            is ColumnRef -> listOfNotNull(e.port, e.column).joinToString(".")
            is Literal -> literal(e.value)
            is ParamRef -> ":${e.name}"
            is DurationLiteral -> "${e.unit.spelling}(${e.amount})"
            is DurationParam -> "${e.unit.spelling}(:${e.param})"
            is FunctionCall -> call(e)
            is AggregateCall ->
                "${e.function.name}(${if (e.distinct) "distinct " else ""}${list(e.args)})"
            is Cast -> "cast(${expression(e.expr)} as ${type(e.target)})"
            is CaseWhen ->
                "case " + e.branches.joinToString(" ") { (w, t) -> "when ${expression(w)} then ${expression(t)}" } +
                    (e.elseExpr?.let { " else ${expression(it)}" } ?: "") + " end"
            is InList -> "${operand(e.expr, Level.ADD)} ${if (e.negated) "not in" else "in"} (${list(e.items)})"
            is IsNull -> "${operand(e.expr, Level.ADD)} is ${if (e.negated) "not " else ""}null"
            is MdPath -> path(e)
            is ConceptForm -> throw NotPrintable("a form of a concept's definition has no place in a piece")
        }

    private fun list(all: List<Expression>) = all.joinToString(", ") { expression(it) }

    private fun operand(
        e: Expression,
        least: Level,
    ): String = expression(e).let { if (level(e) < least) "($it)" else it }

    private fun call(e: FunctionCall): String {
        infix(e)?.let { (spelling, level) ->
            // The levels that repeat read from the left; a comparison takes two sums and no more.
            val left = if (level == Level.PREDICATE) Level.ADD else level
            return "${operand(e.args[0], left)} $spelling ${operand(e.args[1], Level.entries[level.ordinal + 1])}"
        }
        return when (e.function.value) {
            "op.not" -> "not ${operand(e.args[0], Level.NOT)}"
            "op.neg" -> "-${operand(e.args[0], Level.UNARY)}"
            else -> {
                val args =
                    e.args.mapIndexed { i, a -> (e.argNames.getOrNull(i)?.let { "$it: " } ?: "") + expression(a) }
                "${functionName(e)}(${args.joinToString(", ")})"
            }
        }
    }

    /** The catalogue's own functions carry a prefix (`fn.`); a name the catalogue does not know stands as written. */
    private fun functionName(e: FunctionCall): String = e.function.value.removePrefix("fn.")

    private fun type(t: TtrpType): String =
        if (t is TtrpType.Decimal && t.precision != null) {
            "decimal(${listOfNotNull(t.precision, t.scale).joinToString(",")})"
        } else {
            t.canonical
        }

    private fun literal(v: LiteralValue): String =
        when (v) {
            is LiteralValue.Str -> text(v.value)
            is LiteralValue.Num -> v.raw
            is LiteralValue.Bool -> v.value.toString()
            LiteralValue.Null -> "null"
        }

    /** TTR has no escapes: a text with a double quote stands between single ones. */
    fun text(value: String): String =
        when {
            value.any { it == '\n' || it == '\r' } -> throw NotPrintable(
                "a text with a line break has no spelling in TTR",
            )
            '"' !in value -> "\"$value\""
            '\'' !in value -> "'$value'"
            else -> throw NotPrintable("a text with both kinds of quotes has no spelling in TTR")
        }

    private fun path(p: MdPath): String =
        p.components.joinToString(".") { c ->
            when (c) {
                is MdPathComponent.Name -> c.text
                is MdPathComponent.IntLit -> c.text
                is MdPathComponent.StrLit -> "\"${c.text}\""
                is MdPathComponent.MemberSet -> "{${c.atoms.joinToString(", ") { atom(it) }}}"
                is MdPathComponent.Range -> "${atom(c.lo)}..${atom(c.hi)}"
                is MdPathComponent.Star -> "*"
            }
        }

    private fun atom(a: MdPathAtom): String =
        when (a) {
            is MdPathAtom.Name -> a.text
            is MdPathAtom.IntLit -> a.text
            is MdPathAtom.StrLit -> "\"${a.text}\""
        }

    // ---- cells ---------------------------------------------------------------------------

    fun cell(c: RuleCell): String = if (c.tests.isEmpty()) "-" else c.tests.joinToString(", ") { test(it) }

    private fun test(t: CellTest): String =
        when (t) {
            is CellTest.Compare -> (if (t.op == "=") "" else t.op + " ") + expression(t.value)
            is CellTest.Missing -> "null"
            is CellTest.Not -> "not(${t.tests.joinToString(", ") { test(it) }})"
            is CellTest.Range ->
                (if (t.fromIncluded) "[" else "(") + expression(t.from) + ".." + expression(t.to) +
                    (if (t.toIncluded) "]" else ")")
        }

    // ---- statements of a container -------------------------------------------------------

    fun reference(r: DottedRef): String = r.parts.joinToString(".")

    fun port(p: PortDecl): String = "${p.kind.name.lowercase()} ${p.name}"

    fun column(c: SchemaColumn): String = "${c.name}: ${c.type}"

    fun grain(g: Grain): String = if (g == Grain.SET) "set" else "per candidate"

    fun over(o: WindowOver): String =
        when (o) {
            is WindowOver.Calendar -> o.unit
            is WindowOver.Rows -> "rows: ${o.count}"
            is WindowOver.Gap -> "gap: ${duration(o.duration)}"
        }

    private fun duration(d: DurationLiteral) = "${d.amount} ${d.unit.spelling}"

    fun statement(s: Statement): String =
        when (s) {
            is Assignment -> "${s.target} = ${chain(s.chain)}"
            is ChainStmt -> chain(s.chain)
            is ControlDep -> control(s)
            is ControlBlock -> "control { ${s.deps.joinToString(" ") { control(it) }} }"
            is CubeletStmt -> cubelet(s)
            else -> throw NotPrintable("a statement here is a chain, an assignment or an order of two islands")
        }

    private fun control(c: ControlDep): String =
        when (c.kind) {
            ControlKind.FS -> "${c.subject} after ${c.reference}"
            ControlKind.SS -> "${c.subject} with ${c.reference}"
            ControlKind.FF -> "${c.subject} finishes with ${c.reference}"
        }

    private fun cubelet(s: CubeletStmt): String {
        val to =
            when (val l = s.lhs) {
                is CubeletLhs.Path -> path(l.path)
                is CubeletLhs.Name -> l.name
            }
        val op =
            when (s.op) {
                CubeletOp.ASSIGN -> "="
                CubeletOp.MATERIALIZE -> ":="
                CubeletOp.MERGE -> "+="
                CubeletOp.DELETE -> "-="
            }
        val with = s.withClause?.let { w -> " with { ${w.entries.joinToString(", ") { "${it.key}: ${it.value}" }} }" }
        return "$to $op ${expression(s.rhs)}${with.orEmpty()}"
    }

    private fun chain(c: Chain): String = c.elements.joinToString(" -> ") { element(it) }

    private fun element(e: ChainElem): String =
        when (e) {
            is DottedRef -> reference(e)
            is OpCall -> {
                // `calc { … }` and `load(…)`: the brackets are left out only where the block stands for them.
                val args =
                    if (e.args.isEmpty() &&
                        e.config != null
                    ) {
                        ""
                    } else {
                        "(${e.args.joinToString(", ") { arg(it) }})"
                    }
                e.name + args + (e.config?.let { " ${config(it)}" } ?: "")
            }
        }

    private fun arg(a: Arg): String =
        (a.name?.let { "$it: " } ?: "") +
            when (val v = a.value) {
                is RelationArg -> "relation ${v.qname.text}"
                is SchemaLiteralArg -> "{ ${v.columns.joinToString(", ") { column(it) }} }"
                is ExprArg -> expression(v.expr)
            }

    fun config(c: ConfigBlock): String =
        if (c.entries.isEmpty()) "{ }" else c.entries.joinToString(", ", "{ ", " }") { entry(it) }

    private fun entry(e: ConfigEntry): String =
        when (e) {
            is GroupByEntry -> "group by ${e.keys.joinToString(", ")}"
            is AssignEntry -> "${e.name} = ${expression(e.value)}"
        }

    // ---- the wiring of an action ---------------------------------------------------------

    fun wiring(w: Wiring): String =
        w.routes.joinToString(", ") { "${it.decision}.${it.route}" } + " -> ${w.action}" +
            (if (w.args.isEmpty()) "" else " ${wiringArgs(w.args)}") +
            (w.whenCondition?.let { " when: ${expression(it)}" } ?: "")

    private fun wiringArgs(args: List<WiringArg>): String =
        if (args.isEmpty()) "{ }" else args.joinToString(", ", "{ ", " }") { "${it.name}: ${wiringValue(it.value)}" }

    private fun wiringValue(v: WiringValue): String =
        when (v) {
            is WiringValue.Expr -> wiringExpression(v.expression)
            is WiringValue.Values -> v.items.joinToString(", ") { wiringExpression(it) }
            is WiringValue.Call -> "${v.action} ${wiringArgs(v.args)}"
        }

    private fun wiringExpression(e: Expression) = if (e is DurationLiteral) duration(e) else expression(e)
}
