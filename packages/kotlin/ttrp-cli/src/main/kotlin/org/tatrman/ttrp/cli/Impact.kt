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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    /** What the answer may lack, or what names the piece and is none itself. */
    val passedOver: List<String>,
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
        private val KINDS =
            listOf("llm_call", "operation", "rule_set", "context", "recipe", "workflow", "program")

        /** The impact of [wanted], a name or `kind:name`, over a project that compiled without an error. */
        fun of(
            wanted: String,
            repository: ModelRepository,
            compiled: ModelRepository.Compiled,
        ): Impact {
            val references = PieceReferences(repository, compiled)
            val piece = find(wanted, references)
            val unread = compiled.findings.filter { it.id == NotRead.ID }.map { "${it.file}: ${it.message}" }
            return Impact(piece, users(piece, references), unread + references.passedOver + references.beside(piece))
        }

        private fun find(
            wanted: String,
            references: PieceReferences,
        ): PieceRef {
            val found = references.pieces.filter { it.name == wanted || "${it.kind}:${it.name}" == wanted }
            if (found.isEmpty()) {
                throw NoProject(
                    references.noPiece(wanted)?.let {
                        "`$wanted` is $it, and no piece: a piece is a recipe, a workflow, a program, a rule set, " +
                            "a shared query, an operation, an LLM call or a list"
                    } ?: "the project has no piece `$wanted`",
                )
            }
            return found.singleOrNull()
                ?: throw NoProject(
                    "`$wanted` is more than one piece; write " +
                        found.map { "`${it.kind}:${it.name}`" }.sorted().joinToString(" or "),
                )
        }

        private fun users(
            piece: PieceRef,
            references: PieceReferences,
        ): List<User> {
            val order = compareBy<User>({ KINDS.indexOf(it.piece.kind) }, { it.piece.name })
            val seen = mutableSetOf(piece)
            val found = mutableListOf<User>()
            var level = listOf(User(piece, null))
            while (level.isNotEmpty()) {
                level =
                    level
                        .flatMap { u ->
                            references.users(u.piece).filterKeys(seen::add).map { (user, entity) ->
                                if (u.piece == piece) User(user, null, entity) else User(user, u.piece)
                            }
                        }.sortedWith(order)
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
                put("passedOver", JsonArray(impact.passedOver.map(::JsonPrimitive)))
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
        val impact = Impact.of(piece, repository, compiled)
        impact.passedOver.forEach { echo("$command: passed over: $it", err = true) }
        repository to impact
    } catch (e: NoProject) {
        echo(e.message.orEmpty(), err = true)
        throw ProgramResult(2)
    } catch (e: IOException) {
        echo("$command: ${refusal(e)}", err = true)
        throw ProgramResult(DISK)
    }
