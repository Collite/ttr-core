// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.recipe

import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainElem
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.SharedContext
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.expr.CatalogId
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.Expression
import org.tatrman.ttrp.expr.FunctionCall
import org.tatrman.ttrp.parser.generated.TTRSqlLexer
import org.tatrman.ttrp.resolve.BOUND_TO_EXPRESSION
import org.tatrman.ttrp.resolve.ModelIndex

/**
 * A shared context, `query <name> per <column>`, read as the ordinary context it stands for: the candidates joined to the
 * one entity that is bound to the query, on the entity's key. The inner join is what keeps the read inside the candidates.
 * Its rows carry the recipe's key and the entity's attributes. The entity's key is what the context is per.
 *
 * A given context, `given schema <schema>`, and an LLM call get their `out` port here.
 *
 * Runs where a program is resolved, before [LdForms]; the parsed document keeps the author's form.
 */
object ContextForms {
    data class Result(
        val document: TtrpDocument,
        val diagnostics: List<TtrpDiagnostic>,
    )

    fun desugar(
        doc: TtrpDocument,
        index: ModelIndex?,
    ): Result {
        val found = mutableListOf<TtrpDiagnostic>()
        val statements =
            doc.statements.map { s ->
                if (s !is RecipeDecl || index == null) return@map s
                s.copy(
                    members =
                        s.members.map { m ->
                            when (val form = (m as? RoleContainer)?.form) {
                                is IslandForm.SharedQuery -> One(s, m, form, doc, index, found).read() ?: m
                                is IslandForm.Given -> given(m, form, found)
                                is IslandForm.Llm ->
                                    if (m.ports.any { it.kind == PortKind.OUT }) {
                                        m
                                    } else {
                                        m.copy(ports = m.ports + PortDecl(PortKind.OUT, ROWS, form.location))
                                    }
                                else -> m
                            }
                        },
                )
            }
        return Result(doc.copy(statements = statements), found)
    }

    /** A given context has one `out` port, `rows` unless it is named, and nothing else. */
    private fun given(
        role: RoleContainer,
        form: IslandForm.Given,
        found: MutableList<TtrpDiagnostic>,
    ): RoleContainer {
        fun fail(message: String) {
            found += TtrpDiagnostic(TtrpDiagnosticId.REC_106, Severity.ERROR, message, form.location)
        }
        val (outs, reads) = role.ports.partition { it.kind == PortKind.OUT }
        if (reads.isNotEmpty()) {
            val names = reads.joinToString(", ") { "`${it.name}`" }
            fail("the given context `${role.name}` reads nothing, and it is written to read $names")
        }
        if (role.body != null) {
            fail("the given context `${role.name}` is handed to the recipe and has no text of its own")
        }
        return role.copy(ports = outs.ifEmpty { listOf(PortDecl(PortKind.OUT, ROWS, form.location)) }, body = null)
    }

    private const val ROWS = "rows"

