// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.ActionsBlock
import org.tatrman.ttrp.ast.AsOf
import org.tatrman.ttrp.ast.AssignEntry
import org.tatrman.ttrp.ast.ConfigBlock
import org.tatrman.ttrp.ast.ConfigEntry
import org.tatrman.ttrp.ast.ContainerBody
import org.tatrman.ttrp.ast.DecisionDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ElseRoute
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.FragmentBody
import org.tatrman.ttrp.ast.Grain
import org.tatrman.ttrp.ast.GroupByEntry
import org.tatrman.ttrp.ast.IslandForm
import org.tatrman.ttrp.ast.PerColumn
import org.tatrman.ttrp.ast.PortDecl
import org.tatrman.ttrp.ast.Qname
import org.tatrman.ttrp.ast.RecipeDecl
import org.tatrman.ttrp.ast.RecipeMember
import org.tatrman.ttrp.ast.RecipeRole
import org.tatrman.ttrp.ast.RoleContainer
import org.tatrman.ttrp.ast.Route
import org.tatrman.ttrp.ast.RuleSetCall
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.Window
import org.tatrman.ttrp.dialect.FragmentFiles
import org.tatrman.ttrp.dialect.sql.TtrSqlLoc
import org.tatrman.ttrp.parser.PieceShapes

