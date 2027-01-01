// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.dialect.pandas

import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.ConfigEntry
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.sql.TtrSqlLoc
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.Literal
import org.tatrman.ttrp.expr.LiteralValue
import org.tatrman.ttrp.expr.catalog.FunctionCatalog
import org.tatrman.ttrp.parser.generated.TTRPandasParser as P

/**
 * Statement/SSA decomposition (C2-a-β): lowers a TTR-pandas method chain into canonical
 * TTR-P statements — the SAME AST canonical authoring emits, so `bare ≡ embedded ≡
 * canonical` graphs hold (6.3 KEY GATE). Assignment = SSA rebind (Q7-γ); the chain
 * receiver carries the left port of a `.join` (the C2-b-ii analogue for method chains);
 * the last value = the container default out (C2-c-ii). It is the value of a container's only output; where there
 * are several, each has its value by name and the text ends with one of these names. Roster 1:1: select→project,
 * calc→calc, filter→filter, join→join, aggregate→aggregate, sort→sort, union→union,
 * limit→limit, load→load, store→store, display→display.
 */
class TtrPandasDecomposer(
    private val loc: TtrSqlLoc,
    catalog: FunctionCatalog,
    /** The text runs as a statement made from its graph: see [TtrPandas.decompose]. */
    private val compiled: Boolean = false,
) {
    private val exprFolder = TtrPandasExpr(loc, catalog)
    private val pre = mutableListOf<Statement>()
    private val cteNames = mutableSetOf<String>()
    private val derived = LinkedHashMap<String, SourceLocation>()
    private var synth = 0
    private val lost = mutableListOf<Pair<TtrpDiagnosticId, SourceLocation>>()

    /** The names that the chain at hand reads, and by its name what a statement was made from, all the way back. */
    private val read = mutableSetOf<String>()
    private val madeFrom = mutableMapOf<String, Set<String>>()

    data class Result(
        val statements: List<Statement>,
        /** Each receiver, right side and part of a union that is no value of the text, with its first place. */
        val derivedInPorts: Map<String, SourceLocation>,
        /** Where the statements hold less than the text: a key that is no column, an order that a graph has not. */
        val lost: List<Pair<TtrpDiagnosticId, SourceLocation>> = emptyList(),
        /** Why the last value is no output's, and where it stands. */
        val noOutput: Pair<String, SourceLocation>? = null,
    )

    fun decompose(
        program: P.FragmentProgramContext,
        outPorts: List<String>,
    ): Result {
        val out = mutableListOf<Statement>()
        for (stmt in program.statement()) {
            val name = stmt.target.text
            val chain = decomposeChain(stmt.chain())
            madeFrom[name] = sources()
            out += drainPre()
            out += Assignment(name, loc.of(stmt), chain, loc.of(stmt))
            cteNames += name
        }
        val last = program.finalValue()
        val at = loc.of(last)
        val finalChain = decomposeChain(last.chain())
        out += drainPre()
        val only = outPorts.singleOrNull()
        var noOutput: String? = null
        when {
            outPorts.isEmpty() -> out += ChainStmt(finalChain, at)
            only == null ->
                if (last.text !in outPorts || last.text !in madeFrom) {
                    noOutput = "give each of ${outPorts.joinToString { "`$it`" }} its value by name and end with a name"
                }
            only in madeFrom && only !in sources() ->
                noOutput = "`$only` has a value by name, and the last value would take its place"
            else -> out += Assignment(only, at, finalChain, at)
        }
        return Result(out, derived.toMap(), lost.toList(), noOutput?.let { it to at })
    }

    /** What the chain at hand was made from: the names that it reads, and theirs. */
    private fun sources(): Set<String> = (read + read.flatMap { madeFrom[it].orEmpty() }).also { read.clear() }

    private fun decomposeChain(chain: P.ChainContext): Chain {
        val elems = mutableListOf<ChainElem>()
        elems += head(chain.head())
        for (mc in chain.methodCall()) elems += methodCall(mc)
        return Chain(elems, loc.of(chain))
    }

    private fun head(h: P.HeadContext): ChainElem {
        h.loadCall()?.let { return loadCall(it) }
        val ref = h.ref()!!
        val name = ref.IDENT().joinToString(".") { it.text }
        return if (name.contains(".") && !isCte(name)) {
            loadOf(name, loc.of(ref))
        } else {
            // a bare receiver is an in-port ref (the bare wrapper synthesizes it, T6.3.3)
            noteExternal(name, loc.of(ref))
            dref(name, loc.of(ref))
        }
    }

    /** A bare name used as a node reference (chain head, join `right:`, union arm) is an external in-port. */
    private fun noteExternal(
        name: String,
        at: SourceLocation,
    ) {
        read += name
        if (name !in cteNames && !name.contains(".")) derived.putIfAbsent(name, at)
    }

    private fun methodCall(mc: P.MethodCallContext): ChainElem {
        val name = methodName(mc)
        val args = mc.argList()?.arg().orEmpty()
        val at = loc.of(mc)
        noteUnread(name, args)
        return when (name) {
            "select" -> opCall("project", positionalExprs(args).map { arg(null, it, at) }, null, at)
            "calc" -> opCall("calc", emptyList(), ConfigBlock(namedAssignEntries(args), at), at)
            "filter" -> opCall("filter", listOf(arg(null, firstExpr(args, at), at)), null, at)
            "join" -> joinCall(args, at)
            "aggregate" -> opCall("aggregate", emptyList(), ConfigBlock(aggregateEntries(args), at), at)
            "sort" -> opCall("sort", sortKeys(args, at), null, at)
            "union" -> opCall("union", unionRefs(args, at), null, at)
            "limit" -> opCall("limit", listOf(arg(null, firstExpr(args, at), at)), null, at)
            "load" -> loadArgs(args, at)
            "store" -> opCall("store", listOf(arg(null, firstExpr(args, at), at)), null, at)
            "display" -> opCall("display", listOf(arg(null, firstExpr(args, at), at)), null, at)
            else ->
                opCall(
                    name,
                    positionalExprs(args).map {
                        arg(null, it, at)
                    },
                    null,
                    at,
                ) // out-of-roster (scanner already named it)
        }
    }

    /** The arguments that the method [name] does not read; a sort says it of its own ([sortKeys]). */
    private fun noteUnread(
        name: String,
        args: List<P.ArgContext>,
    ) {
        val first = args.firstOrNull { it.name == null }
        val read: (P.ArgContext) -> Boolean =
            when (name) {
                "select" -> { a -> a.name == null }
                "calc", "aggregate" -> { a -> a.name != null }
                "filter", "limit", "store", "display" -> { a -> a === first }
                "join" -> { a -> a.name?.text in setOf("right", "on", "type") }
                "load" -> { a -> a === first || a.name?.text == "schema" }
                else -> return
            }
        args.filterNot(read).forEach { lost += TtrpDiagnosticId.PD_010 to loc.of(it) }
    }

    private fun joinCall(
        args: List<P.ArgContext>,
        at: SourceLocation,
    ): ChainElem {
        val out = mutableListOf<Arg>()
        for (a in args) {
            val n = a.name?.text ?: continue
            when (n) {
                "right" -> out += arg("right", refOrChain(a, at), at)
                "on" -> out += arg("on", exprFolder.fold(a.expr()), at)
                "type" -> {
                    val type = exprFolder.fold(a.expr())
                    // The graph takes a word that it does not know for an inner join.
                    val word = (type as? ColumnRef)?.column?.lowercase()
                    if (word !in JOINS) lost += TtrpDiagnosticId.PD_010 to loc.of(a)
                    out += arg("type", type, at)
                }
            }
        }
        // left is the chain receiver (prev) — GraphBuilder's join uses prev when no `left:` arg.
        return opCall("join", out, null, at)
    }

    private fun loadArgs(
        args: List<P.ArgContext>,
        at: SourceLocation,
    ): ChainElem {
        val out = mutableListOf<Arg>()
        for (a in args) {
            if (a.name?.text == "schema") {
                out += arg("schema", exprFolder.fold(a.expr()), at)
            } else if (a.name == null) {
                out += arg(null, table(a), at)
            }
        }
        return opCall("load", out, null, at)
    }

    private fun loadCall(lc: P.LoadCallContext): ChainElem {
        val args = lc.argList()?.arg().orEmpty()
        noteUnread("load", args)
        return loadArgs(args, loc.of(lc))
    }

    // ---- arg helpers ----

    private fun positionalExprs(args: List<P.ArgContext>): List<Expression> =
        args.filter { it.name == null }.map { exprFolder.fold(it.expr()) }

    /** The value of a method that takes one. A call that has none, or only a named one, is told. */
    private fun firstExpr(
        args: List<P.ArgContext>,
        at: SourceLocation,
    ): Expression {
        val given = args.firstOrNull { it.name == null } ?: args.firstOrNull()
        if (given == null) lost += TtrpDiagnosticId.PD_010 to at
        return given?.let { exprFolder.fold(it.expr()) } ?: Literal(LiteralValue.Null, at)
    }

    private fun namedAssignEntries(args: List<P.ArgContext>): List<ConfigEntry> =
        args.filter { it.name != null }.map { AssignEntry(it.name.text, exprFolder.fold(it.expr()), loc.of(it)) }

    private fun aggregateEntries(args: List<P.ArgContext>): List<ConfigEntry> {
        val entries = mutableListOf<ConfigEntry>()
        val byKeys = mutableListOf<ColumnRef>()
        for (a in args) {
            when (a.name?.text) {
                "by" -> keyColumn(a)?.let { byKeys += it }
                null -> Unit
                else -> entries += AssignEntry(a.name.text, exprFolder.fold(a.expr()), loc.of(a))
            }
        }
        val out = mutableListOf<ConfigEntry>()
        if (byKeys.isNotEmpty()) {
            val sources = byKeys.filter { it.port != null }.associateBy { it.column }
            out += GroupByEntry(byKeys.map { it.column }, loc.of(args.first()), sources)
        }
        out += entries
        return out
    }

    private fun keyColumn(a: P.ArgContext): ColumnRef? {
        val column = exprFolder.fold(a.expr()) as? ColumnRef
        if (column == null) lost += TtrpDiagnosticId.PD_011 to loc.of(a.expr())
        return column
    }

    /** The keys of a `.sort`; in a recipe each has the `dir:` that follows it. `nulls: last` is what happens anyway. */
    private fun sortKeys(
        args: List<P.ArgContext>,
        at: SourceLocation,
    ): List<Arg> {
        val keys = mutableListOf<ExprArg>()
        for (a in args) {
            if (a.name == null || a.name.text == "by") {
                val key = keyColumn(a) ?: continue
                keys += ExprArg(if (compiled || key.port != null) key else ColumnRef(null, key.column, at), at)
                continue
            }
            val word = (exprFolder.fold(a.expr()) as? ColumnRef)?.takeIf { it.port == null }?.column
            when {
                keys.isEmpty() -> lost += TtrpDiagnosticId.PD_012 to loc.of(a)
                a.name.text == "dir" && word == "desc" ->
                    if (compiled) keys[keys.lastIndex] = keys.last().copy(descending = true)
                a.name.text == "dir" && word == "asc" -> Unit
                a.name.text == "nulls" && word == "last" -> Unit
                else -> lost += TtrpDiagnosticId.PD_012 to loc.of(a)
            }
        }
        return keys.map { Arg(null, it, at) }
    }

    private fun unionRefs(
        args: List<P.ArgContext>,
        at: SourceLocation,
    ): List<Arg> = args.map { arg(null, refOrChain(it, at), at) }

    /** A ref arg (or a nested chain source materialised to a synth name). */
    private fun refOrChain(
        a: P.ArgContext,
        at: SourceLocation,
    ): Expression {
        val chainArg = unwrapChainArg(a.expr())
        if (chainArg != null) {
            val name = synthName()
            pre += Assignment(name, at, decomposeChainArg(chainArg), at)
            return ColumnRef(null, name, at)
        }
        val folded = table(a)
        // join right / union arm
        if (folded is ColumnRef && folded.port == null) noteExternal(folded.column, loc.of(a.expr()))
        return folded
    }

    /** The table that [a] names, with each part of its name. A column has two at most, its side and its own. */
    private fun table(a: P.ArgContext): Expression {
        val folded = exprFolder.fold(a.expr())
        if (folded !is ColumnRef) return folded
        val name = a.expr().text.trim('(', ')')
        val before = name.substringBeforeLast('.', "")
        return folded.copy(port = before.ifEmpty { null })
    }

    private fun decomposeChainArg(ca: P.ChainArgContext): Chain {
        val elems = mutableListOf<ChainElem>()
        ca.loadCall()?.let { elems += loadCall(it) }
        ca.ref()?.let { elems += dref(it.IDENT().joinToString(".") { p -> p.text }, loc.of(it)) }
        for (mc in ca.methodCall()) elems += methodCall(mc)
        return Chain(elems, loc.of(ca))
    }

    private fun unwrapChainArg(expr: P.ExprContext): P.ChainArgContext? {
        val or = expr.orExpr()
        if (or.andExpr().size != 1) return null
        val and = or.andExpr(0)
        if (and.notExpr().size != 1) return null
        val not = and.notExpr(0)
        if (not.NOT() != null) return null
        val pred = not.predicate() as? P.BarePredicateContext ?: return null
        val add = pred.addExpr()
        if (add.mulExpr().size != 1) return null
        val mul = add.mulExpr(0)
        if (mul.unaryExpr().size != 1) return null
        val un = mul.unaryExpr(0)
        if (un.MINUS() != null) return null
        return (un.primary() as? P.ChainPrimaryContext)?.chainArg()
    }

    // ---- canonical AST builders ----

    private fun methodName(mc: P.MethodCallContext): String {
        val m = mc.method()
        return m.bad?.text ?: m.text.lowercase()
    }

    private fun isCte(name: String): Boolean = name in cteNames

    private fun synthName(): String = "_p${synth++}"

    private fun drainPre(): List<Statement> {
        val p = pre.toList()
        pre.clear()
        return p
    }

    private fun opCall(
        name: String,
        args: List<Arg>,
        config: ConfigBlock?,
        at: SourceLocation,
    ): OpCall = OpCall(name, args, config, at)

    private fun dref(
        name: String,
        at: SourceLocation,
    ): DottedRef = DottedRef(name.split("."), at)

    private fun loadOf(
        qname: String,
        at: SourceLocation,
    ): OpCall {
        val parts = qname.split(".")
        val ref = ColumnRef(parts.dropLast(1).joinToString(".").ifEmpty { null }, parts.last(), at)
        return opCall("load", listOf(arg(null, ref, at)), null, at)
    }

    private fun arg(
        name: String?,
        expr: Expression,
        at: SourceLocation,
    ): Arg = Arg(name, ExprArg(expr, at), at)

    private companion object {
        val JOINS = setOf("inner", "left", "right", "full", "cross", "semi", "anti")
    }
}