    private class One(
        private val recipe: RecipeDecl,
        private val role: RoleContainer,
        private val form: IslandForm.SharedQuery,
        private val doc: TtrpDocument,
        private val index: ModelIndex,
        private val found: MutableList<TtrpDiagnostic>,
    ) {
        private val at = form.location

        fun read(): RoleContainer? {
            val engine = RecipeContainers.decisionEngine(recipe) ?: return null
            val candidates =
                recipe.candidates
                    .firstOrNull()
                    ?.ports
                    ?.firstOrNull { it.kind == PortKind.OUT }
                    ?.name ?: return null
            if (role.body !=
                null
            ) {
                return fail("`${role.name}` reads the query `${form.query}` and has no text of its own")
            }
            val ins = role.ports.filter { it.kind == PortKind.IN }
            if (ins.any { it.name != candidates } || ins.size > 1) {
                return fail("`${role.name}` is read for the candidates: its one `in` port is `$candidates`")
            }
            val out = role.ports.firstOrNull { it.kind == PortKind.OUT }?.name ?: ROWS
            val entity = entity() ?: return null
            val name = entity.qname.name.substringAfterLast('.')
            val per = per(entity) ?: return null
            // Its rows carry the recipe's key, so another column of that name would be there twice.
            val key = recipe.key.map { it.parts.last() }
            entity.attributes
                .map { it.qname.name.substringAfterLast('.') }
                .firstOrNull { a ->
                    key.any { it.equals(a, ignoreCase = true) } && per.none { (k, column) -> k == a && k == column }
                }?.let {
                    return fail(
                        "`$it` of `$name` has the name of the recipe's key, which its rows carry too; name it otherwise",
                    )
                }
            return role.copy(
                ports = listOf(PortDecl(PortKind.IN, candidates, at), PortDecl(PortKind.OUT, out, at)),
                form = IslandForm.Target(engine.copy(location = at), at),
                body = body(entity, per, candidates, out),
                shared = SharedContext(form.query, name, per, at),
            )
        }

        private fun entity(): Entity? {
            index.sharedQueryNames[form.query]?.let { written ->
                val packages = written.distinct()
                if (packages.size == 1) {
                    return fail(
                        "`${form.query}` is written ${written.size} times in the package `${packages.single()}`; keep one",
                        hint = null,
                    )
                }
                return fail(
                    "`${form.query}` is a query of more than one package, ${packages.joinToString(
                        " and ",
                    ) { "`$it`" }}; " +
                        "give one of them another name",
                    hint = null,
                )
            }
            val query =
                index
                    .objectsInScope(ModelIndex.importsOf(doc))
                    .filterIsInstance<Query>()
                    .firstOrNull { it.qname.name == form.query }
                    ?: return fail("no query of the imports is named `${form.query}`")
            parameterOf(query, mutableSetOf())?.let {
                return fail(
                    "the query `${form.query}` has the parameter `$it`; a shared query has none, for no recipe could fill it",
                )
            }
            val described = index.entitiesOver(query)
            if (described.size == 1) return described.single()
            if (described.isEmpty()) index.bindingErrorOver(query)?.let { return fail(it, hint = null) }
            return fail(
                "a shared context is a query that one entity describes; `${form.query}` has " +
                    if (described.isEmpty()) {
                        "no entity bound to it"
                    } else {
                        described.map { "`${it.qname.name}`" }.sorted().joinToString(" and ")
                    },
            )
        }

        /** A parameter of [query], or of a query behind an entity it reads. */
        private fun parameterOf(
            query: Query,
            seen: MutableSet<Query>,
        ): String? {
            if (!seen.add(query)) return null
            query.parameters.firstOrNull()?.let { return it.name }
            val lexer = TTRSqlLexer(CharStreams.fromString(query.sourceText)).apply { removeErrorListeners() }
            val tokens = lexer.allTokens.filter { it.channel == Token.DEFAULT_CHANNEL }
            tokens.firstOrNull { it.type == TTRSqlLexer.PARAM_REF }?.let { return it.text.drop(1) }
            val before = setOf(TTRSqlLexer.FROM, TTRSqlLexer.JOIN, TTRSqlLexer.COMMA, TTRSqlLexer.DOT)
            val pairs = tokens.zipWithNext().filter { (a, _) -> a.type in before }
            val read = pairs.map { (_, name) -> name.text.trim('"') }.toSet()
            return index.objectsByQname.values
                .filterIsInstance<Entity>()
                .filter { e -> read.any { it.equals(e.qname.name, ignoreCase = true) } }
                .firstNotNullOfOrNull { e -> (index.bindingTarget(e) as? Query)?.let { parameterOf(it, seen) } }
        }

        /** The entity's key columns in its own order, each with the candidates' column it is bound to. */
        private fun per(entity: Entity): List<Pair<String, String>>? {
            entity.attributes.firstOrNull { it.isKey && index.isExpression(it) }?.let {
                return fail(
                    "the key `${it.qname.name.substringAfterLast('.')}` of `${entity.qname.name}` " +
                        BOUND_TO_EXPRESSION,
                )
            }
            val keys = entity.attributes.filter { it.isKey }.map { it.qname.name.substringAfterLast('.') }
            val list = keys.joinToString(", ") { "`$it`" }
            if (keys.isEmpty()) return fail("`${entity.qname.name}` has no key, so `${form.query}` is per nothing")
            if (form.per.isEmpty()) {
                return fail(
                    "`${form.query}` is per $list; bind it: `per <column of the candidates>`",
                )
            }
            val single = form.per.singleOrNull()?.takeIf { it.key == null }
            if (single != null) {
                if (keys.size == 1) return listOf(keys.single() to single.column)
                return fail("`${form.query}` is per $list; bind each of them by name")
            }
            form.per.firstOrNull { it.key !in keys }?.let {
                return fail("`${form.query}` is per $list, not per `${it.key}`")
            }
            form.per.groupBy { it.key }.values.firstOrNull { it.size > 1 }?.let {
                return fail("`${it.first().key}` is bound twice")
            }
            return keys.map { k ->
                k to (form.per.firstOrNull { it.key == k }?.column ?: return fail("`${form.query}` is also per `$k`"))
            }
        }

        /**
         * `c = orders -> calc { customer = buyer } -> select(order_number, customer)` ·
         * `q = load(er.entity.overdue_invoice)` ·
         * `c -> join(right: q, on: left.customer = right.customer) -> select(order_number, …) -> rows`
         */
        private fun body(
            entity: Entity,
            per: List<Pair<String, String>>,
            candidates: String,
            out: String,
        ): FlowBody {
            val key = recipe.key.map { it.parts.last() }
            // The candidates' side takes the name of the entity's key, so that the join has it once.
            val left = "_shared_${role.name}_c"
            val right = "_shared_${role.name}_q"
            val attributes =
                entity.attributes
                    .filterNot(index::isExpression)
                    .map { it.qname.name.substringAfterLast('.') }
                    .filter { it !in key }
            val on =
                per
                    .map { (k, _) -> call("op.eq", column("left", k), column("right", k)) }
                    .reduce { a, b -> call("op.and", a, b) }
            val renamed = per.filter { (k, c) -> k != c }.map { (k, c) -> AssignEntry(k, column(null, c), at) }
            val calc = renamed.takeIf { it.isNotEmpty() }?.let { OpCall("calc", emptyList(), ConfigBlock(it, at), at) }
            return FlowBody(
                listOf(
                    assign(
                        left,
                        *listOfNotNull(
                            DottedRef(listOf(candidates), at),
                            calc,
                            select(key + per.map { it.first }),
                        ).toTypedArray(),
                    ),
                    assign(
                        right,
                        op("load", Arg(null, ExprArg(column("er.entity", entity.qname.name), at), at)),
                    ),
                    ChainStmt(
                        Chain(
                            listOf(
                                DottedRef(listOf(left), at),
                                op(
                                    "join",
                                    Arg("right", ExprArg(column(null, right), at), at),
                                    Arg("type", ExprArg(column(null, "inner"), at), at),
                                    Arg("on", ExprArg(on, at), at),
                                ),
                                select(key + attributes),
                                DottedRef(listOf(out), at),
                            ),
                            at,
                        ),
                        at,
                    ),
                ),
                at,
            )
        }

        private fun assign(
            name: String,
            vararg elements: ChainElem,
        ) = Assignment(name, at, Chain(elements.toList(), at), at)

        private fun op(
            name: String,
            vararg args: Arg,
        ) = OpCall(name, args.toList(), null, at)

        private fun select(columns: List<String>) =
            op("select", *columns.distinct().map { Arg(null, ExprArg(column(null, it), at), at) }.toTypedArray())

        private fun column(
            port: String?,
            name: String,
        ) = ColumnRef(port, name, at)

        private fun call(
            function: String,
            vararg args: Expression,
        ): Expression = FunctionCall(CatalogId(function), args.toList(), at)

        private fun fail(
            message: String,
            hint: String? = TtrpDiagnosticId.REC_105.suggestedAlternative,
        ): Nothing? {
            found += TtrpDiagnostic(TtrpDiagnosticId.REC_105, Severity.ERROR, message, at, hint)
            return null
        }
    }
}
