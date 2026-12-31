// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

import org.tatrman.ttr.metadata.model.AutomationParameter
import org.tatrman.ttr.metadata.model.AutomationProgram
import org.tatrman.ttr.semantics.ParameterType
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.CaseWhen
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Digits
import org.tatrman.ttrp.expr.DurationLiteral
import org.tatrman.ttrp.expr.DurationParam
import org.tatrman.ttrp.expr.DurationUnit
import org.tatrman.ttrp.expr.ExprText
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.InList
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.expr.catalog.BuiltinCatalog
import org.tatrman.ttrp.expr.catalog.ReturnTypeRule
import org.tatrman.ttrp.graph.build.GraphBuilder
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Container
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortDirection
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.RecipeGraph
import org.tatrman.ttrp.graph.model.Select
import org.tatrman.ttrp.graph.model.Sort
import org.tatrman.ttrp.graph.model.TimeSugar
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.ImportScope
import org.tatrman.ttrp.resolve.TtrpChecker

/** A recipe expression's type: a scalar (null = not known here), or a duration in a unit (D-108). */
sealed interface RecipeType {
    data class Scalar(
        val type: TtrpType?,
    ) : RecipeType

    data class Duration(
        val unit: DurationUnit,
    ) : RecipeType

    companion object {
        val UNKNOWN = Scalar(null)

        /** How a row carries a duration-valued column (a row's types are [TtrpType]s). */
        fun asColumnType(t: RecipeType): TtrpType? =
            when (t) {
                is Scalar -> t.type
                is Duration -> TtrpType.Named(DURATION_PREFIX + t.unit.spelling)
            }

        fun ofColumnType(t: TtrpType?): RecipeType {
            val name = (t as? TtrpType.Named)?.name ?: return Scalar(t)
            if (!name.startsWith(DURATION_PREFIX)) return Scalar(t)
            return DurationUnit.of(name.removePrefix(DURATION_PREFIX))?.let { Duration(it) } ?: Scalar(t)
        }

        private const val DURATION_PREFIX = "duration:"
    }
}

/**
 * Time in a recipe (AU-core-P1 · S1.3; D-17, D-29, D-33, D-82, D-108). Every expression of every island, route and
 * `when:` is typed against its node's input row. The same typer types the rows' computed columns ([scalarType], for
 * [RecipeRows]), so a computed date, number or duration keeps its type downstream.
 *
 * - **`:name`.** `:as_of` is the run's instant (`timestamp`), never a parameter. A `:name` is a declared parameter
 *   (typed by its `def parameter`) or a value the program binds (an event's or the port's column); anything else is
 *   REC-020 ([RecipeChecker]).
 * - **Durations and date arithmetic** (`days(30)`, `days(:p)`, a wiring's `2 working_days`):
 *   - `date ± days|weeks|months` → date; `timestamp ± duration` → timestamp; `date − date` → int;
 *   - durations add only in one unit;
 *   - a duration compares only with a number (a count of its unit);
 *   - working days need the calendar: only `working_days(between:, and:)` and a wiring's `due:` take them;
 *   - an integer next to a date reads as days, with a warning to write `days(n)`; a fraction there is an error;
 *   - `days(:p)` takes a `days`, `working_days` or `int` parameter.
 * - **Time functions.** `working_days(between: a, and: b)` and `age(since: t)` are integers over dates.
 * - **The sugar ops** (D-33, lowered at P2) keep their input's row:
 *   - `latest(by: d, per: k…)`: `by:` a date, `per:` columns of the row;
 *   - `within(attr, last: <duration>)` / `within(attr, from: <date>, to: <date>)`.
 * - **Dates.** A date is a `date` / `timestamp`, or an int **sk** the model leads to a calendar (an entity with
 *   `semantics { role: event_date }`) — through an `on:` pair of a relation, or an FK from the attribute's bound
 *   column to the calendar's table (D-82). Any other int is not a date.
 * - **REC-050** (a warning): an `aggregate` that sums or averages a snapshot measure (`aggregation: last`) across
 *   its snapshot date without a `latest` before it.
 *
 * Type errors are TTRP-TYP-001 (no implicit coercion across kinds); the int-as-days reading is its warning.
 */
