// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.emit.polars

import org.tatrman.ttrp.emit.EmitDiagnosticId
import org.tatrman.ttrp.emit.TtrpEmitException
import org.tatrman.ttrp.emit.core.DisplayTypes
import org.tatrman.ttrp.expr.AggregateCall
import org.tatrman.ttrp.expr.Cast
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.expr.IsNull
import org.tatrman.ttrp.graph.capability.RejectsSupport
import org.tatrman.ttrp.graph.model.Aggregate
import org.tatrman.ttrp.graph.model.Calc
import org.tatrman.ttrp.graph.model.Display
import org.tatrman.ttrp.graph.model.Distinct
import org.tatrman.ttrp.graph.model.Filter
import org.tatrman.ttrp.graph.model.Join
import org.tatrman.ttrp.graph.model.JoinType
import org.tatrman.ttrp.graph.model.Limit
import org.tatrman.ttrp.graph.model.Load
import org.tatrman.ttrp.graph.model.Node
import org.tatrman.ttrp.graph.model.NodeExpressions
import org.tatrman.ttrp.graph.model.Project
import org.tatrman.ttrp.graph.model.Select
import org.tatrman.ttrp.graph.model.Sort
import org.tatrman.ttrp.graph.model.Store
import org.tatrman.ttrp.graph.model.Union
import org.tatrman.ttrp.resolve.ColumnType

/** How a Load node reads its input: a staged Arrow file, or a declared-schema CSV (D-c). */
sealed interface PolarsSource {
    /** [edge]: the name of the file in `staging/`, without its ending. */
    data class Staged(
        val edge: String,
    ) : PolarsSource

    data class Csv(
        val path: String,
        val schema: List<Pair<String, String>>,
    ) : PolarsSource
}

/**
 * One straight-line statement of a Polars island: its [varName] (from
 * [org.tatrman.ttrp.emit.core.SsaNames]), the graph [node], its input variable names in port
 * order, plus [source] (for Loads) / [sinkPath] (for Store/Display sinks).
 *
 * [copies] and [bare] keep the side of a column ([PolarsSides]): by the position of a join's input the columns that are
 * read later, each with the name of its copy, and the positions of the inputs whose copies end here. [suffix] is what a
 * join after a join adds to a name that both of its inputs have. A `union` puts its inputs together by the position of
 * their columns: [names] has, by the position of an input that names them in another way than the first one, each
 * column with the name that it has there. [judged] has the positions of the columns whose cast a guard before the step
 * has judged.
 */
data class PolarsStep(
    val varName: String,
    val node: Node,
    val inputVars: List<String> = emptyList(),
    val source: PolarsSource? = null,
    val sinkPath: String? = null,
    val copies: Map<Int, Map<String, String>> = emptyMap(),
    val bare: Set<Int> = emptySet(),
    val suffix: String? = null,
    val names: Map<Int, List<Pair<String, String>>> = emptyMap(),
    val judged: Set<Int> = emptySet(),
)

data class PolarsEmitResult(
    val text: String,
    val prelude: List<String>,
)

/**
 * One elaborated reject site's partition frames, by SSA var name (RJ-P5): the guard-input frame
 * (`in`), the guard's clean-output frame(s) (`processed` — the split's honest witness, counted
 * before any downstream row-dropping op), and the `rejects` frame. [PolarsIslandEmitter] renders a
 * `counts.json` writer from these so the eighth conform point has each engine's honest `in` count.
 */
data class PolarsPartition(
    val site: String,
    val inVar: String,
    val processedVars: List<String>,
    val rejectsVar: String,
)

/**
 * Emits a Polars island as a straight-line Python script — one statement per node, SSA names
 * carried as variable names, mirroring the canonical text (E-c γ). A generated inline prelude
 * (only the helpers the program needs) is prepended by [PreludeGenerator]; the script is
 * dependency-free beyond `polars` itself (F-c). [ofSql] says that the steps are those of an SQL text.
 */
