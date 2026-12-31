// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.graph.recipe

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
import org.tatrman.ttrp.expr.DurationExpr
import org.tatrman.ttrp.expr.DurationLiteral
import org.tatrman.ttrp.expr.DurationParam
import org.tatrman.ttrp.expr.DurationUnit
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.ParamRef
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.expr.typed
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Aggregation
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Edge
import org.tatrman.ttrp.graph.model.EdgeKind
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.PortNames
import org.tatrman.ttrp.graph.model.PortRef
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.RecipeGraph
import org.tatrman.ttrp.graph.model.TimeSugar
import org.tatrman.ttrp.graph.model.TtrpGraph
import org.tatrman.ttrp.graph.rewrite.GraphOps
import org.tatrman.ttrp.resolve.ColumnType
import org.tatrman.ttrp.resolve.LoadSource
import org.tatrman.ttrp.resolve.LoadSourceResolver
import org.tatrman.ttrp.resolve.ModelIndex

/**
 * The recipe's time sugar lowered to the node set (AU-core-P2 · S2.2; D-33 sugar is no built-in, D-82, 06 A-6) —
 * run after the checker passed and the switch was lowered, before normalize. Everything it writes is what the door
 * runs: comparisons, joins, aggregates — the door has **no date arithmetic** (no `INTERVAL`, no `date ± n`, no
 * `ts − ts`), so neither does any statement:
 *
 *  - **`:as_of − days(365)`**, `:as_of − :return_window` — a bound value minus (or plus) a duration — becomes a
 *    *derived* run-bound value, `:as_of_minus_365_days`, which the runner computes and binds ([DerivedParam]);
 *    date arithmetic on a column is refused (TTRP-TYP-001);
 *  - **`latest(by: d, per: a, b)`** → `aggregate { group_by: a, b  m = max(d) }`, an inner join of the rows to it on
 *    never-NULL text keys of `a, b` (review-119 M6) and `filter(d = m or m is null)`: the rows at the latest `d` of
 *    their group (an sk orders like its date; a group with no `d` at all keeps its rows; S2.4e). A bare `d` is the one
 *    with the most recent [JoinEntry];
 *  - **`within(c, last: n)`** → `filter(c >= :as_of_minus_<n> and c <= :as_of)`; `from:`/`to:` bound it so. When `c`
 *    is an sk of the calendar (D-82) the rows are semi-joined to the calendar's days in that range on the sk — the
 *    row is unchanged;
 *  - **`working_days(between: a, and: b)`** and **`age(since: t)`** (`b` = `:as_of`) in a `calc` → a count of the
 *    calendar's days in `(a, b]` — its working days only for `working_days` — looked up per distinct `(a, b)` and
 *    left-joined back (NULL when `a` or `b` is): exact whatever the rows' multiplicity, and no date subtraction.
 *
 * The calendar is the model's `semantics { role: event_date }` entity; `working_days` needs its `working_day`
 * attribute. The helper columns are `_ttrp_`-named (reserved, RJ-103); the recipe's statements leave them out.
 */
