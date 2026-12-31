// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.Chain
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ChainToPort
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.CubeletLhs
import org.tatrman.ttrp.ast.CubeletStmt
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.b.TtrbNames
import org.tatrman.ttrp.dialect.b.TtrbSkin
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.recipe.RecipeContainers

/**
 * What a text calls a table: a variable, an input, or a port of one (`b.true`). Any other name is refused where it
 * stands. The graph would leave its rows out without a word, or an emitter would end in an error that does not say
 * which table is missing.
 *
 * A full name such as `er.entity.order` is no variable, also where one is called `order`: that is another table.
 */
class TableNames private constructor(
    /** Every container and part of a recipe, with its outputs; null where they are not known here. */
    private val containers: Map<String, List<String>?>,
    /** Those of [containers] that a recipe has. No arrow leads to one: it takes rows by the name of its input. */
    private val parts: Set<String>,
) {
    private val found = mutableListOf<TtrpDiagnostic>()

    /** The names of one container's text, or of the program's level where [container] is null. */
    private inner class Text(
        private val container: ContainerDecl?,
    ) {
        /** Name to outputs; null where they are not known here. */
        private val tables = HashMap<String, List<String>?>()
        private val inputs = container?.ports.orEmpty().filter { it.kind == PortKind.IN }
        private val ends = container?.let { outputsOf(it) }.orEmpty().toSet()

        init {
            inputs.forEach { tables[it.name] = emptyList() }
        }

        fun read(statement: Statement) {
            val stmt = (statement as? ChainStmt)?.let { ChainToPort.asAssignment(it, ends) } ?: statement
            when (stmt) {
                is Assignment -> tables[stmt.target] = read(stmt.chain)
                is ChainStmt -> read(stmt.chain)
                is CubeletStmt -> (stmt.lhs as? CubeletLhs.Name)?.let { tables[it.name] = null }
                else -> Unit
            }
        }

        /** Reads [chain] and gives the outputs of its last step. */
        private fun read(chain: Chain): List<String>? {
            var outputs: List<String>? = null
            for ((i, step) in chain.elements.withIndex()) {
                when (step) {
                    is OpCall -> {
                        tablesOf(step, isFirst = i == 0)
                        outputs = outputsOf(step)
                    }
                    is DottedRef -> {
                        if (i == 0) start(step) else end(step)
                        outputs = known(step.parts.first())
                    }
                }
            }
            return outputs
        }

        private fun isKnown(name: String): Boolean = name in tables || (container == null && name in containers)

        private fun known(name: String): List<String>? = if (name in tables) tables[name] else containers[name]

        /** Reads the table at the start of a chain, or before a `switch`. */
        fun start(ref: DottedRef) {
            // The program's level names the ports of its containers, and other checks look at those. The signal of an
            // error is no table, and goes on by an arrow alone.
            if (isKnown(ref.parts.first()) && (container == null || ref.parts.getOrNull(1) == ERR)) return
            table(ref.parts.joinToString("."), ref.location)
        }

        /**
         * What stands after an arrow without brackets: an output of the container, or at the program's level a port of
         * one. An arrow gives nothing a name, so any other name would take the rows nowhere.
         */
        private fun end(ref: DottedRef) {
            val name = ref.parts.joinToString(".")
            val isWired = if (container == null) ref.parts.first() in containers else name in ends
            if (isWired) return
            if (name in OPERATIONS) {
                refuse("`$name` stands here without its brackets", ref.location, "write `$name(…)`")
                return
            }
            val outputs = if (ends.isEmpty()) null else "its outputs are ${listed(ends)}"
            val other = name.substringBefore('.')
            val naming =
                when {
                    '.' !in name -> "to name a value, begin with it: `$name = …`"
                    container == null || ends.isEmpty() || other !in containers || other in parts -> null
                    else -> "beside the containers write `${container.name}.${ends.first()} -> $name`"
                }
            val where = container?.let { "output of `${it.name}`" } ?: "container here"
            val way = listOfNotNull(outputs, naming).joinToString("; ").ifEmpty { null }
            refuse("`$name` is no $where", ref.location, way)
        }

        /** The tables that [op] has in its brackets. */
        private fun tablesOf(
            op: OpCall,
            isFirst: Boolean,
        ) {
            when (op.name) {
                "load", "values" -> Unit
                // The value of a sink is its own name.
                "store", "display" -> Unit
                "join" -> {
                    side(op, "left", needed = isFirst)
                    side(op, "right", needed = true)
                }
                "union", "intersect", "except" -> op.args.filter { it.name in OPERANDS }.forEach { table(it) }
                else -> {
                    if (!isFirst) return
                    val first = op.args.firstOrNull { it.name == null }
                    if (first?.let { nameOf(it) } != null) {
                        table(first)
                    } else if (op.name in READS_ONE) {
                        missing(op, "table to read")
                    }
                }
            }
        }

        private fun side(
            op: OpCall,
            side: String,
            needed: Boolean,
        ) {
            val arg = op.args.firstOrNull { it.name == side }
            when {
                arg?.let { nameOf(it) } != null -> table(arg)
                needed -> missing(op, "$side table")
            }
        }

        private fun table(arg: Arg) {
            nameOf(arg)?.let { table(it, arg.location) }
        }

        private fun table(
            name: String,
            at: SourceLocation,
        ) {
            val first = name.substringBefore('.')
            val port = name.substringAfter('.', "")
            if (isKnown(first)) {
                val outputs = known(first)
                if (port.isEmpty() || outputs == null || port in outputs) return
                val way = if (outputs.isEmpty()) null else "its outputs are ${listed(outputs)}"
                refuse("`$first` has no output `$port`", at, way)
                return
            }
            when {
                TtrbNames.isMade(name) ->
                    refuse("no sentence before this one gives a table", at, "begin with a sentence that loads one")
                // Only its own inputs bring the rows of another container in.
                first in containers ->
                    refuse("`$name` is another container", at, "take its rows in through an input: `in $first`")
                port.isNotEmpty() -> refuse("`$name` is not loaded here", at, loadFirst(name))
                container == null ->
                    refuse("`$name` is no variable and no container here", at, "load the table under this name")
                else ->
                    refuse(
                        "`$name` is no variable and no input here",
                        at,
                        "${loadUnder()}, or take it in through an input: `in $name`",
                    )
            }
        }

        /** A `load` may stand in the brackets of the flow form and of TTR-pandas; a sentence names a loaded table. */
        private fun loadFirst(name: String): String {
            val tag = (container?.body as? FragmentBody)?.tag
            return if (tag == null || tag == PANDAS) {
                "load it first: write `load($name)` here"
            } else {
                "load it first under a name, and use that name here"
            }
        }

        /** SQL has no `load`: it names a table of the model in full. */
        private fun loadUnder(): String =
            if ((container?.body as? FragmentBody)?.tag == SQL) {
                "write the full name of the table, such as `er.entity.order`"
            } else {
                "load the table under this name"
            }

        private fun missing(
            op: OpCall,
            what: String,
        ) = refuse("`${op.name}` has no $what", op.location, "begin the chain with a table, or name it in the brackets")
    }

    private fun read(
        container: ContainerDecl,
        beforeSwitch: DottedRef?,
    ) {
        val text = Text(container)
        stepsOf(container).forEach { text.read(it) }
        beforeSwitch?.let { text.start(it) }
    }

    private fun refuse(
        message: String,
        at: SourceLocation,
        way: String?,
    ) {
        found += TtrpDiagnostic(TtrpDiagnosticId.RES_001, Severity.ERROR, message, at, way)
    }

    companion object {
        /** A table of a set operation stands in the list, or is named as in a join. */
        private val OPERANDS = setOf(null, "left", "right")
        private const val PANDAS = "pandas"
        private const val SQL = "sql"

        /** The operations that make nothing without a table. A `project` may stand alone: a `SELECT` of constants. */
        private val READS_ONE =
            setOf("filter", "branch", "select", "calc", "aggregate", "sort", "limit", "distinct")

        /** The operations of the language. One without its brackets is read as a name. */
        private val OPERATIONS =
            READS_ONE +
                setOf("load", "values", "join", "union", "intersect", "except", "project", "pivot", "store", "display")

        fun check(doc: TtrpDocument): List<TtrpDiagnostic> {
            val recipes = doc.statements.filterIsInstance<RecipeDecl>()
            val containers =
                doc.statements.filterIsInstance<ContainerDecl>() + recipes.flatMap { RecipeContainers.of(it) }
            val parts = recipes.flatMap { recipe -> recipe.roleContainers.map { it.name } }
            val outputs = HashMap<String, List<String>?>()
            parts.forEach { outputs[it] = null }
            containers.forEach { outputs[it.name] = outputsOf(it) }
            val names = TableNames(outputs, parts.toSet())
            // The `switch` of a decision is no statement of its container.
            val switches = recipes.flatMap { it.decisions }.associate { it.location to it.switch?.input }
            containers.forEach { names.read(it, switches[it.location]) }
            val program = names.Text(null)
            doc.statements.forEach { program.read(it) }
            return names.found
        }

        /** The steps that a statement or a script is made from; none for a text that its database runs as written. */
        internal fun stepsOf(container: ContainerDecl): List<Statement> =
            when (val body = container.body) {
                is FlowBody -> body.statements
                is FragmentBody ->
                    body.decomposition
                        ?.takeUnless { runsAsWritten(body) }
                        ?.statements
                        .orEmpty()
            }

        /**
         * True for a text that its database runs as it is written: it may name what only the database knows, and
         * nothing is made from its steps.
         */
        private fun runsAsWritten(body: FragmentBody): Boolean =
            TtrbSkin.forTag(body.tag) == null && body.decomposition?.compiled != true

        /** What [container] gives out. A text without declared ports gives out its last value. */
        private fun outputsOf(container: ContainerDecl): List<String> {
            val declared = container.ports.filter { it.kind != PortKind.IN }.map { it.name }
            return declared.ifEmpty { if (container.body is FragmentBody) listOf(OUT) else emptyList() }
        }

        private fun outputsOf(op: OpCall): List<String>? =
            when (op.name) {
                "branch" -> listOf("true", "false", REJECTS)
                in READS_ONE, "join", "union", "intersect", "except", "project", "load", "values" ->
                    listOf(OUT, REJECTS)
                else -> null
            }

        private const val OUT = "out"
        private const val REJECTS = "rejects"
        private const val ERR = "err"

        internal fun nameOf(arg: Arg): String? =
            ((arg.value as? ExprArg)?.expr as? ColumnRef)?.let { ref ->
                listOfNotNull(ref.port, ref.column).joinToString(".")
            }

        private fun listed(names: Collection<String>): String = names.joinToString { "`$it`" }
    }
}