class PolarsIslandEmitter(
    mdStaging: Map<org.tatrman.ttrp.ast.SourceLocation, org.tatrman.ttrp.graph.model.MdStageRef> = emptyMap(),
    bindings: String? = null,
    ofSql: Boolean = false,
) {
    private val expr = PolarsExprRenderer(mdStaging, bindings = bindings, ofSql = ofSql)
    private val ofRecipe = bindings != null

    companion object {
        /** What Polars calls a value that begins with a constant and has no name. */
        private const val LITERAL = "literal"

        /**
         * Write Arrow IPC at the oldest compat level so string columns are `large_string` (utf8),
         * not Polars' default `string_view` — the latter is a newer Arrow type the conform reader
         * (Arrow Java, [org.tatrman.ttrp.conform.ArrowIo]) can't read and that mismatches the PG/
         * pyarrow side's `utf8` in the Q9-1 schema fingerprint. Applied to every Arrow sink.
         */
        const val IPC_COMPAT = ", compat_level=pl.CompatLevel.oldest()"
    }

    fun emit(
        islandName: String,
        steps: List<PolarsStep>,
        rejects: RejectsSupport = RejectsSupport.NONE,
        partitions: List<PolarsPartition> = emptyList(),
    ): PolarsEmitResult {
        // A reject-elaborated island carries a guard project (one that computes a `_ttrp_v*` flag);
        // only then do downstream passthroughs drop those flags. A fail-fast island has none, so its
        // scripts stay byte-clean of `_ttrp_` (R-P3) — no defensive `exclude` is emitted.
        val hasGuard = steps.any { (it.node as? Project)?.let(::computesValidityFlag) == true }
        val statements = steps.map { statement(it, rejects, hasGuard) }
        // A recipe makes one script out of many steps, so it has the helpers that they call once, at its head.
        val prelude =
            PreludeGenerator().let { (if (ofRecipe) emptyList() else it.forCalls(statements)) + it.forSteps(steps) }
        val sb = StringBuilder()
        sb.append(PolarsHead.TEXT)
        if (prelude.isNotEmpty()) {
            sb.append("# --- ttrp prelude (generated; only helpers this program needs) ---\n")
            prelude.forEach { sb.append(it).append('\n') }
        }
        sb.append("# --- island: ").append(islandName).append(" ---\n")
        statements.forEach { sb.append(it).append('\n') }
        if (partitions.isNotEmpty()) sb.append(countsJson(partitions))
        return PolarsEmitResult(sb.toString().trimEnd('\n') + "\n", prelude)
    }

    /**
     * A run-time `counts.json` writer for the eighth conform point (RJ-P5): per site, the guard-input
     * frame's `.height` (`in`), the clean-output frame's height (`processed` — counted at the split,
     * before any downstream row-dropping op), and the `rejects` frame's height. The written file feeds
     * `PartitionCheck` — the independent witness the exported streams can't give.
     */
    private fun countsJson(partitions: List<PolarsPartition>): String {
        val entries =
            partitions.joinToString(",\n") { p ->
                val processed =
                    if (p.processedVars.isEmpty()) {
                        "0"
                    } else {
                        p.processedVars.joinToString(
                            " + ",
                        ) { "$it.height" }
                    }
                "    {\"site\": ${quote(p.site)}, \"in\": ${p.inVar}.height, " +
                    "\"processed\": $processed, \"rejects\": ${p.rejectsVar}.height}"
            }
        return buildString {
            append("# --- ttrp partition counts (RJ-P5 eighth conform point) ---\n")
            append("import json\n")
            append("_ttrp_counts = {\"sites\": [\n").append(entries).append("\n]}\n")
            append("with open(\"counts.json\", \"w\") as _ttrp_f:\n")
            append("    json.dump(_ttrp_counts, _ttrp_f, indent=2)\n")
        }
    }

    private fun statement(
        step: PolarsStep,
        rejects: RejectsSupport,
        hasGuard: Boolean,
    ): String {
        val v = step.varName
        val ins =
            step.inputVars.mapIndexed { i, input ->
                val names = step.names[i]?.joinToString(", ") { (own, first) -> "pl.col(${quote(own)})${named(first)}" }
                when {
                    names != null -> "$input.select([$names])"
                    i in step.bare -> "$input.select(pl.all().exclude(\"^${PolarsSides.COPY}.*\$\"))"
                    else -> input
                }
            }
        if (ins.isEmpty() && step.node is Project) {
            unsupported(step.node, "a SELECT without a FROM has no rows to read in Polars")
        }
        return when (val n = step.node) {
            is Load -> "$v = ${loadExpr(step)}"
            is Filter -> "$v = ${ins[0]}.filter(${expr.over(ins[0]).render(requirePred(n.predicate, n))})"
            is Project -> "$v = ${project(n, ins[0], rejects, hasGuard, step.judged)}"
            is Aggregate -> "$v = ${aggregate(n, ins[0])}"
            is Sort -> "$v = ${sort(n, ins[0])}"
            is Union -> "$v = ${PreludeGenerator.UNION}([${ins.joinToString(", ")}])"
            is Join -> "$v = ${join(n, ins, step)}"
            is Limit -> "$v = ${ins[0]}.head(${n.count ?: error("Limit needs a count")})"
            is Store -> "${ins[0]}.write_ipc(${quote(step.sinkPath ?: "staging/$v.arrow")}$IPC_COMPAT)"
            is Display -> displayStmt(n, ins[0], step.sinkPath)
            is Select, is Calc, is Distinct ->
                throw TtrpEmitException(
                    EmitDiagnosticId.SUGAR_REACHED_EMIT,
                    detail = "sugar node ${n::class.simpleName} '${n.label}' reached Polars emit",
                    location = n.location,
                )
            else ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "node ${n::class.simpleName} '${n.label}' has no Polars emit",
                    location = n.location,
                )
        }
    }

    private fun loadExpr(step: PolarsStep): String =
        when (val s = step.source) {
            is PolarsSource.Staged -> "pl.read_ipc(${quote("staging/${s.edge}.arrow")})"
            is PolarsSource.Csv -> {
                val schema = s.schema.joinToString(", ") { "${quote(it.first)}: ${csvDtype(it.second)}" }
                "pl.read_csv(${quote(s.path)}, schema={$schema})"
            }
            null ->
                throw TtrpEmitException(
                    EmitDiagnosticId.UNSUPPORTED_NODE,
                    detail = "Load '${step.node.label}' has no source binding",
                    location = step.node.location,
                )
        }

    /**
     * A [Project] statement. Three shapes reach here:
     *  - a bare **select** projection (`passthrough=false`, no aliases) → `.select([cols])`, Polars
     *    keeps each column's input name;
     *  - a named-computed **calc** (`passthrough=true`) → `.with_columns([expr.alias(name)])` add-
     *    semantics, keeping the input columns (the SQL `SELECT src.*, expr AS name` mirror);
     *  - a reject **guard** — a computed column carrying an `internal.*` validity call renders via
     *    [RejectGuardPolars] (the canonical mask); its `_ttrp_v*` flag stays (it drives the branch),
     *    while every other passthrough drops `_ttrp_v*` (never part of an OUT / rejects schema).
     */
    private fun project(
        n: Project,
        input: String,
        rejects: RejectsSupport,
        hasGuard: Boolean,
        judged: Set<Int>,
    ): String {
        val expr = expr.over(input)
        val computed =
            n.columns.mapIndexed { i, c ->
                val body =
                    when {
                        RejectGuardPolars.isInternal(c) ->
                            RejectGuardPolars.render(c as FunctionCall, expr::render, rejects) ?: expr.render(c)
                        // Behind its own guard a cast gives no value where the guard is wider than it is, and
                        // the run goes on (R-P3). Any other cast ends the run at a bad text.
                        i in judged && c is Cast ->
                            RejectGuardPolars.renderCleanCast(c, expr::render) ?: expr.render(c)
                        else -> expr.value(c)
                    }
                n.aliases.getOrNull(i)?.let { "$body.alias(${quote(it)})" } ?: body
            }
        if (!n.passthrough) {
            val names = n.columns.mapIndexed { i, c -> n.aliases.getOrNull(i) ?: PolarsSides.nameIn(c) ?: LITERAL }
            twice(names)?.let { name ->
                unsupported(
                    n,
                    "two columns of a result would have the name `$name` in Polars, where a value without a name has " +
                        "that of its first column or is called `$LITERAL`",
                    "give each a name of its own: SELECT order_id, order_id + 1 AS next_id",
                )
            }
            val constant = n.columns.none { c -> NodeExpressions.walk(c).any { it is ColumnRef } }
            if (constant) return constants(n, input, computed)
            return "$input.select([${computed.joinToString(", ")}])"
        }
        // calc add-semantics: keep the input columns, add/override the computed ones. A guard project
        // computes the `_ttrp_v*` flags itself (keep them — they drive the two branch filters); every
        // other passthrough in a guarded island drops them (contracts §1 — internal, never an output/
        // rejects column). A guard-free (fail-fast) island emits no `exclude` ⇒ stays `_ttrp_`-clean.
        val withColumns = "$input.with_columns([${computed.joinToString(", ")}])"
        val dropsFlags = hasGuard && !computesValidityFlag(n)
        return if (dropsFlags) "$withColumns.select(pl.all().exclude(\"^_ttrp_v[0-9]+\$\"))" else withColumns
    }

    /** Values that read no column: a `select` of them alone gives one row and not one for each row of the table. */
    private fun constants(
        n: Project,
        input: String,
        computed: List<String>,
    ): String {
        val names = n.columns.indices.map { quote(n.aliases.getOrNull(it) ?: LITERAL) }
        return "$input.with_columns([${computed.joinToString(", ")}]).select([${names.joinToString(", ")}])"
    }

    private fun named(name: String) = ".alias(${quote(name)})"

    private fun twice(names: List<String>): String? =
        names
            .filter { it != "*" }
            .groupingBy { it }
            .eachCount()
            .entries
            .firstOrNull { it.value > 1 }
            ?.key

    /** True if [n] computes at least one `_ttrp_v*` validity flag — i.e. it is a reject guard. */
    private fun computesValidityFlag(n: Project): Boolean =
        n.columns.indices.any { RejectGuardPolars.isValidityFlag(n.aliases.getOrNull(it) ?: "") }

    private fun aggregate(
        n: Aggregate,
        input: String,
    ): String {
        if (n.distinctAllColumns) return "$input.unique(maintain_order=True)"
        twice(n.groupBy + n.aggregations.map { it.name })?.let { name ->
            unsupported(
                n,
                "two columns of the groups would have the name `$name` in Polars, where a key keeps its name and an " +
                    "aggregate without one has that of its function",
                "give each a name of its own: SELECT SUM(amount) AS total",
            )
        }
        val keys =
            n.groupBy.joinToString(", ") { key ->
                val read = n.source(key).column
                if (read == key) quote(key) else "pl.col(${quote(read)}).alias(${quote(key)})"
            }
        val aggs =
            n.aggregations.joinToString(", ") { a ->
                "${expr.over(input, keys).value(a.value)}.alias(${quote(a.name)})"
            }
        return if (n.groupBy.isEmpty()) "$input.select([$aggs])" else "$input.group_by([$keys]).agg([$aggs])"
    }

    private fun sort(
        n: Sort,
        input: String,
    ): String {
        val parsed = n.keys.map { parseSortKey(it) }
        val by = parsed.joinToString(", ") { quote(it.first) }
        val desc =
            parsed.withIndex().joinToString(", ") { (i, key) ->
                if (key.second || i in n.descending) "True" else "False"
            }
        return "$input.sort(by=[$by], descending=[$desc], nulls_last=True)"
    }

    private fun parseSortKey(key: String): Pair<String, Boolean> {
        val t = key.trim()
        return when {
            t.endsWith(" desc", ignoreCase = true) -> t.dropLast(5).trim() to true
            t.endsWith(" asc", ignoreCase = true) -> t.dropLast(4).trim() to false
            else -> t to false
        }
    }

    private fun join(
        n: Join,
        ins: List<String>,
        step: PolarsStep,
    ): String {
        val (first, second) =
            ins.mapIndexed { i, input ->
                val made = step.copies[i].orEmpty().map { (c, name) -> "pl.col(${quote(c)}).alias(${quote(name)})" }
                if (made.isEmpty()) input else "$input.with_columns([${made.joinToString(", ")}])"
            }
        val suffix = step.suffix?.let { ", suffix=${quote(it)}" }.orEmpty()
        val how =
            when (n.type) {
                JoinType.INNER -> "inner"
                JoinType.LEFT -> "left"
                JoinType.RIGHT -> "right"
                JoinType.FULL -> "full"
                JoinType.SEMI -> "semi"
                JoinType.ANTI -> "anti"
                JoinType.CROSS -> "cross"
            }
        val on = n.on
        if (n.type == JoinType.CROSS) {
            if (on != null) {
                unsupported(
                    n,
                    "a CROSS JOIN has no condition, and TTR-SQL cannot write it without an ON",
                    "a JOIN with its ON, or every row with every row in the flow form: join(right: …, kind: cross)",
                )
            }
            return "$first.join($second, how=\"cross\"$suffix)"
        }
        if (on == null) withoutCondition(n)
        val equal = notIn(n, on)
        val (left, right) = equiKeys(n, equal ?: on)
        val leftOn = left.joinToString(", ") { quote(it) }
        val rightOn = right.joinToString(", ") { quote(it) }
        // Without a row on the right side `NOT IN` keeps every row; with an empty value there it keeps none.
        val kept =
            if (equal == null) {
                first
            } else {
                "$first.filter(pl.lit($second.height == 0) | " +
                    "(pl.lit($second[$rightOn].null_count() == 0) & pl.col($leftOn).is_not_null()))"
            }
        return "${PreludeGenerator.JOIN}($kept, $second, left_on=[$leftOn], right_on=[$rightOn], how=\"$how\"$suffix)"
    }

    /**
     * Of the condition of a `NOT IN (SELECT y …)`, that is `x = y OR x IS NULL OR y IS NULL`, the `x = y`; null for
     * every other join.
     */
    private fun notIn(
        n: Join,
        on: Expression,
    ): Expression? {
        if (n.type != JoinType.ANTI) return null

        fun parts(e: Expression): List<Expression> =
            if (e is FunctionCall && e.function.name == "or") e.args.flatMap(::parts) else listOf(e)
        val parts = parts(on)
        val equal = parts.firstOrNull() as? FunctionCall ?: return null
        val sides = equal.args.map { (it as? ColumnRef ?: return null).let { ref -> ref.port to ref.column } }
        val empty =
            parts.drop(1).map { part ->
                val ref = (part as? IsNull)?.takeIf { !it.negated }?.expr as? ColumnRef ?: return null
                ref.port to ref.column
            }
        return equal.takeIf { it.function.name == "eq" && sides.size == 2 && sides == empty }
    }

    private fun withoutCondition(n: Join): Nothing =
        if (n.onAllColumns) {
            unsupported(
                n,
                "INTERSECT and EXCEPT have no form in Polars",
                "join(right: …, kind: semi, on: left.id = right.id), or kind: anti, in the flow form",
            )
        } else if (n.type == JoinType.SEMI || n.type == JoinType.ANTI) {
            unsupported(
                n,
                "in Polars an IN (SELECT …) needs one column on each side, and EXISTS has no form",
                "x IN (SELECT y FROM …), with the values computed and named in a WITH before it",
            )
        } else {
            unsupported(
                n,
                "a join needs a condition in Polars",
                "add it, or for every row with every row: join(right: …, kind: cross) in the flow form",
            )
        }

    /** Extract equi-join key columns from a conjunction of `left.x = right.y` conditions. */
    private fun equiKeys(
        n: Join,
        on: Expression,
    ): Pair<List<String>, List<String>> {
        val left = mutableListOf<String>()
        val right = mutableListOf<String>()

        fun walk(e: Expression) {
            when {
                e is FunctionCall && e.function.name == "and" -> e.args.forEach { walk(it) }
                e is FunctionCall && e.function.name == "eq" -> {
                    val a = e.args[0] as? ColumnRef
                    val b = e.args[1] as? ColumnRef
                    if (a == null || b == null) unsupportedJoin(n)
                    if (a!!.port == b!!.port && (a.port == "left" || a.port == "right")) oneSided(n, a.port!!)
                    // Order by port: left.* → left_on, right.* → right_on.
                    if (a.port == "right" || b.port == "left") {
                        left += b.column
                        right += a.column
                    } else {
                        left += a.column
                        right += b.column
                    }
                }
                else -> unsupportedJoin(n)
            }
        }
        walk(on)
        return left to right
    }

    private fun oneSided(
        n: Join,
        side: String,
    ): Nothing =
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail =
                "Join '${n.label}' compares two columns of its $side side; a join in Polars compares a column of one " +
                    "side with a column of the other",
            location = n.location,
        )

    private fun unsupportedJoin(n: Join): Nothing =
        unsupported(n, "Join '${n.label}' has a non-equi ON condition; only equi-joins emit to Polars in v1")

    private fun unsupported(
        n: Node,
        detail: String,
        instead: String? = null,
    ): Nothing =
        throw TtrpEmitException(
            EmitDiagnosticId.UNSUPPORTED_NODE,
            detail = detail,
            location = n.location,
            suggestedAlternative = instead,
        )

    private fun displayStmt(
        n: Display,
        input: String,
        sinkPath: String?,
    ): String {
        val path = sinkPath ?: "out/${n.name}.arrow"
        val write = ".write_ipc(${quote(path)}$IPC_COMPAT)\nprint(f\"display ${n.name}: $path\")"
        val schema = n.schema ?: return input + write
        // An action display (grammar 0.14) writes exactly its row schema's columns, in schema order, each cast to
        // the schema column's type (DisplayTypes — so every source of one display writes the same Arrow schema): a
        // column the frame carries is cast, an absent `optional` one is a null of that type. A Polars frame has no
        // static columns at emit time, so a REQUIRED column the frame lacks (a row type the checker could not see
        // — TTRP-DSP-001 is reported at check time whenever it can) stops the island before it writes the file;
        // it is never NULL-filled. A number is rounded as a cast rounds it, and one that does not fit ends the run.
        val required = schema.columns.filterNot { it.optional }.map { quote(it.name) }
        val guard =
            if (required.isEmpty()) {
                ""
            } else {
                val message =
                    quote(
                        "TTRP-DSP-001: display ${n.name} (schema ${schema.qualifiedName}) is missing required " +
                            "column(s): ",
                    )
                "_ttrp_missing = [_c for _c in [${required.joinToString(", ")}] if _c not in $input.columns]\n" +
                    "if _ttrp_missing:\n" +
                    "    raise SystemExit($message + \", \".join(_ttrp_missing))\n"
            }
        val columns =
            schema.columns.joinToString(", ") { c ->
                val q = quote(c.name)
                val type = DisplayTypes.of(c)
                val dtype = DisplayTypes.polars(type)
                val cast =
                    if (type.isInteger || type.kind == ColumnType.Kind.DECIMAL) {
                        PreludeGenerator.toNumber("pl.col($q)", dtype, type.scale ?: 0)
                    } else {
                        "pl.col($q).cast($dtype)"
                    }
                if (c.optional) "($cast if $q in $input.columns else pl.lit(None, dtype=$dtype).alias($q))" else cast
            }
        return "$guard$input.select([$columns])$write"
    }

    private fun requirePred(
        pred: Expression?,
        n: Node,
    ): Expression {
        if (pred == null) {
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail = "Filter '${n.label}' has no predicate",
                location = n.location,
            )
        }
        // The rows that it filters are the groups already, so the script would ask over all of them together.
        NodeExpressions.walk(pred).firstOrNull { it is AggregateCall }?.let { call ->
            throw TtrpEmitException(
                EmitDiagnosticId.UNSUPPORTED_NODE,
                detail =
                    "a condition over groups reads an aggregate; in Polars it reads the aggregate's name: " +
                        "SELECT customer, COUNT(*) AS n … HAVING n > 1",
                location = call.location,
            )
        }
        return pred
    }

    /**
     * The `read_csv` dtype of a world-schema field. A decimal carries its declared precision/scale
     * (`{ type: decimal, length: 19, precision: 2 }` → `pl.Decimal(19, 2)`), else the toolchain default
     * ([ColumnType.DEFAULT_DECIMAL_PRECISION], [ColumnType.DEFAULT_DECIMAL_SCALE]) — Polars ≥ 1.42 rejects a
     * bare `pl.Decimal` ("Decimal without precision/scale set is not a valid Polars datatype").
     */
    private fun csvDtype(spelling: String): String {
        ColumnType.parse(spelling)?.takeIf { it.kind == ColumnType.Kind.DECIMAL }?.let {
            return "pl.Decimal(${it.precision}, ${it.scale})"
        }
        return when (spelling.substringBefore('(').trim().lowercase()) {
            "int", "integer", "bigint", "smallint", "tinyint", "long" -> "pl.Int64"
            "float", "double", "real" -> "pl.Float64"
            "bool", "boolean" -> "pl.Boolean"
            "date" -> "pl.Date"
            "timestamp", "datetime" -> "pl.Datetime(\"us\", \"UTC\")"
            else -> "pl.String"
        }
    }

    private fun quote(s: String): String = "\"${s.replace("\\", "\\\\").replace("\"", "\\\"")}\""
}
