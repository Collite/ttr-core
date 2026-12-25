// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationOperation
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttrp.resolve.ModelRepo
import org.tatrman.ttrp.rules.RuleProject
import org.tatrman.ttrp.rules.RuleSetChecker
import java.io.IOException
import java.nio.file.Path

/** A piece of a project by what it is and its name, as `uses` of a bundle has it. */
data class PieceRef(
    val kind: String,
    val name: String,
) {
    override fun toString() = "$kind $name"
}

/** What a change of [piece] reaches: every piece that names it, and every piece that names one of those. */
class Impact(
    val piece: PieceRef,
    val users: List<User>,
) {
    /**
     * [through] is the piece on the way there, null when this one names the piece itself. [readsEntity] is the entity of a
     * shared query, for a piece that reads it as it reads any other and does not name the query.
     */
    class User(
        val piece: PieceRef,
        val through: PieceRef?,
        val readsEntity: String? = null,
    )

    companion object {
        private val KINDS = listOf("llm_call", "operation", "rule_set", "context", "recipe", "workflow", "program")

        /** The kinds of piece that the model's texts hold. */
        private val MODEL = setOf("operation", "llm_call", "closed_list", "template_list")

        /** The impact of [wanted], a name or `kind:name`, over a project that compiled without an error. */
        fun of(
            wanted: String,
            repository: ModelRepository,
            compiled: ModelRepository.Compiled,
        ): Impact {
            val index =
                ModelRepo.indexOf(repository.manifest.modelsRoot(), repository.manifest.extraModelRootPaths())
            val ruleSets =
                RuleSetChecker(index).check(RuleProject.sources(repository.root).map { it.document }).ruleSets.values
            val edges = mutableMapOf<PieceRef, MutableSet<PieceRef>>()
            for (p in compiled.pieces) {
                for (u in p.uses) edges.getOrPut(PieceRef(u.kind, u.name)) { linkedSetOf() } += PieceRef(p.kind, p.name)
            }
            // A bundle lists the rule sets behind a rule set, and not which of them names which.
            for (r in ruleSets) {
                for (u in r.uses) {
                    edges.getOrPut(PieceRef("rule_set", u)) { linkedSetOf() } +=
                        PieceRef("rule_set", r.name)
                }
            }
            val model = index?.automationAll().orEmpty()
            for (r in ruleSets) {
                val types =
                    r.inputs.flatMap { i -> listOfNotNull(i.type) + i.columns?.values.orEmpty() } + r.values.values
                for (list in types.mapNotNull { it.closedList }.toSet()) {
                    edges.getOrPut(PieceRef("closed_list", list)) { linkedSetOf() } += PieceRef("rule_set", r.name)
                }
            }
            // An operation and an LLM call make no bundle; what they name is in the model.
            for (o in model) {
                val names =
                    when (o) {
                        is AutomationOperation -> listOfNotNull(o.llmCall?.let { PieceRef("llm_call", it) })
                        is AutomationLlmCall ->
                            o.returns?.fields?.values.orEmpty().mapNotNull {
                                when (it) {
                                    is LlmFieldClass.ClosedList -> PieceRef("closed_list", it.name)
                                    is LlmFieldClass.TemplateList -> PieceRef("template_list", it.name)
                                    LlmFieldClass.FreeText -> null
                                }
                            }
                        else -> emptyList()
                    }
                for (n in names) edges.getOrPut(n) { linkedSetOf() } += PieceRef(o.kind, o.qname.name)
            }
            val known =
                edges.keys + compiled.pieces.map { PieceRef(it.kind, it.name) } +
                    ruleSets.map { PieceRef("rule_set", it.name) } +
                    model
                        .filter { it.kind in MODEL }
                        .map { PieceRef(it.kind, it.qname.name) }
            val piece = find(wanted, known)
            return Impact(piece, users(piece, edges, readers(piece, compiled)))
        }

        /** Who reads the entity of a shared query: a recipe's bundle lists every entity it reads, and which one it shares. */
        private fun readers(
            piece: PieceRef,
            compiled: ModelRepository.Compiled,
        ): List<User> {
            if (piece.kind != "context") return emptyList()
            val recipes =
                compiled.pieces.mapNotNull { p ->
                    p.bundle.manifest.recipe
                        ?.let { p to it }
                }
            val entity =
                recipes
                    .flatMap { (_, r) -> r.roles.contexts.mapNotNull { it.shared } }
                    .firstOrNull { it.query == piece.name }
                    ?.entity ?: return emptyList()
            return recipes
                .filter { (_, r) -> "er.entity.$entity" in r.objectsRead }
                .map { (p, _) -> User(PieceRef(p.kind, p.name), null, entity) }
        }

        private fun find(
            wanted: String,
            known: Set<PieceRef>,
        ): PieceRef {
            val found = known.filter { it.name == wanted || "${it.kind}:${it.name}" == wanted }
            if (found.isEmpty()) throw NoProject("the project has no piece `$wanted`")
            return found.singleOrNull()
                ?: throw NoProject(
                    "`$wanted` is more than one piece; write " +
                        found.map { "`${it.kind}:${it.name}`" }.sorted().joinToString(" or "),
                )
        }

        private fun users(
            piece: PieceRef,
            edges: Map<PieceRef, Set<PieceRef>>,
            readers: List<User>,
        ): List<User> {
            val order = compareBy<User>({ KINDS.indexOf(it.piece.kind) }, { it.piece.name })
            val seen = mutableSetOf(piece)
            val found = mutableListOf<User>()
            var level = listOf(User(piece, null))
            var more = readers
            while (level.isNotEmpty()) {
                level =
                    level
                        .flatMap { u ->
                            edges[u.piece].orEmpty().filter(seen::add).map {
                                User(it, u.piece.takeIf { p -> p != piece })
                            }
                        }.plus(more.filter { seen.add(it.piece) })
                        .sortedWith(order)
                more = emptyList()
                found += level
            }
            return found
        }
    }
}