class SugarLowering(
    private val rg: RecipeGraph,
    private val model: RecipeModel,
    private val index: ModelIndex?,
) {
    data class Result(
        val graph: TtrpGraph,
        val derived: List<DerivedParam>,
        val diagnostics: List<TtrpDiagnostic>,
    )

    private val diags = mutableListOf<TtrpDiagnostic>()
    private val derived = LinkedHashMap<String, DerivedParam>()
    private val parameterTypes = model.parameterDecls.associate { it.name to ParameterType.checked(it.type) }
    private lateinit var g: TtrpGraph

    fun lower(graph: TtrpGraph): Result {
        g = graph
        model.implicitLatestDates.forEach { (id, column) ->
            val node = g.nodes[id] as? TimeSugar ?: return@forEach
            g =
                GraphOps.swapNode(
                    g,
                    id,
                    node.copy(
                        args =
                            listOf("by" to ColumnRef(null, column, node.location)) + node.args,
                    ),
                )
        }
        val members =
            (rg.roles.values + listOfNotNull(rg.decision))
                .flatMap { g.containers[it]?.memberIds.orEmpty() }
                .toSet()
        // 1. Date arithmetic → derived run-bound values, in every expression of the recipe's nodes. What is rounded
        //    gets its type first, while every call still stands where it was written.
        val castsOpen = members.mapNotNull { g.nodes[it] }.flatMap(NodeExpressions::of).any(::castsOpenNumber)
        val prepared = { e: Expression -> derive(roundedValues(e, castsOpen)) }
        for (id in members) {
            g.nodes[id]?.let { n -> g = GraphOps.swapNode(g, id, NodeExpressions.map(n, prepared)) }
        }
        g = g.copy(logicalJoins = g.logicalJoins.mapValues { (id, e) -> if (id in members) prepared(e) else e })
        // A bound date minus a date column (`:as_of - placed_date`) in a calc, a projection (a TTR-SQL SELECT) or a
        // filter is the days between — the calendar count `age(since: placed_date, and: :as_of)` (the door
        // subtracts no dates; review-119 M1).
        for (id in members) {
            val n = g.nodes[id] ?: continue
            if (n is Calc || n is Project || n is Filter) {
                g = GraphOps.swapNode(g, id, NodeExpressions.map(n) { daysBetween(it) })
            }
        }
        // 2. The sugar ops.
        for (id in members) {
            when (val n = g.nodes[id]) {
                is TimeSugar -> if (n.kind == "latest") latest(n) else within(n)
                is Calc, is Project, is Filter -> calendarCounts(n)
                else -> Unit
            }
        }
        // 3. Anything left over cannot run at the door.
        for (id in members) {
            val n = g.nodes[id] ?: continue
            NodeExpressions.of(n).flatMap { NodeExpressions.walk(it) }.forEach { e ->
                when {
                    e is DurationExpr || (e is FunctionCall && DurationUnit.of(e.function.name) != null) ->
                        diags +=
                            error(
                                TtrpDiagnosticId.TYP_001,
                                "date arithmetic is lowered on a bound value only (`:as_of - days(30)`) — the door " +
                                    "computes none; derive the date in a parameter",
                                e.location,
                            )
                    e is FunctionCall && e.function.name in CALENDAR_FUNCTIONS ->
                        diags +=
                            error(
                                TtrpDiagnosticId.FN_002,
                                "`${e.function.name}(…)` is lowered in a `calc`, a `select` or a `filter` only — " +
                                    "compute it there first",
                                e.location,
                            )
                    // date arithmetic the lowering could not turn into a count or a derived value (review-119 M1)
                    e is FunctionCall &&
                        (e.function == CatalogId.SUB || e.function == CatalogId.ADD) &&
                        e.location in model.dateArithmetic ->
                        diags +=
                            error(
                                TtrpDiagnosticId.TYP_001,
                                if (model.dateArithmetic[e.location] == RecipeTime.DATES) {
                                    "the door subtracts no dates — count the days with `age(since: <earlier>, and: " +
                                        "<later>)` in a calc (a bound date minus a column is lowered so)"
                                } else {
                                    "the door adds no days to a column — compare the column with a derived bound " +
                                        "date instead (`placed_date >= :as_of - days(30)`)"
                                },
                                e.location,
                            )
                }
            }
        }
        return Result(g, derived.values.toList(), diags.toList())
    }

    /** Whether [e] casts a number without known digits to a whole one. An average can be it, also of a step before. */
    private fun castsOpenNumber(e: Expression): Boolean =
        NodeExpressions.walk(e).any {
            it is Cast &&
                ColumnType.plain(it.target) == TtrpType.Integer &&
                model.roundedTypes[it.location] == TtrpType.Decimal()
        }

    /**
     * [e] with the type of every number that is rounded or averaged written on it ([RecipeModel.roundedTypes]). An
     * average gets its own where a cast may be around it ([castsOpen]).
     */
    private fun roundedValues(
        e: Expression,
        castsOpen: Boolean,
    ): Expression =
        NodeExpressions.rewrite(e) { x ->
            val type = model.roundedTypes[x.location] ?: return@rewrite null
            when {
                x is Cast -> x.copy(expr = x.expr.typed(type))
                x is FunctionCall && x.function.name == "round" ->
                    x.copy(args = listOf(x.args.first().typed(type)) + x.args.drop(1))
                x is AggregateCall && x.function.name == "avg" ->
                    x.copy(args = x.args.map { it.typed(type) }, type = TtrpType.Decimal().takeIf { castsOpen })
                else -> null
            }
        }

    // ---- date arithmetic ------------------------------------------------------------------------------------

    /** `<bound value> ± <duration>` → the derived bound value's name. */
    private fun derive(e: Expression): Expression =
        NodeExpressions.rewrite(e) { x ->
            val call = x as? FunctionCall ?: return@rewrite null
            val op =
                when (call.function) {
                    CatalogId.SUB -> "minus"
                    CatalogId.ADD -> "plus"
                    else -> return@rewrite null
                }
            val base = call.args.getOrNull(0) as? ParamRef ?: return@rewrite null
            val operand = call.args.getOrNull(1) ?: return@rewrite null
            // an integer the typer read as days next to a bound date (`:as_of - 365`, with its warning) is `days(365)`
            val days =
                ((operand as? Literal)?.value as? LiteralValue.Num)
                    ?.raw
                    ?.takeIf { model.dateArithmetic[call.location] == RecipeTime.DAYS && it.all(Char::isDigit) }
                    ?.let { it to DurationUnit.DAYS.spelling }
            val (amount, unit) = duration(operand) ?: days ?: return@rewrite null
            val name = "${base.name}_${op}_${amount}_$unit"
            derived.getOrPut(name) { DerivedParam(name, base.name, op, amount, unit) }
            ParamRef(name, call.location)
        }

    /**
     * `:p - col`, `p` a bound date (`:as_of`, a derived one, a `date` parameter) and `col` a date (the typer's
     * [RecipeModel.dateArithmetic]) → `age(since: col, and: :p)`.
     */
    private fun daysBetween(e: Expression): Expression =
        NodeExpressions.rewrite(e) { x ->
            val call = x as? FunctionCall ?: return@rewrite null
            if (call.function != CatalogId.SUB) return@rewrite null
            if (model.dateArithmetic[call.location] != RecipeTime.DATES) return@rewrite null
            val p = call.args.getOrNull(0) as? ParamRef ?: return@rewrite null
            val col = call.args.getOrNull(1) as? ColumnRef ?: return@rewrite null
            val date =
                p.name == RecipeChecker.AS_OF ||
                    p.name in derived ||
                    parameterTypes[p.name] == ParameterType.DATE
            if (!date) return@rewrite null
            FunctionCall(AGE, listOf(col, p), call.location, argNames = listOf("since", "and"))
        }

    /** A duration operand: `days(30)` · `days(:p)` · `:p` of a `days`/`int` parameter — (amount, unit). */
    private fun duration(e: Expression): Pair<String, String>? =
        when (e) {
            is DurationLiteral ->
                if (e.unit ==
                    DurationUnit.WORKING_DAYS
                ) {
                    null
                } else {
                    e.amount.toString() to e.unit.spelling
                }
            is DurationParam -> if (e.unit == DurationUnit.WORKING_DAYS) null else e.param to e.unit.spelling
            is ParamRef ->
                when (parameterTypes[e.name]) {
                    ParameterType.DAYS, ParameterType.INT -> e.name to DurationUnit.DAYS.spelling
                    else -> null
                }
            else -> null
        }

    // ---- latest ---------------------------------------------------------------------------------------------

    private fun latest(n: TimeSugar) {
        val byRef = n.refsOf("by").singleOrNull() ?: return badArgs(n)
        val perRefs = n.refsOf("per")
        if (perRefs.isEmpty()) return badArgs(n) // the checker requires `per:`
        val loc = n.location
        val (names, src) = bare(n, listOf(byRef) + perRefs, PortNames.IN) ?: return
        // A bare `by:` is the column of its name with the most recent join entry — the instance the last join brought,
        // the checker's pick (S2.4e, ⚑R352-A); a qualified one was copied to its own `_ttrp_a_` column by [bare].
        val entry = if (byRef.port == null) model.latestDateEntries[n.id] else null
        val date = ColumnRef(entry?.let { JoinEntry.qualifier(it) }, names.getValue(key(byRef)), loc)
        val container = GraphOps.containerIdOf(g, n.id)
        val t = token(n.id)
        // A `per:` value may be NULL — GROUP BY keeps its group, an equality never matches it — so each `per:` column
        // groups and joins back as a text key that is never NULL (`'n'`, or `'v' || value`) — an equi-join still
        // (review-119 M6). One engine computes both sides, so its own text of a value is the same on both.
        val keyCalc = "${n.id}~group"
        val per =
            perRefs.mapIndexed { i, r -> textKey("_ttrp_g_${t}_$i", ColumnRef(null, names.getValue(key(r)), loc), loc) }
        add(Calc(keyCalc, "${n.label}~group", loc, per), container)
        val grouped = PortRef(keyCalc, PortNames.OUT)
        val m = "_ttrp_latest_$t"
        val aggId = "${n.id}~max"
        add(
            Aggregate(
                aggId,
                "${n.label}~max",
                loc,
                groupBy = per.map { it.name },
                aggregations = listOf(Aggregation(m, AggregateCall(MAX, listOf(date), false, loc))),
            ),
            container,
        )
        // Each row meets its group's max on the keys (an equi join, one max per group), and the rows at the max stay.
        // The date is compared as itself, never as text (S2.4e, ⚑R352-B): a group with no date at all (a LEFT join that
        // matched nothing) keeps its rows; a NULL date beside a real one is not the latest.
        val joinId = "${n.id}~latest"
        add(
            Join(
                joinId,
                "${n.label}~latest",
                loc,
                JoinType.INNER,
                and(per.map { eq(side(PortNames.LEFT, it.name, loc), side(PortNames.RIGHT, it.name, loc), loc) }, loc),
            ),
            container,
        )
        val m0 = ColumnRef(null, m, loc)
        val keep =
            FunctionCall(CatalogId.OR, listOf(eq(date, m0, loc), IsNull(m0, false, loc)), loc)
        g = GraphOps.swapNode(g, n.id, Filter(n.id, n.label, loc, keep, provenance = n.provenance))
        // src → ~group → ~latest (left) → the filter; ~group → ~max → ~latest (right).
        g =
            g.copy(
                edges =
                    g.edges.map {
                        if (it.to == PortRef(n.id, PortNames.IN) && it.from == src) {
                            it.copy(from = grouped, to = PortRef(joinId, PortNames.LEFT))
                        } else {
                            it
                        }
                    },
            )
        edges(
            src to PortRef(keyCalc, PortNames.IN),
            grouped to PortRef(aggId, PortNames.IN),
            PortRef(aggId, PortNames.OUT) to PortRef(joinId, PortNames.RIGHT),
            PortRef(joinId, PortNames.OUT) to PortRef(n.id, PortNames.IN),
        )
    }

    /** [name] = [col] as a text key that is never NULL: `'n'` for NULL, else `'v' || CAST(col AS text)` (M6). */
    private fun textKey(
        name: String,
        col: Expression,
        loc: SourceLocation,
    ) = Aggregation(
        name,
        CaseWhen(
            listOf(IsNull(col, false, loc) to Literal(LiteralValue.Str("n"), loc)),
            FunctionCall(
                CONCAT,
                listOf(
                    Literal(LiteralValue.Str("v"), loc),
                    org.tatrman.ttrp.expr
                        .Cast(col, org.tatrman.ttrp.expr.TtrpType.Str, loc),
                ),
                loc,
            ),
            loc,
        ),
    )

    // ---- within ---------------------------------------------------------------------------------------------

    private fun within(n: TimeSugar) {
        val column = n.args.firstOrNull { it.first == null }?.second as? ColumnRef ?: return badArgs(n)
        val loc = n.location
        val named = n.args.filter { it.first != null }.associate { it.first!! to it.second }
        val (lo, hi) =
            when {
                "last" in named -> {
                    val (amount, unit) = duration(named.getValue("last")) ?: return badArgs(n)
                    val name = "${RecipeChecker.AS_OF}_minus_${amount}_$unit"
                    derived.getOrPut(name) { DerivedParam(name, RecipeChecker.AS_OF, "minus", amount, unit) }
                    ParamRef(name, loc) to ParamRef(RecipeChecker.AS_OF, loc)
                }
                "from" in named && "to" in named -> derive(named.getValue("from")) to derive(named.getValue("to"))
                else -> return badArgs(n)
            }
        if (n.id !in model.calendarSkWithins) {
            val range = and(listOf(call(CatalogId.GTE, column, lo, loc), call(CatalogId.LTE, column, hi, loc)), loc)
            g = GraphOps.swapNode(g, n.id, Filter(n.id, n.label, loc, range, provenance = n.provenance))
            return
        }
        // An sk of the calendar: the rows whose day is in range, by the sk (the row itself unchanged).
        val cal = calendar(n) ?: return
        val (names, _) = bare(n, listOf(column), PortNames.IN) ?: return
        val sk = names.getValue(key(column))
        val container = GraphOps.containerIdOf(g, n.id)
        val t = token(n.id)
        val days = calendarDays(n, cal, t, working = false, withSk = true) ?: return
        val inRange = JoinEntry.daysOf(n.id)
        val d = ColumnRef(null, "_ttrp_d_$t", loc)
        add(
            Filter(
                inRange,
                "${n.label}~days",
                loc,
                and(listOf(call(CatalogId.GTE, d, lo, loc), call(CatalogId.LTE, d, hi, loc)), loc),
            ),
            container,
        )
        edges(days to PortRef(inRange, PortNames.IN))
        val on = eq(side(PortNames.LEFT, sk, loc), side(PortNames.RIGHT, "_ttrp_sk_$t", loc), loc)
        g = GraphOps.swapNode(g, n.id, Join(n.id, n.label, loc, JoinType.SEMI, on, provenance = n.provenance))
        retargetIn(n.id, PortNames.IN, PortNames.LEFT)
        edges(PortRef(inRange, PortNames.OUT) to PortRef(n.id, PortNames.RIGHT))
    }

    // ---- working_days / age ---------------------------------------------------------------------------------

    /** `working_days(…)` / `age(…)` in [c] — a calc, a projection or a filter — as calendar counts joined in. */
    private fun calendarCounts(c: Node) {
        val calls =
            NodeExpressions
                .of(c)
                .flatMap { NodeExpressions.walk(it).filterIsInstance<FunctionCall>() }
                .filter {
                    it.function.name in
                        CALENDAR_FUNCTIONS
                }.distinct()
        if (calls.isEmpty()) return
        val cal = calendar(c) ?: return
        val container = GraphOps.containerIdOf(g, c.id)
        // Every column argument as a name the calc's input carries — a qualified one (`cp.valid_from`) under a fresh
        // name, computed once (review-119 B2) — and every count's pairs read that input, not the previous count's
        // joins (m6).
        val columnArgs =
            calls.flatMap { fn -> fn.args.filterIsInstance<ColumnRef>() }.distinctBy { key(it) }
        val (names, base) = bare(c, columnArgs, PortNames.IN) ?: return
        var head = base
        val replaced = HashMap<FunctionCall, Expression>()
        for ((i, fn) in calls.withIndex()) {
            val loc = fn.location
            val args = fn.argNames.zip(fn.args).toMap()
            val working = fn.function.name == "working_days"
            val a = (if (working) args["between"] else args["since"]) ?: return badCall(fn)
            val b =
                if (working) {
                    args["and"] ?: return badCall(fn)
                } else {
                    args["and"]
                        ?: ParamRef(RecipeChecker.AS_OF, loc)
                }
            if (listOf(a, b).any { it !is ColumnRef && it !is ParamRef }) return badCall(fn)
            if (working && cal.workingDay == null) {
                diags +=
                    error(
                        TtrpDiagnosticId.FN_002,
                        "working_days needs a `working_day` attribute on the calendar `${cal.entity}`",
                        loc,
                    )
                return
            }
            val keys = listOf(a, b).filterIsInstance<ColumnRef>().map { names.getValue(key(it)) }.distinct()
            if (keys.isEmpty()) return badCall(fn)
            val t = "${token(c.id)}_$i"
            val pairs = "${c.id}~cal$i~pairs"
            add(Aggregate(pairs, "${c.label}~cal$i~pairs", loc, groupBy = keys), container)
            edges(base to PortRef(pairs, PortNames.IN))
            val days = calendarDays(c, cal, t, working, withSk = false) ?: return
            val d = side(PortNames.RIGHT, "_ttrp_d_$t", loc)

            fun bound(e: Expression) = if (e is ColumnRef) side(PortNames.LEFT, names.getValue(key(e)), loc) else e
            val join = "${c.id}~cal$i~join"
            add(
                Join(
                    join,
                    "${c.label}~cal$i~join",
                    loc,
                    JoinType.INNER,
                    and(listOf(call(CatalogId.GT, d, bound(a), loc), call(CatalogId.LTE, d, bound(b), loc)), loc),
                ),
                container,
            )
            edges(
                PortRef(pairs, PortNames.OUT) to PortRef(join, PortNames.LEFT),
                days to PortRef(join, PortNames.RIGHT),
            )
            val count = "_ttrp_n_$t"
            val cnt = "${c.id}~cal$i~count"
            add(
                Aggregate(
                    cnt,
                    "${c.label}~cal$i~count",
                    loc,
                    groupBy = keys,
                    aggregations =
                        listOf(
                            Aggregation(
                                count,
                                AggregateCall(COUNT, listOf(ColumnRef(null, "_ttrp_d_$t", loc)), false, loc),
                            ),
                        ),
                ),
                container,
            )
            edges(PortRef(join, PortNames.OUT) to PortRef(cnt, PortNames.IN))
            val ren = "${c.id}~cal$i~keys"
            add(
                Project(
                    ren,
                    "${c.label}~cal$i~keys",
                    loc,
                    columns = (keys + count).map { ColumnRef(null, it, loc) },
                    aliases = keys.map { "_ttrp_k_${t}_$it" } + count,
                ),
                container,
            )
            edges(PortRef(cnt, PortNames.OUT) to PortRef(ren, PortNames.IN))
            val back = "${c.id}~cal$i~back"
            add(
                Join(
                    back,
                    "${c.label}~cal$i~back",
                    loc,
                    JoinType.LEFT,
                    and(
                        keys.map {
                            eq(side(PortNames.LEFT, it, loc), side(PortNames.RIGHT, "_ttrp_k_${t}_$it", loc), loc)
                        },
                        loc,
                    ),
                ),
                container,
            )
            edges(head to PortRef(back, PortNames.LEFT), PortRef(ren, PortNames.OUT) to PortRef(back, PortNames.RIGHT))
            head = PortRef(back, PortNames.OUT)
            val missing =
                listOf(a, b)
                    .map { if (it is ColumnRef) ColumnRef(null, names.getValue(key(it)), loc) else it }
                    .map { IsNull(it, false, loc) }
                    .reduce<Expression, Expression> {
                        x,
                        y,
                        ->
                        call(CatalogId.OR, x, y, loc)
                    }
            replaced[fn] =
                CaseWhen(
                    listOf(missing to Literal(LiteralValue.Null, loc)),
                    FunctionCall(
                        COALESCE,
                        listOf(ColumnRef(null, count, loc), Literal(LiteralValue.Num("0"), loc)),
                        loc,
                    ),
                    loc,
                )
        }
        // The node reads the joined rows now.
        g = g.copy(edges = g.edges.map { if (it.to == PortRef(c.id, PortNames.IN)) it.copy(from = head) else it })
        val current = g.nodes.getValue(c.id)
        g =
            GraphOps.swapNode(
                g,
                c.id,
                NodeExpressions.map(current) { e -> NodeExpressions.rewrite(e) { replaced[it] } },
            )
    }

    // ---- the calendar ---------------------------------------------------------------------------------------

    private data class Calendar(
        val entity: String,
        val date: String,
        val sk: String?,
        val workingDay: String?,
        val source: LoadSource,
    )

    private var calendarMemo: Calendar? = null

    private fun calendar(at: Node): Calendar? {
        calendarMemo?.let { return it }
        val idx = index
        val entity = idx?.calendars()?.singleOrNull()
        if (idx == null || entity == null) {
            diags +=
                error(
                    TtrpDiagnosticId.FN_002,
                    "the time sugar needs the model's calendar — one entity with `semantics { role: event_date }`",
                    at.location,
                )
            return null
        }
        val name = { a: org.tatrman.ttr.metadata.model.Attribute -> a.qname.name.substringAfterLast('.') }
        val source = LoadSourceResolver.resolve(entity, idx)
        if (source == null) {
            diags +=
                error(
                    TtrpDiagnosticId.RES_005,
                    idx.bindingError(entity)
                        ?: "the calendar `${entity.qname.name}` has no er2db binding reachable",
                    at.location,
                )
            return null
        }
        return Calendar(
            entity = entity.qname.name.substringAfterLast('.'),
            date = entity.attributes.first { it.semantics?.role == "event_date" }.let(name),
            sk = entity.attributes.firstOrNull { it.isKey }?.let(name),
            workingDay = entity.attributes.firstOrNull { name(it) == WORKING_DAY }?.let(name),
            source = source,
        ).also { calendarMemo = it }
    }

    /**
     * The calendar's days as `_ttrp_d_<t>` (+ `_ttrp_sk_<t>` with [withSk]) — its working days only when [working]:
     * a load of the calendar, a projection naming the columns, a filter on the working-day flag. Its out port.
     */
    private fun calendarDays(
        at: Node,
        cal: Calendar,
        t: String,
        working: Boolean,
        withSk: Boolean,
    ): PortRef? {
        val loc = at.location
        val container = GraphOps.containerIdOf(g, at.id)
        val load = "${at.id}~cal~$t"
        add(Load(load, "${at.label}~calendar", loc, source = cal.source.objectQname), container)
        g = g.copy(loadSources = g.loadSources + (load to cal.source))
        val cols =
            listOfNotNull(
                cal.date to "_ttrp_d_$t",
                cal.sk?.takeIf { withSk }?.let { it to "_ttrp_sk_$t" },
                cal.workingDay?.takeIf { working }?.let {
                    it to
                        "_ttrp_w_$t"
                },
            )
        if (withSk && cal.sk == null) {
            diags += error(TtrpDiagnosticId.FN_002, "the calendar `${cal.entity}` declares no key attribute", loc)
            return null
        }
        val proj = "$load~cols"
        add(
            Project(
                proj,
                "${at.label}~calendar~cols",
                loc,
                columns =
                    cols.map {
                        ColumnRef(null, it.first, loc)
                    },
                aliases = cols.map { it.second },
            ),
            container,
        )
        edges(PortRef(load, PortNames.OUT) to PortRef(proj, PortNames.IN))
        if (!working) return PortRef(proj, PortNames.OUT)
        val wd = "$load~working"
        add(
            Filter(
                wd,
                "${at.label}~calendar~working",
                loc,
                eq(ColumnRef(null, "_ttrp_w_$t", loc), Literal(LiteralValue.Bool(true), loc), loc),
            ),
            container,
        )
        edges(PortRef(proj, PortNames.OUT) to PortRef(wd, PortNames.IN))
        return PortRef(wd, PortNames.OUT)
    }

    // ---- qualified arguments --------------------------------------------------------------------------------

    /** A column reference's identity for [bare]'s map: its qualifier and its name. */
    private fun key(r: ColumnRef) = "${r.port ?: ""}.${r.column}"

    /**
     * [refs] as names the rows entering [at]'s [port] carry. A bare name is itself — after a join, the left side's
     * column, as everywhere in TTR-P — but for `latest`'s bare `by:`, which reads the column of the name with the most
     * recent [JoinEntry] (S2.4e). A qualified reference (`cp.valid_from`) is computed first under a fresh
     * `_ttrp_a_` name in a calc spliced in before [at] (the emitter resolves the qualifier there, on the row it
     * names), so the lowering never mistakes it for the left side's column of the same name (review-119 B2). The
     * names by [key], and the port now feeding [at].
     */
    private fun bare(
        at: Node,
        refs: List<ColumnRef>,
        port: String,
    ): Pair<Map<String, String>, PortRef>? {
        val src = g.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(at.id, port) }?.from ?: return null
        val qualified = refs.filter { it.port != null }.distinctBy { key(it) }
        val names = HashMap<String, String>()
        refs.filter { it.port == null }.forEach { names[key(it)] = it.column }
        if (qualified.isEmpty()) return names to src
        val t = token(at.id)
        val calcId = "${at.id}~args"
        val assignments =
            qualified.mapIndexed { i, r ->
                val name = "_ttrp_a_${t}_$i"
                names[key(r)] = name
                Aggregation(name, r)
            }
        add(Calc(calcId, "${at.label}~args", at.location, assignments), GraphOps.containerIdOf(g, at.id))
        g =
            g.copy(
                edges =
                    g.edges.map {
                        if (it.to == PortRef(at.id, port) &&
                            it.from == src
                        ) {
                            it.copy(from = PortRef(calcId, PortNames.OUT))
                        } else {
                            it
                        }
                    },
            )
        edges(src to PortRef(calcId, PortNames.IN))
        return names to PortRef(calcId, PortNames.OUT)
    }

    // ---- graph edits ----------------------------------------------------------------------------------------

    private fun add(
        node: Node,
        container: String?,
    ) {
        g = GraphOps.addNode(g, node, container)
    }

    private fun edges(vararg pairs: Pair<PortRef, PortRef>) {
        g = GraphOps.addEdges(g, pairs.map { (from, to) -> Edge(from, to, EdgeKind.DATA) })
    }

    /** The DATA port feeding [nodeId]'s `in`. */
    private fun feed(nodeId: String): PortRef? =
        g.edges.firstOrNull { it.kind == EdgeKind.DATA && it.to == PortRef(nodeId, PortNames.IN) }?.from

    private fun retargetIn(
        nodeId: String,
        from: String,
        to: String,
    ) {
        g =
            g.copy(
                edges =
                    g.edges.map {
                        if (it.to ==
                            PortRef(nodeId, from)
                        ) {
                            it.copy(to = PortRef(nodeId, to))
                        } else {
                            it
                        }
                    },
            )
    }

    private fun badArgs(n: TimeSugar) {
        diags += error(TtrpDiagnosticId.FN_002, "`${n.kind}` cannot be lowered with these arguments", n.location)
    }

    private fun badCall(fn: FunctionCall) {
        diags +=
            error(
                TtrpDiagnosticId.FN_002,
                "`${fn.function.name}` is lowered over columns and bound values (`:as_of`) only",
                fn.location,
            )
    }

    private fun error(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
    ) = TtrpDiagnostic(id, Severity.ERROR, message, loc)

    companion object {
        /** The calendar attribute `working_days` counts (D-82; hartland `date_dim.working_day`). */
        const val WORKING_DAY = "working_day"

        private val CALENDAR_FUNCTIONS = setOf("working_days", "age")
        private val AGE = CatalogId("age")
        private val MAX = CatalogId("agg.max")
        private val COUNT = CatalogId("agg.count")
        private val COALESCE = CatalogId("fn.coalesce")
        private val CONCAT = CatalogId("op.concat")

        /** A node id as a column-name fragment (`n21~x` → `n21_x`). */
        private fun token(id: String) = id.replace(Regex("[^A-Za-z0-9_]"), "_")

        private fun side(
            port: String,
            column: String,
            loc: SourceLocation,
        ) = ColumnRef(port, column, loc)

        private fun eq(
            a: Expression,
            b: Expression,
            loc: SourceLocation,
        ) = call(CatalogId.EQ, a, b, loc)

        private fun call(
            fn: CatalogId,
            a: Expression,
            b: Expression,
            loc: SourceLocation,
        ) = FunctionCall(fn, listOf(a, b), loc)

        private fun and(
            parts: List<Expression>,
            loc: SourceLocation,
        ): Expression = parts.reduce { a, b -> call(CatalogId.AND, a, b, loc) }
    }
}