/** The recipe of a YAML piece. [interiors] receives the tagged texts, by the place of their interior. */
internal class RecipeYaml(
    private val source: YamlSource,
    private val interiors: MutableMap<SourceLocation, TextPlaces>,
    private val parameterAliases: Map<String, String>,
) {
    private val shapes = PieceShapes(source.diagnostics)

    fun read(f: Field): RecipeDecl {
        val map = YamlMap(source, f, YamlBlock.RECIPE)
        val key = map.take("key")?.let { k -> source.someItems(k).mapNotNull { qname(it) } }.orEmpty()
        val asOf = map.take("as of")?.let { asOf(it) } ?: AsOf.Now
        val parameters = map.take("parameters")?.let { shapes.parameters(source.items(it).mapNotNull(source::name)) }
        val document = map.take("document")?.let { source.string(it) }
        val protocol = map.take("protocol")?.let { source.name(it) }?.let { shapes.protocol(it.text, it.location) }
        val typing = map.take("write_may_follow_typing")?.let { source.flag(it) } ?: false
        val name = map.take("recipe")?.let { source.name(it) }
        val members = mutableListOf<RecipeMember>()
        for (role in RecipeRole.entries) {
            map.takeNamed(role.keyword).forEach { r ->
                role(role, r)?.let { members += it }
            }
        }
        map.takeNamed("decision").forEach { d -> decision(d)?.let { members += it } }
        map.take("actions")?.let { a ->
            val wirings = source.items(a).mapNotNull { w -> source.parse(w, rule = { it.wiring() }) { wiring(it) } }
            members += ActionsBlock(wirings, source.cover(a))
        }
        map.close()
        return RecipeDecl(
            key = key,
            asOf = asOf,
            parameters = parameters.orEmpty(),
            document = document,
            protocol = protocol,
            name = name?.text,
            members = members.sortedBy { it.location.offsetStart },
            location = source.cover(f),
            writeMayFollowTyping = typing,
        )
    }

    /** `now`, or an instant, which no word can be. */
    private fun asOf(f: Field): AsOf? {
        val text = source.string(f) ?: return null
        return if (WORD.matches(text)) shapes.asOf(text, source.cover(f)) else AsOf.Instant(text)
    }

    private fun qname(f: Field): Qname? = source.parse(f, rule = { it.qname() }) { qname(it) }

    private fun ports(f: Field): List<PortDecl> =
        source.someItems(f).mapNotNull { p -> source.parse(p, rule = { it.portDecl() }) { portDecl(it) } }

    private fun grain(f: Field): Grain? = source.parse(f, rule = { it.grain() }) { grain(it) }

    // ---- candidates and context ----------------------------------------------------------

    private fun role(
        role: RecipeRole,
        f: Field,
    ): RoleContainer? {
        val name = source.keyName(f, role.keyword)
        val map = YamlMap(source, f, YamlBlock.ROLE)
        val ports = map.take("ports")?.let { ports(it) }.orEmpty()
        val written = map.takenCount
        val form = form(map)
        if (form == null && map.takenCount == written) {
            source.wrong(
                "`${f.key}` says how it runs by one of `target`, `builtin`, `foreign`, `call`, `query`, " +
                    "`given schema`, `llm <name>`, `turn`",
                source.atKey(f),
            )
        }
        val failed = map.take("on failure of")?.let { source.name(it) }
        val absorbs = if (failed == null) null else map.take("absorbs")?.let { source.flag(it) }
        val retries = map.take("retries")?.let { count(it) }
        val window = map.take("window")?.let { window(it) }
        val beforeBody = map.takenCount
        val body = body(map)
        val bodyWritten = map.takenCount > beforeBody
        map.close()
        if (name == null || form == null) return null
        shapes.roleBody(role, name.text, form, bodyWritten, source.cover(f))
        return RoleContainer(
            role = role,
            name = name.text,
            ports = ports,
            form = form,
            window = window,
            body = body,
            location = source.cover(f),
            nameLocation = name.location,
            retries = retries,
            onFailureOf = failed?.text,
            onFailureAbsorbs = absorbs ?: false,
        )
    }

    private fun count(f: Field): Int? {
        val written = source.spelling(f) ?: return null
        return written.toIntOrNull()?.takeIf { written.all { c -> c in '0'..'9' } }
            ?: null.also { source.wrong("${source.named(f)} is a whole number", source.at(f)) }
    }

    private fun form(map: YamlMap): IslandForm? {
        val from = map.takenCount

        fun at() = map.coverSince(from)!!
        map.take("target")?.let { t -> return qname(t)?.let { IslandForm.Target(it, at()) } }
        map.take("builtin")?.let { b ->
            val config = map.take("config")?.let { config(it) }
            return qname(b)?.let { IslandForm.Builtin(it, config, at()) }
        }
        map.take("foreign")?.let { l ->
            val language = source.name(l)
            val grain = map.need("grain")?.let { grain(it) }
            val schema = map.need("schema")?.let { source.name(it) }
            if (language == null || grain == null || schema == null) return null
            return IslandForm.Foreign(language.text, grain, schema.text, at())
        }
        map.take("call")?.let { c ->
            val grain = map.take("grain")?.let { grain(it) }
            return qname(c)?.let { IslandForm.Call(it, grain, at()) }
        }
        map.take("query")?.let { q ->
            val per = map.take("per")?.let { per(it) }.orEmpty()
            return source.name(q)?.let { IslandForm.SharedQuery(it.text, per, at()) }
        }
        map.take("given schema")?.let { s -> return source.name(s)?.let { IslandForm.Given(it.text, at()) } }
        map.take("turn")?.let { t ->
            val agent = qname(t)
            val ask = map.need("ask")?.let { source.string(it) }
            val answer = map.need("answer")?.let { source.name(it) }
            if (agent == null || ask == null || answer == null) return null
            return IslandForm.Turn(agent, ask, answer.text, at())
        }
        val calls = map.takeNamed("llm")
        calls.drop(1).forEach { source.wrong("a second `llm`; a context makes one call", source.atKey(it)) }
        return calls.firstOrNull()?.let { l ->
            val name = source.keyName(l, "llm")
            val args = source.arguments(l)
            val grain = map.need("grain")?.let { grain(it) }
            if (name == null || grain == null) null else IslandForm.Llm(name.text, grain, args, at())
        }
    }

    /** One column, or a map of the key's columns to the candidates' columns. */
    private fun per(f: Field): List<PerColumn> =
        if (f.value is kotlinx.serialization.json.JsonObject) {
            source.someEntries(f).mapNotNull { p ->
                val key = source.keyName(p)
                val column = source.name(p)
                if (key == null || column == null) null else PerColumn(key.text, column.text, key.location)
            }
        } else {
            listOfNotNull(source.name(f)?.let { PerColumn(null, it.text, it.location) })
        }

    private fun config(f: Field): ConfigBlock =
        ConfigBlock(
            source.entries(f).mapNotNull { e ->
                if (e.key == GROUP_BY) {
                    GroupByEntry(source.names(e).map { it.text }, source.cover(e)) as ConfigEntry
                } else {
                    source.keyName(e)?.let { AssignEntry(it.text, source.expression(e), source.cover(e)) }
                }
            },
            source.at(f),
        )

    private fun window(f: Field): Window {
        val map = YamlMap(source, f, YamlBlock.WINDOW)
        val by = map.need("by")?.let { source.names(it) }.orEmpty()
        val over = map.need("over")?.let { o -> source.parse(o, rule = { it.overSpec() }) { windowOver(it) } }
        map.close()
        return Window(by, over, source.cover(f))
    }

    private fun body(map: YamlMap): ContainerBody? {
        map.take("statements")?.let { s -> return FlowBody(statements(s), source.at(s)) }
        map.take("from")?.let { p ->
            return source
                .string(
                    p,
                )?.let { FragmentFiles.body(source.fileName, it, source.cover(p), source.diagnostics) }
        }
        return tagged(map)
    }

    private fun tagged(map: YamlMap): FragmentBody? {
        val f = TAGS.firstNotNullOfOrNull { map.take(it) } ?: return null
        val (text, places) = source.block(f) ?: return null
        val interior = places.span(0, text.codePointCount(0, text.length))
        interiors[interior] = places
        return FragmentBody(f.key, text, interior, source.cover(f))
    }

    private fun statements(f: Field): List<Statement> =
        source.items(f).mapNotNull { s -> source.parse(s, rule = { it.statement() }) { statement(it) } }

    // ---- the decision --------------------------------------------------------------------

    private fun decision(f: Field): DecisionDecl? {
        val name = source.keyName(f, "decision")
        val map = YamlMap(source, f, YamlBlock.DECISION)
        val ports = shapes.decisionPorts(map.need("ports")?.let { ports(it) }.orEmpty())
        val at = source.cover(f)
        val calls = map.takeNamed("rules")
        val body = if (calls.isEmpty()) tagged(map) else null
        val decision =
            when {
                name == null -> null
                calls.isNotEmpty() -> {
                    calls.drop(1).forEach { source.wrong("a second rule set; a decision names one", source.atKey(it)) }
                    ruleSetCall(calls.first())?.let {
                        DecisionDecl(name.text, ports, emptyList(), null, at, name.location, rules = it)
                    }
                }
                body != null ->
                    shapes.taggedDecision(
                        name,
                        ports,
                        body,
                        parameterAliases,
                        at,
                        TtrSqlLoc(body.interiorLocation, interiors[body.interiorLocation]),
                    )
                else -> {
                    val statements = map.take("statements")?.let { statements(it) }.orEmpty()
                    switch(map)?.let { DecisionDecl(name.text, ports, statements, it, at, name.location) }
                }
            }
        map.close()
        return decision
    }

    private fun ruleSetCall(f: Field): RuleSetCall? =
        source.keyName(f, "rules")?.let { RuleSetCall(it.text, source.arguments(f), source.cover(f), it.location) }

    private fun switch(map: YamlMap): org.tatrman.ttrp.ast.SwitchStmt? {
        val from = map.takenCount
        val input: DottedRef? =
            map.need("switch")?.let { s -> source.parse(s, rule = { it.dottedRef() }) { dottedRef(it) } }
        val mode = map.take("mode")?.let { source.name(it) }?.let { shapes.mode(it.text, it.location) }
        val written = map.need("routes")?.let { source.items(it) }.orEmpty()
        val routes = written.mapNotNull { route(it) }
        val otherwise = map.take("else")?.let { elseRoute(it) }
        val at = map.coverSince(from) ?: return null
        return input?.let { shapes.switch(it, mode, routes, otherwise, at, written.size) }
    }

    private fun route(f: Field): Route? {
        val map = YamlMap(source, f, YamlBlock.ROUTE)
        val name = map.need("route")?.let { source.name(it) }
        val condition = map.need("when")?.let { source.expression(it) }
        val because = map.take("because")?.let { source.string(it) }
        val detail = map.take("detail")?.let { source.names(it) }.orEmpty()
        map.close()
        if (name == null || condition == null) return null
        return shapes.route(name, condition, because, detail, source.at(f))
    }

    private fun elseRoute(f: Field): ElseRoute? {
        val map = YamlMap(source, f, YamlBlock.ELSE_ROUTE)
        val name = map.need("route")?.let { source.name(it) }
        val because = map.take("because")?.let { source.string(it) }
        val detail = map.take("detail")?.let { source.names(it) }.orEmpty()
        map.close()
        return name?.let { shapes.elseRoute(it.text, because, detail, source.cover(f)) }
    }

    private companion object {
        const val GROUP_BY = "group by"
        val WORD = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}