/**
 * `ttrp impact <piece>`: every piece of the project that uses it, directly or through others. A piece is a rule set, a
 * shared context, an LLM call, a list, an operation, a recipe or a workflow. Exits 0 · 1 the project has an error, so the
 * answer would have a hole · 2 no such piece, or no project.
 */
class ImpactCommand : CliktCommand(name = "impact") {
    private val piece by argument(help = "a name, or kind:name where two pieces share one")
    private val project by option("--project", help = "the directory of the project's modeler.toml").default(".")
    private val json by option("--json", help = "print the pieces as JSON").flag()

    override fun help(context: Context) = "Show what uses a piece of the project."

    override fun run() {
        val impact = impact(piece, project, "ttrp impact").second
        if (json) return echo(json(impact))
        val n = impact.users.size
        val users =
            when (n) {
                0 -> "no piece"
                1 -> "1 piece"
                else -> "$n pieces"
            }
        echo("${impact.piece} is used by $users")
        impact.users.forEach { u -> echo("  ${u.piece}" + how(u)) }
    }

    private fun how(u: Impact.User): String =
        u.through?.let { "  through $it" } ?: u.readsEntity?.let { "  reads its entity $it" }.orEmpty()

    private fun json(impact: Impact): String {
        fun ref(p: PieceRef) =
            buildJsonObject {
                put("kind", p.kind)
                put("name", p.name)
            }
        val users =
            impact.users.map { u ->
                buildJsonObject {
                    put("kind", u.piece.kind)
                    put("name", u.piece.name)
                    put("direct", u.through == null && u.readsEntity == null)
                    u.through?.let { put("through", ref(it)) }
                    u.readsEntity?.let { put("readsEntity", it) }
                }
            }
        return Json { prettyPrint = true }.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("piece", ref(impact.piece))
                put("usedBy", JsonArray(users))
            },
        )
    }
}

/** The impact of [piece] over the whole project, or the end of the command with what stands in the way said. */
internal fun CliktCommand.impact(
    piece: String,
    project: String,
    command: String,
): Pair<ModelRepository, Impact> =
    try {
        val repository = ModelRepository.open(Path.of(project), command)
        val compiled = ModelRepository.inDirectory { repository.compile(it) }
        if (compiled.errors.isNotEmpty()) {
            compiled.errors.forEach { echo(it.render(), err = true) }
            echo("$command: a project with an error does not tell what uses what", err = true)
            throw ProgramResult(1)
        }
        repository to Impact.of(piece, repository, compiled)
    } catch (e: NoProject) {
        echo(e.message.orEmpty(), err = true)
        throw ProgramResult(2)
    } catch (e: IOException) {
        echo("$command: ${refusal(e)}", err = true)
        throw ProgramResult(DISK)
    }