class RecipeTime(
    private val report: TtrpChecker.Report,
    private val build: GraphBuilder.BuildResult,
    private val rg: RecipeGraph,
    private val imports: List<ImportScope>,
    /** The programs that run this recipe (found across the model). */
    private val programs: List<AutomationProgram>,
) {
    private val diags = mutableListOf<TtrpDiagnostic>()

    /**
     * AU-core-P2: the `within` nodes whose column is an int sk the model leads to the calendar (D-82) — the sugar
     * lowering joins the calendar for them, and filters the column itself for a date.
     */
    val calendarSkWithins = mutableSetOf<String>()

    /** TTR-B snapshot sentences: only a unique temporal key attribute may supply an omitted by:. */
    val implicitLatestDates = linkedMapOf<String, String>()

    /**
     * S2.4e (⚑R352-A): per `latest` with a bare `by:`, the join where the date it reads entered the chain — the
     * [JoinEntry] rule picks it here, and the sugar lowering hands it to the emitter. Absent: no join brought it.
     */
    val latestDateEntries = linkedMapOf<String, String>()

    /**
     * AU-core-P2 (review-119 M1): every `+`/`-` with a date operand, by location — `dates` for a date − date, `days`
     * for a date ± an integer number of days. The door does no date arithmetic: the sugar lowering turns the ones it
     * can into calendar counts or derived bindings and refuses the rest.
     */
    val dateArithmetic = mutableMapOf<org.tatrman.ttrp.ast.SourceLocation, String>()

    /**
     * The type of the number that a `round`, a cast or an `avg` takes, by the place of that call. Engines round a half
     * and cut off in ways of their own, so the lowering writes the type on the value and the SQL is made by it. A number
     * whose type is not known is not here and is left to the engine.
     */
    val roundedTypes = mutableMapOf<org.tatrman.ttrp.ast.SourceLocation, TtrpType>()

    /** Null while typing a row's columns: nothing is reported then. */
    private var sink: MutableList<TtrpDiagnostic>? = diags
    private val model = report.modelIndex
    private val graph = build.graph
    private lateinit var rows: RecipeRows

    /** `:name` → its type: `as_of` and the recipe's parameters (D-142 took the event port's columns). */
    private val bindings: Map<String, RecipeType> by lazy {
        val out = LinkedHashMap<String, RecipeType>()
        out[RecipeChecker.AS_OF] = RecipeType.Scalar(TtrpType.Timestamp)
        for (p in rg.recipe.parameters) parameter(p.text)?.let { out[p.text] = parameterType(it) }
        out
    }

    /** The type a computed column carries in a row — silent (the checking pass reports). */
    fun scalarType(
        e: Expression,
        row: Row?,
    ): TtrpType? {
        val saved = sink
        sink = null
        try {
            return RecipeType.asColumnType(type(e, row, null))
        } finally {
            sink = saved
        }
    }

    /** The unit [e] types as when it is a duration (a literal, `days(:p)`, a duration parameter, a `case`) — silent. */
    fun durationUnit(
        e: Expression,
        row: Row?,
    ): DurationUnit? {
        val saved = sink
        sink = null
        try {
            return (type(e, row, null) as? RecipeType.Duration)?.unit
        } finally {
            sink = saved
        }
    }

    fun check(rows: RecipeRows): List<TtrpDiagnostic> {
        this.rows = rows
        val ids = (rg.roles.values + listOfNotNull(rg.decision)).flatMap { graph.containers[it]?.memberIds.orEmpty() }
        for (id in ids) {
            val node = graph.nodes[id] ?: continue
            val row = rows.input(node.id)
            val origin = rows.inputOrigin(node.id)
            undecided(node)
            when (node) {
                is TimeSugar -> sugar(node, row, origin)
                is Aggregate -> {
                    namedTwice(node)
                    node.aggregations.forEach { type(it.value, row, origin) }
                    node.having?.let { type(it, row, origin) }
                    semiAdditive(node)
                }
                is Join -> {
                    node.on?.let { on -> type(on, rows.condition(node), rows.conditionOrigin(node)) }
                }
                is Select, is Project, is Calc -> {
                    selectedTwice(node)
                    RecipeChecker.nodeExpressions(node).forEach { type(it, row, origin) }
                }
                else -> RecipeChecker.nodeExpressions(node).forEach { type(it, row, origin) }
            }
        }
        rg.switch?.let { sw ->
            val routeRow = rows.input(sw)
            val origin = rows.inputOrigin(sw)
        }
        return diags.toList()
    }

    /**
     * Refuses two grouped columns of one name, and an aggregate that is called like a grouped column or another
     * aggregate: a row holds a name once.
     */
    private fun namedTwice(node: Aggregate) {
        for (key in twice(node.groupBy.takeIf { !inSql(node) }.orEmpty())) {
            err(TtrpDiagnosticId.EXP_006, "two grouped columns are both called `$key`", node.location)
        }
        val taken = node.groupBy.toMutableSet()
        for (made in node.aggregations) {
            if (taken.add(made.name)) continue
            val other = if (made.name in node.groupBy) "a grouped column" else "another aggregate"
            err(TtrpDiagnosticId.EXP_006, "an aggregate and $other are both called `${made.name}`", made.value.location)
        }
    }

    /**
     * Refuses two columns of one name in a `select` or a `calc`: what follows could read only one of them. Where the
     * text is SQL its own check says so, and names the column.
     */
    private fun selectedTwice(node: Node) {
        if (inSql(node)) return
        val names =
            when (node) {
                is Select -> node.columns.map { node.renames[it] ?: it }
                is Project -> node.columns.indices.mapNotNull { node.aliasOf(it) }
                is Calc -> node.assignments.map { it.name }
                else -> emptyList()
            }
        val what = if (node is Calc) "values of one `calc`" else "selected columns"
        for (name in twice(names)) {
            err(TtrpDiagnosticId.EXP_006, "two $what are both called `$name`", node.location)
        }
    }

    private fun inSql(node: Node): Boolean = graph.containerOf(node.id)?.fragment?.tag == "sql"

    private fun twice(names: List<String>): Set<String> =
        names
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys - "*"

    /**
     * Refuses a name that fits columns of two joined tables, where it makes a difference which one is read, and a name
     * whose table has no such column, where another one has.
     */
    private fun undecided(node: Node) {
        for (ref in namedColumns(node).distinct()) {
            val why = rows.undecided(ref, node) ?: continue
            val tables = why.tables.joinToString(" and ") { "`$it`" }
            val name = if (why.written == null) "`${ref.column}`" else "`${why.written}.${ref.column}`"
            if (why.missing) {
                err(
                    TtrpDiagnosticId.EXP_005,
                    "$name: ${why.written?.let { "`$it`" } ?: "its table"} has no such column, " +
                        if (tables.isEmpty()) "only the other side of the join has it" else "but $tables has one",
                    ref.location,
                )
            } else {
                val what = if (why.written == null) "is a column of two joined tables" else "fits two joined columns"
                val whose =
                    when {
                        tables.isEmpty() -> ""
                        why.written == null -> ", $tables"
                        else -> ", of $tables"
                    }
                err(TtrpDiagnosticId.EXP_003, "$name $what$whose", ref.location)
            }
        }
    }

    /**
     * The columns that [node] reads from its input. The bare date of a `latest` has a rule of its own ([JoinEntry]). A
     * join by a relation is read in the model's names: its own condition has those of the database.
     */
    private fun namedColumns(node: Node): List<ColumnRef> =
        when (node) {
            is Select ->
                node.columns.mapIndexed { i, c -> node.sources[i] ?: ColumnRef(null, c, node.location) }
            is Sort -> node.keys.mapIndexed { i, c -> node.sources[i] ?: ColumnRef(null, c, node.location) }
            is Aggregate -> {
                val made = node.groupBy + node.aggregations.map { it.name }
                node.groupBy.map { node.source(it) } +
                    columnsOf(node.aggregations.map { it.value }) +
                    columnsOf(listOfNotNull(node.having)).filter { it.port != null || it.column !in made }
            }
            is TimeSugar ->
                if (node.kind == "latest") {
                    node.refsOf("per") + node.refsOf("by").filter { it.port != null }
                } else {
                    columnsOf(node.args.map { it.second })
                }
            is Join -> columnsOf(listOfNotNull(graph.logicalJoins[node.id] ?: node.on))
            else -> columnsOf(RecipeChecker.nodeExpressions(node))
        }

    private fun columnsOf(expressions: List<Expression>): List<ColumnRef> =
        expressions.flatMap { RecipeChecker.walk(it) }.filterIsInstance<ColumnRef>()

    // ---- expressions ------------------------------------------------------------------------------------

    /** Types [e] against [row] (with its columns' provenance [origin], when known); reports what does not type. */
    fun type(
        e: Expression,
        row: Row?,
        origin: Map<String, String>?,
    ): RecipeType =
        when (e) {
            is ColumnRef -> RecipeType.ofColumnType(row?.columnOf(e))
            is Literal -> RecipeType.Scalar(literalType(e.value))
            is ParamRef -> bindings[e.name] ?: RecipeType.UNKNOWN
            is DurationLiteral -> RecipeType.Duration(e.unit)
            is DurationParam -> durationParam(e)
            is FunctionCall -> call(e, row, origin)
            is AggregateCall -> aggregateCall(e, row, origin)
            is Cast -> {
                takes(e, e.expr, type(e.expr, row, origin))
                RecipeType.Scalar(e.target)
            }
            is CaseWhen -> {
                e.branches.forEach { (c, _) -> type(c, row, origin) }
                val values = e.branches.map { it.second } + listOfNotNull(e.elseExpr)
                oneOf(values, values.map { type(it, row, origin) })
            }
            is InList -> {
                type(e.expr, row, origin)
                e.items.forEach { type(it, row, origin) }
                RecipeType.Scalar(TtrpType.Bool)
            }
            is IsNull -> {
                type(e.expr, row, origin)
                RecipeType.Scalar(TtrpType.Bool)
            }
            else -> RecipeType.UNKNOWN
        }

    private fun aggregateCall(
        e: AggregateCall,
        row: Row?,
        origin: Map<String, String>?,
    ): RecipeType {
        val args = e.args.map { type(it, row, origin) }
        val arg = (args.firstOrNull() as? RecipeType.Scalar)?.type
        if (e.function.name == "avg") takes(e, e.args.firstOrNull(), args.firstOrNull())
        return RecipeType.Scalar(
            when (e.function.name) {
                "count" -> TtrpType.Integer
                "min", "max" -> arg
                // It has the digits of its column, and more before the point than the column says.
                "sum" -> arg?.takeIf { isNumber(it) }?.let { if (digitsOf(it) == 0) it else commonNumber(listOf(it)) }
                "avg" -> arg?.takeIf { isNumber(it) }?.let { if (isFloat(it)) TtrpType.Number else TtrpType.Decimal() }
                else -> null
            },
        )
    }

    private fun call(
        e: FunctionCall,
        row: Row?,
        origin: Map<String, String>?,
    ): RecipeType {
        val args = e.args.map { type(it, row, origin) }
        return when (e.function) {
            CatalogId.ADD, CatalogId.SUB -> arithmetic(e, args)
            CatalogId.MUL, CatalogId.DIV, CatalogId.NEG ->
                if (args.any { it is RecipeType.Duration }) {
                    err(
                        TtrpDiagnosticId.TYP_001,
                        "a duration is no factor — compute the number first (`days(2 * n)`)",
                        e.location,
                    )
                    RecipeType.UNKNOWN
                } else {
                    if (e.function == CatalogId.DIV) wholeDivision(e, args)
                    numeric(args) { digits ->
                        when (e.function) {
                            CatalogId.MUL -> Digits.together(digits)
                            CatalogId.NEG -> digits.single()
                            else -> null
                        }
                    }
                }
            CatalogId.EQ, CatalogId.NEQ, CatalogId.LT, CatalogId.LTE, CatalogId.GT, CatalogId.GTE -> {
                // A duration compares with a count in its unit (`days_open > :inbound_close`, 17 §4.2) — never with a
                // date, a text or a truth value.
                if (args.any { it is RecipeType.Duration } &&
                    args.any { (it as? RecipeType.Scalar)?.type?.let { t -> !isNumber(t) } == true }
                ) {
                    err(
                        TtrpDiagnosticId.TYP_001,
                        "a duration compares with a number of its unit — add it to a date instead",
                        e.location,
                    )
                }
                RecipeType.Scalar(TtrpType.Bool)
            }
            CatalogId.AND, CatalogId.OR, CatalogId.NOT -> RecipeType.Scalar(TtrpType.Bool)
            else ->
                when (e.function.name) {
                    "working_days" -> temporalFunction(e, args, listOf("between", "and"), origin)
                    "age" -> temporalFunction(e, args, listOf("since"), origin)
                    // `minutes(2 * period_minutes)` — a duration whose amount is computed (the walker folds a
                    // literal or a `:param` amount; anything else stays this call).
                    in DURATION_UNITS -> {
                        val amount = (args.singleOrNull() as? RecipeType.Scalar)?.type
                        if (args.size != 1 || (amount != null && !isNumber(amount))) {
                            err(TtrpDiagnosticId.TYP_001, "`${e.function.name}(…)` takes one number", e.location)
                        }
                        RecipeType.Duration(DurationUnit.of(e.function.name)!!)
                    }
                    "round", "ceil" -> {
                        if (args.any { it is RecipeType.Duration }) {
                            err(TtrpDiagnosticId.TYP_001, "`${e.function.name}` takes no duration", e.location)
                        }
                        if (e.function.name == "round") {
                            takes(e, e.args.firstOrNull(), args.firstOrNull())
                            writtenDigits(e, args)
                        }
                        rounded(e, args.firstOrNull() ?: RecipeType.UNKNOWN)
                    }
                    "coalesce", "greatest", "least" -> oneOf(e.args, args)
                    // The second argument of `nullif` is only compared, so it says nothing of the value.
                    "abs", "nullif" -> args.firstOrNull() ?: RecipeType.UNKNOWN
                    else -> {
                        args.firstOrNull { it is RecipeType.Duration }?.let {
                            err(TtrpDiagnosticId.TYP_001, "`${e.function.name}` takes no duration", e.location)
                        }
                        RecipeType.Scalar(catalogued(e))
                    }
                }
        }
    }

    /**
     * Refuses two whole numbers divided: 7 / 2 is 3 on PostgreSQL and SQL Server and 3.5 on DuckDB, and a recipe may
     * run on either. A side whose type is not known says nothing, and a quotient that is divided again is said once.
     */
    private fun wholeDivision(
        e: FunctionCall,
        args: List<RecipeType>,
    ) {
        val types = args.map { (it as? RecipeType.Scalar)?.type ?: return }
        if (wholeNumber(types) == null || e.args.any { (it as? FunctionCall)?.function == CatalogId.DIV }) return
        // A `between` has its left side twice.
        if (sink.orEmpty().any { it.id == TtrpDiagnosticId.EXP_008 && it.location == e.location }) return
        // The alias of a SQL text is kept as a side of a join, so the names stand alone here.
        val division =
            NodeExpressions.rewrite(e) { x ->
                (x as? ColumnRef)?.let { ColumnRef(null, it.column, it.location) }
            }
        val whole = types.joinToString(" and ") { ColumnType.spelled(it) }
        err(
            TtrpDiagnosticId.EXP_008,
            "`${ExprText.render(division)}` divides two whole numbers, $whole: " +
                "7 / 2 is 3 on one engine and 3.5 on another",
            e.location,
        )
    }

    /** Notes the [type] of [value], the number that the call [e] rounds, casts or averages. */
    private fun takes(
        e: Expression,
        value: Expression?,
        type: RecipeType?,
    ) {
        val known = (type as? RecipeType.Scalar)?.type?.takeIf { isNumber(it) } ?: return
        // A rounded float has its digits on every engine, whatever type the recipe calls it.
        val inner = (value as? FunctionCall)?.takeIf { it.function.name == "round" && isFloat(known) }
        roundedTypes[e.location] = inner?.let { places(it) }?.let { decimal(it) } ?: known
    }

    /**
     * Refuses digits that are computed where an engine may hold the number as a float: it is made a decimal of so many
     * digits then, and a type has them in the text.
     */
    private fun writtenDigits(
        e: FunctionCall,
        args: List<RecipeType>,
    ) {
        val value = (args.firstOrNull() as? RecipeType.Scalar)?.type?.takeIf { isNumber(it) } ?: return
        if (digitsOf(value) != null || places(e) != null) return
        // A `between` has its left side twice.
        if (sink.orEmpty().any { it.id == TtrpDiagnosticId.EXP_009 && it.location == e.location }) return
        err(
            TtrpDiagnosticId.EXP_009,
            "the digits of this `round` are no number in the text, and an engine may hold what it rounds as a float",
            e.location,
        )
    }

    /** The type that the catalogue gives every value of the function; null for one that nobody knows. */
    private fun catalogued(e: FunctionCall): TtrpType? =
        BuiltinCatalog
            .resolve(e.function.name)
            .map { (it.returnType as? ReturnTypeRule.Fixed)?.type }
            .distinct()
            .singleOrNull()

    /** What is computed of the numbers [args]; [digits] says how many a decimal has after the point. */
    private fun numeric(
        args: List<RecipeType>,
        digits: (List<Int?>) -> Int?,
    ): RecipeType {
        val types = args.map { (it as? RecipeType.Scalar)?.type ?: return RecipeType.UNKNOWN }
        if (!types.all { isNumber(it) }) return RecipeType.UNKNOWN
        wholeNumber(types)?.let { return RecipeType.Scalar(it) }
        if (types.any { isFloat(it) }) return RecipeType.Scalar(TtrpType.Number)
        return RecipeType.Scalar(decimal(digits(types.map { digitsOf(it) })))
    }

    /** `round(x)`, `round(x, 2)` and `ceil(x)`: the number that is written says the digits. */
    private fun rounded(
        e: FunctionCall,
        value: RecipeType,
    ): RecipeType {
        val given = (value as? RecipeType.Scalar)?.type?.let { ColumnType.plain(it) }
        if (given !is TtrpType.Decimal && given != TtrpType.Number) return value
        return RecipeType.Scalar(decimal(places(e)))
    }

    /**
     * The type of a value that is one of [types]: the first that is known, and of numbers what holds them all. Beside a
     * value that nobody knows a whole number says nothing: `coalesce(power(x, 2), 0)` can have digits after the point.
     */
    private fun oneOf(
        values: List<Expression>,
        types: List<RecipeType>,
    ): RecipeType {
        val first = types.firstOrNull { it != RecipeType.UNKNOWN } ?: return RecipeType.UNKNOWN
        if ((first as? RecipeType.Scalar)?.type?.let { isNumber(it) } != true) return first
        val written =
            types
                .filterIndexed { i, _ -> (values[i] as? Literal)?.value != LiteralValue.Null }
                .map { (it as? RecipeType.Scalar)?.type }
        if (null in written && wholeNumber(written.filterNotNull()) != null) return RecipeType.UNKNOWN
        return RecipeType.Scalar(commonNumber(written))
    }

    /** `working_days(between: a, and: b)` · `age(since: t)` — integers over dates. */
    private fun temporalFunction(
        e: FunctionCall,
        args: List<RecipeType>,
        names: List<String>,
        origin: Map<String, String>?,
    ): RecipeType {
        val given = e.argNames
        if (given.size != names.size || given.zip(names).any { (g, n) -> g != n }) {
            err(
                TtrpDiagnosticId.FN_002,
                "`${e.function.name}` is called `${e.function.name}(${names.joinToString(", ") { "$it: …" }})`",
                e.location,
            )
        }
        args.forEachIndexed { i, t ->
            if (!isDate(t, e.args[i], origin)) {
                err(
                    TtrpDiagnosticId.TYP_001,
                    "`${e.function.name}(${names.getOrElse(i) { "?" }}: …)` takes a date or a timestamp",
                    e.args[i].location,
                )
            }
        }
        return RecipeType.Scalar(TtrpType.Integer)
    }

    /**
     * True unless [t] is known not to be a date: a date or timestamp, an int column the model leads to a calendar
     * (D-82), or a value whose type is not known here (silence, not a guess). An int literal is no date.
     */
    private fun isDate(
        t: RecipeType,
        e: Expression,
        origin: Map<String, String>?,
    ): Boolean {
        if (t is RecipeType.Duration) return false
        val st = (t as RecipeType.Scalar).type ?: return true
        if (st.kind == TtrpType.Kind.TEMPORAL) return true
        if (ColumnType.plain(st) != TtrpType.Integer) return false
        if (origin == null) return true
        val attr = (e as? ColumnRef)?.let { origin.columnOf(it) } ?: return false
        return skReachesCalendar(attr)
    }

    private fun arithmetic(
        e: FunctionCall,
        args: List<RecipeType>,
    ): RecipeType {
        if (args.size != 2) return RecipeType.UNKNOWN
        val (a, b) = args
        val sub = e.function == CatalogId.SUB
        val ta = (a as? RecipeType.Scalar)?.type
        val tb = (b as? RecipeType.Scalar)?.type
        if (a is RecipeType.Duration || b is RecipeType.Duration) return durationArithmetic(e, a, b, ta, tb, sub)
        if (ta == null || tb == null) return RecipeType.UNKNOWN
        val aTemporal = ta.kind == TtrpType.Kind.TEMPORAL
        val bTemporal = tb.kind == TtrpType.Kind.TEMPORAL
        if (aTemporal && bTemporal) dateArithmetic[e.location] = DATES
        if (aTemporal != bTemporal) dateArithmetic[e.location] = DAYS
        return when {
            aTemporal && bTemporal ->
                if (sub) {
                    RecipeType.Scalar(TtrpType.Integer)
                } else {
                    err(TtrpDiagnosticId.TYP_001, "two dates do not add", e.location)
                    RecipeType.UNKNOWN
                }
            // An integer next to a date reads as days (either order for `+`; only `date - n` for `-`).
            (aTemporal && isNumber(tb)) || (bTemporal && isNumber(ta) && !sub) -> {
                val n = if (aTemporal) e.args[1] else e.args[0]
                val num = if (aTemporal) tb else ta
                if (ColumnType.plain(num) != TtrpType.Integer) {
                    err(
                        TtrpDiagnosticId.TYP_001,
                        "a fraction of a day next to a date — use whole days, or hours",
                        e.location,
                    )
                    return RecipeType.UNKNOWN
                }
                val raw = ((n as? Literal)?.value as? LiteralValue.Num)?.raw ?: "n"
                warn(
                    TtrpDiagnosticId.TYP_001,
                    "an integer next to a date is read as days — write `days($raw)`",
                    e.location,
                )
                RecipeType.Scalar(if (aTemporal) ta else tb)
            }
            aTemporal || bTemporal -> {
                err(TtrpDiagnosticId.TYP_001, "`${e.function.name}` on ${ta.canonical} and ${tb.canonical}", e.location)
                RecipeType.UNKNOWN
            }
            else -> numeric(args) { Digits.most(it) }
        }
    }

    private fun durationArithmetic(
        e: FunctionCall,
        a: RecipeType,
        b: RecipeType,
        ta: TtrpType?,
        tb: TtrpType?,
        sub: Boolean,
    ): RecipeType {
        if (a is RecipeType.Duration && b is RecipeType.Duration) {
            if (a.unit != b.unit) {
                err(
                    TtrpDiagnosticId.TYP_001,
                    "durations in ${a.unit.spelling} and ${b.unit.spelling} do not add — use one unit",
                    e.location,
                )
                return RecipeType.UNKNOWN
            }
            return a
        }
        val d = (if (b is RecipeType.Duration) b else a) as RecipeType.Duration
        val other = if (b is RecipeType.Duration) ta else tb
        if (d.unit == DurationUnit.WORKING_DAYS) {
            err(
                TtrpDiagnosticId.TYP_001,
                "working days need the calendar — use `working_days(between: …, and: …)`, or a wiring's `due:`",
                e.location,
            )
            return RecipeType.UNKNOWN
        }
        if (a is RecipeType.Duration && sub) {
            err(
                TtrpDiagnosticId.TYP_001,
                "a duration minus a date is no value — subtract the duration from the date",
                e.location,
            )
            return RecipeType.UNKNOWN
        }
        return when {
            other == null -> RecipeType.UNKNOWN
            other is TtrpType.Date ->
                if (d.unit == DurationUnit.MINUTES || d.unit == DurationUnit.HOURS) {
                    RecipeType.Scalar(TtrpType.Timestamp)
                } else {
                    RecipeType.Scalar(TtrpType.Date)
                }
            other.kind == TtrpType.Kind.TEMPORAL -> RecipeType.Scalar(other)
            else -> {
                err(
                    TtrpDiagnosticId.TYP_001,
                    "a duration adds to a date or a timestamp, not to ${other.canonical}",
                    e.location,
                )
                RecipeType.UNKNOWN
            }
        }
    }

    /** `days(:p)` / `working_days(:p)` — the parameter must be a `days`, `working_days` or `int` one. */
    private fun durationParam(e: DurationParam): RecipeType {
        val p = parameter(e.param)
        val type = p?.let { ParameterType.of(it.type) }
        if (type != null && type !in setOf(ParameterType.DAYS, ParameterType.WORKING_DAYS, ParameterType.INT)) {
            err(
                TtrpDiagnosticId.TYP_001,
                "`${e.unit.spelling}(:${e.param})` takes a `days`, `working_days` or `int` parameter; `${e.param}` is ${type.word}",
                e.location,
            )
        }
        return RecipeType.Duration(e.unit)
    }

    private fun parameter(name: String): AutomationParameter? = model?.parameterInScope(name, imports)

    private fun parameterType(p: AutomationParameter): RecipeType =
        when (val type = ParameterType.of(p.type)) {
            // Refused where the recipe lists the parameter.
            null -> RecipeType.UNKNOWN
            ParameterType.DAYS -> RecipeType.Duration(DurationUnit.DAYS)
            ParameterType.WORKING_DAYS -> RecipeType.Duration(DurationUnit.WORKING_DAYS)
            ParameterType.DECIMAL, ParameterType.INT, ParameterType.TEXT, ParameterType.DATE, ParameterType.BOOL ->
                RecipeType.Scalar(type.bound(p.scale))
        }

    // ---- the sugar ops -----------------------------------------------------------------------------------

    private fun sugar(
        node: TimeSugar,
        row: Row?,
        origin: Map<String, String>,
    ) {
        when (node.kind) {
            "latest" -> {
                val by =
                    node.columnsOf("by").ifEmpty {
                        val dates =
                            if (graph.containerOf(node.id)?.fragment?.tag in
                                setOf("ttrb", "ttrb-cs")
                            ) {
                                row.orEmpty().keys.filter { column ->
                                    if (column in node.columnsOf("per")) return@filter false
                                    val ref = origin[column] ?: return@filter false
                                    val entity =
                                        model?.entityInScope(ref.substringBefore('.'), imports) ?: return@filter false
                                    val attribute =
                                        model.attributesOf(entity).singleOrNull {
                                            it.qname.name.substringAfterLast('.') ==
                                                ref.substringAfter('.')
                                        }
                                    val type = row?.get(column) ?: return@filter false
                                    attribute?.isKey == true &&
                                        isDate(RecipeType.Scalar(type), ColumnRef(null, column, node.location), origin)
                                }
                            } else {
                                emptyList()
                            }
                        dates
                            .singleOrNull()
                            ?.let {
                                implicitLatestDates[node.id] = it
                                listOf(it)
                            }.orEmpty()
                    }
                if (by.size != 1) {
                    err(
                        TtrpDiagnosticId.FN_002,
                        "`latest` is called `latest(by: <date>, per: <columns>)`",
                        node.location,
                    )
                }
                // A bare `by:` (or the implicit TTR-B date) is the column of the name with the most recent join entry —
                // the one the SQL reduces by; a qualified one names its column itself (S2.4e, ⚑R352-A).
                val sided = node.refsOf("by").singleOrNull()?.takeIf { it.port != null }
                for (c in by) {
                    val read = sided ?: ColumnRef(null, c, node.location)
                    val entry =
                        if (sided == null && row != null && c in row) rows.inputEntries(node.id)?.get(c) else null
                    val t = (if (entry != null) entry.type else column(row, read, node, "latest(by:)")) ?: continue
                    val o = if (entry == null) origin else origin - c + listOfNotNull(entry.origin?.let { c to it })
                    entry?.join?.let { latestDateEntries[node.id] = it }
                    if (!isDate(RecipeType.Scalar(t), read, o)) {
                        err(
                            TtrpDiagnosticId.TYP_001,
                            "`latest(by: $c)` orders by a date (or an sk the model leads to the calendar); `$c` is not one",
                            node.location,
                        )
                    }
                }
                if (node.columnsOf("per").isEmpty()) {
                    err(
                        TtrpDiagnosticId.FN_002,
                        "`latest` needs `per:` — the columns one snapshot is the latest of",
                        node.location,
                    )
                }
                node.refsOf("per").forEach { column(row, it, node, "latest(per:)") }
            }
            "within" -> within(node, row, origin)
        }
    }

    private fun within(
        node: TimeSugar,
        row: Row?,
        origin: Map<String, String>,
    ) {
        val attr = node.args.firstOrNull { it.first == null }?.second as? ColumnRef
        val named = node.args.mapNotNull { it.first }.toSet()
        if (attr == null || (named != setOf("last") && named != setOf("from", "to"))) {
            err(
                TtrpDiagnosticId.FN_002,
                "`within` is called `within(<date>, last: <duration>)` or `within(<date>, from: …, to: …)`",
                node.location,
            )
        }
        node.args.filter { it.first != null }.forEach { (n, e) ->
            val t = type(e, row, origin)
            when {
                n == "last" && t !is RecipeType.Duration && t != RecipeType.UNKNOWN ->
                    err(TtrpDiagnosticId.TYP_001, "`within(…, last:)` takes a duration — `weeks(8)`", e.location)
                (n == "from" || n == "to") && !isDate(t, e, origin) ->
                    err(TtrpDiagnosticId.TYP_001, "`within(…, $n:)` takes a date — `:as_of - months(12)`", e.location)
            }
        }
        if (attr != null) {
            val t = column(row, attr, node, "within") ?: return
            if (isNumber(t) && isDate(RecipeType.Scalar(t), attr, origin)) {
                calendarSkWithins += node.id
            }
            if (!isDate(RecipeType.Scalar(t), attr, origin)) {
                err(
                    TtrpDiagnosticId.TYP_001,
                    "`within` reads a date: `${attr.column}` is ${t.canonical}, and the model leads it to no " +
                        "calendar " +
                        "(an `event_date` entity)",
                    attr.location,
                )
            }
        }
    }

    /** The type in [row] of the column that [ref] reads; an unknown one is TTRP-EXP-001 (only the input is in scope). */
    private fun column(
        row: Row?,
        ref: ColumnRef,
        node: Node,
        where: String,
    ): TtrpType? {
        if (row == null) return null
        if (ref.column !in row) {
            val what = "`$where` names `${ref.column}`, which its input does not carry"
            err(TtrpDiagnosticId.EXP_001, what, node.location)
            return null
        }
        return row.columnOf(ref)
    }

    /**
     * D-82 / S1.3 T5: the attribute [attr] (`entity.attribute`) is an sk of the calendar — a relation's `on:` pair
     * names it toward an entity with `semantics { role: event_date }`, or an FK runs from its bound column to that
     * entity's table.
     */
    private fun skReachesCalendar(attr: String): Boolean {
        val model = model ?: return false
        val parts = attr.split('.', limit = 2)
        if (parts.size != 2) return false
        val (entityName, attrName) = parts
        val entity = model.entityInScope(entityName, imports) ?: return false
        val attribute =
            model.attributesOf(entity).firstOrNull { it.qname.name.substringAfterLast('.') == attrName } ?: return false
        val calendars = model.calendars()
        val calendarNames = calendars.map { it.qname.name }.toSet()
        val byPair =
            model.relationsOf(entity).any { rel ->
                val fromHere = rel.fromEntity.name == entity.qname.name
                val other = if (fromHere) rel.toEntity.name else rel.fromEntity.name
                other in calendarNames &&
                    rel.joinPairs.any { p ->
                        (if (fromHere) p.fromAttr else p.toAttr).name.substringAfterLast('.') == attrName
                    }
            }
        if (byPair) return true
        val column = model.erToDb(attribute.qname).dbQname ?: return false
        val calendarTables =
            calendars
                .mapNotNull {
                    model
                        .erToDb(
                            it.qname,
                        ).dbQname
                        ?.name
                        ?.substringAfterLast('.')
                }.toSet()
        return model.foreignKeys().any { fk ->
            fk.fromColumns.any {
                it.name.substringAfterLast('.') == column.name.substringAfterLast('.') &&
                    sameTable(it.name, column.name)
            } &&
                fk.toColumns.any { it.name.substringBeforeLast('.').substringAfterLast('.') in calendarTables }
        }
    }

    /** Two column names (`table.col`, `schema.table.col` …) on the same table. */
    private fun sameTable(
        a: String,
        b: String,
    ): Boolean =
        a.substringBeforeLast('.').substringAfterLast('.') == b.substringBeforeLast('.').substringAfterLast('.')

    // ---- REC-050 ------------------------------------------------------------------------------------------

    /** An aggregate summing/averaging a snapshot measure across its snapshot date with no `latest` before it. */
    private fun semiAdditive(node: Aggregate) {
        val model = model ?: return
        val origin = rows.inputOrigin(node.id)
        for (a in node.aggregations) {
            val call = a.value as? AggregateCall ?: continue
            if (call.function.name !in setOf("sum", "avg")) continue
            val col = (call.args.firstOrNull() as? ColumnRef)?.column ?: continue
            val attr = origin[col] ?: continue
            if (throughLatest(node, col)) continue
            val entity = model.entityInScope(attr.substringBefore('.'), imports) ?: continue
            val measure =
                entity.mentionSemantics?.measures?.firstOrNull {
                    it.attribute.path == attr.substringAfter('.') && it.aggregation == "last"
                } ?: continue
            // The snapshot date: the entity's key attributes that are dates (or calendar sks).
            val snapshotDates =
                model
                    .entityAttributes(entity)
                    .filter { (name, type) ->
                        model.attributesOf(entity).any { it.isKey && it.qname.name.substringAfterLast('.') == name } &&
                            (
                                TtrpType.parse(type).kind == TtrpType.Kind.TEMPORAL ||
                                    skReachesCalendar("${entity.qname.name}.$name")
                            )
                    }.map { it.first }
            if (snapshotDates.isEmpty() || node.groupBy.any { node.source(it).column in snapshotDates }) continue
            diags +=
                TtrpDiagnostic(
                    TtrpDiagnosticId.REC_050,
                    Severity.WARNING,
                    "`${call.function.name}(${measure.attribute.path})` adds the snapshot measure of " +
                        "`${entity.qname.name}` across its snapshot dates (${snapshotDates.joinToString(", ")})",
                    a.value.location,
                )
        }
    }

    /** True when a `latest` stands between [node] and the load [column] comes from. */
    private fun throughLatest(
        node: Node,
        column: String,
    ): Boolean {
        var ref: PortRef = rows.feed(PortRef(node.id, PortNames.IN)) ?: return false
        repeat(MAX_TRACE) {
            val n = graph.nodes[ref.nodeId] ?: return false
            ref =
                when {
                    n is TimeSugar && n.kind == "latest" -> return true
                    n is Load || n is Aggregate -> return false
                    n is Container -> {
                        val port = n.declaredPorts.firstOrNull { it.name == ref.port }
                        if (port?.direction == PortDirection.IN) rows.feed(ref) else n.portMapping[ref.port]
                    }
                    n is Join ->
                        listOf(PortNames.LEFT, PortNames.RIGHT)
                            .firstOrNull { rows.input(n.id, it)?.containsKey(column) == true }
                            ?.let { rows.feed(PortRef(n.id, it)) }
                    n is Calc && n.assignments.any { it.name == column } -> return false
                    n is Project &&
                        n.columns.indices.any {
                            n.aliasOf(
                                it,
                            ) == column &&
                                n.columns[it] !is ColumnRef
                        } -> return false
                    else -> rows.feed(PortRef(n.id, PortNames.IN))
                } ?: return false
        }
        return false
    }

    // ---- helpers ------------------------------------------------------------------------------------------

    private fun attributeType(spelling: String): TtrpType? =
        if ('.' in spelling) {
            val (e, a) = spelling.split('.', limit = 2)
            model?.entityInScope(e, imports)?.let { ent ->
                model.entityAttributes(ent).firstOrNull { it.first == a }?.let { TtrpType.parse(it.second) }
            }
        } else {
            TtrpType.parse(spelling)
        }

    private fun literalType(v: LiteralValue): TtrpType? =
        when (v) {
            is LiteralValue.Str -> TtrpType.Str
            is LiteralValue.Num ->
                if ('.' in v.raw) decimal(v.raw.toBigDecimalOrNull()?.scale()) else TtrpType.Integer
            is LiteralValue.Bool -> TtrpType.Bool
            LiteralValue.Null -> null
        }

    private fun err(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
    ) {
        sink?.add(TtrpDiagnostic(id, Severity.ERROR, message, loc))
    }

    private fun warn(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
    ) {
        sink?.add(TtrpDiagnostic(id, Severity.WARNING, message, loc))
    }

    companion object {
        private const val MAX_TRACE = 200

        private val DURATION_UNITS = DurationUnit.entries.map { it.spelling }.toSet()

        /** A [dateArithmetic] kind: date − date. */
        const val DATES = "dates"

        /** A [dateArithmetic] kind: a date ± an integer number of days. */
        const val DAYS = "days"

        private val FLOATS = setOf(TtrpType.Float, TtrpType.Double)

        /**
         * Whether an engine holds a number of the type [t] as a float. What is computed of a float has the type `number`:
         * like a decimal without digits it fits every decimal, and it is known to be none.
         */
        fun isFloat(t: TtrpType): Boolean = ColumnType.plain(t).let { it in FLOATS || it == TtrpType.Number }

        /** The digits that the `round` [e] leaves, below zero for tens; null where the text has them not as a number. */
        fun places(e: FunctionCall): Int? {
            val written = e.args.getOrNull(1) ?: return 0
            val negated = (written as? FunctionCall)?.takeIf { it.function == CatalogId.NEG }?.args?.singleOrNull()
            val number = (((negated ?: written) as? Literal)?.value as? LiteralValue.Num)?.raw?.toIntOrNull()
            return number?.let { if (negated == null) it else -it }
        }

        private val BIGINT = TtrpType.Named("bigint")

        /** Whether [t] is a number, also by a name that only a model writes (`bigint`, `money`). */
        fun isNumber(t: TtrpType): Boolean = ColumnType.plain(t).kind == TtrpType.Kind.NUMERIC

        /** The digits after the point of a number of the type [t], null where nobody can know them. */
        private fun digitsOf(t: TtrpType): Int? =
            when (val plain = ColumnType.plain(t)) {
                TtrpType.Integer -> 0
                is TtrpType.Decimal -> plain.scale
                else -> null
            }

        /** A computed decimal: its [digits], and as many before the point as there may be. */
        private fun decimal(digits: Int?): TtrpType =
            TtrpType.Decimal(scale = digits?.coerceIn(0, ColumnType.MAX_DECIMAL_PRECISION))

        /** The whole number that holds every one of [types]; null where one of them is none. */
        private fun wholeNumber(types: List<TtrpType>): TtrpType? =
            when {
                types.any { ColumnType.plain(it) != TtrpType.Integer } -> null
                types.any { ColumnType.of(it)?.kind == ColumnType.Kind.BIGINT } -> BIGINT
                else -> TtrpType.Integer
            }

        /**
         * The type of a value that is one of several numbers. A null in [types] is one that is not known, and then the
         * digits of a decimal are not known either. A float in the first place is a float, as it was.
         */
        fun commonNumber(types: List<TtrpType?>): TtrpType {
            val known = types.filterNotNull()
            wholeNumber(known)?.let { return it }
            known.firstOrNull()?.takeIf { ColumnType.plain(it) in FLOATS }?.let { return it }
            if (known.any { isFloat(it) }) return TtrpType.Number
            return decimal(Digits.most(types.map { t -> t?.let { digitsOf(it) } }))
        }
    }
}
