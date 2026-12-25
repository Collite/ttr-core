// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.InvokeKind
import org.tatrman.ttrp.ast.Name
import org.tatrman.ttrp.ast.RuleSetArg
import org.tatrman.ttrp.ast.StepSetting
import org.tatrman.ttrp.ast.WorkflowCase
import org.tatrman.ttrp.ast.WorkflowDecl
import org.tatrman.ttrp.ast.WorkflowHeader
import org.tatrman.ttrp.ast.WorkflowHeaderKind
import org.tatrman.ttrp.ast.WorkflowStep
import org.tatrman.ttrp.parser.generated.TTRPLexer

/** The workflow of a YAML piece. */
internal class WorkflowYaml(
    private val source: YamlSource,
) {
    fun read(f: Field): WorkflowDecl? {
        val name = source.keyName(f, "workflow")
        val map = YamlMap(source, f, YamlBlock.WORKFLOW)
        val headers =
            WorkflowHeaderKind.entries.mapNotNull { kind ->
                map.take(kind.spelling)?.let { h ->
                    source.name(h)?.let { WorkflowHeader(kind, it, source.cover(h)) }
                }
            }
        val steps = map.need("steps")?.let { steps(it) }.orEmpty()
        map.close()
        if (name == null) return null
        return WorkflowDecl(
            name.text,
            name.location,
            headers.sortedBy { it.location.offsetStart },
            steps,
            source.cover(f),
        )
    }

    private fun steps(f: Field): List<WorkflowStep> = source.items(f).mapNotNull { step(it) }

    private fun step(f: Field): WorkflowStep? {
        val map = YamlMap(source, f, YamlBlock.STEP)
        val step = read(map, f)
        if (step == null && map.takenCount == 0) {
            source.wrong(
                "a step is a `call <name>`, `decide <name>`, `do <name>`, `let <name>`, `if`, `switch`, `for each`, " +
                    "`while`, `return` or `fail`",
                source.at(f),
            )
        } else {
            map.close()
        }
        return step
    }

    private fun read(
        map: YamlMap,
        f: Field,
    ): WorkflowStep? {
        val at = source.at(f)
        for (kind in InvokeKind.entries) {
            val call = map.takeNamed(kind.spelling).also { more(it) }.firstOrNull() ?: continue
            val name = map.need("name")?.let { source.name(it) }
            val target = source.keyName(call, kind.spelling)
            val args = source.arguments(call)
            val settings = map.take("settings")?.let { settings(it) }.orEmpty()
            if (name == null || target == null) return null
            return WorkflowStep.Invoke(name, kind, target, args, settings, at)
        }
        map.takeNamed("let").also { more(it) }.firstOrNull()?.let { let ->
            return source.keyName(let, "let")?.let { WorkflowStep.Let(it, source.expression(let), at) }
        }
        map.take("while")?.let { condition ->
            return WorkflowStep.While(source.expression(condition), block(map), at)
        }
        map.take("return")?.let { return WorkflowStep.Return(source.arguments(it), at) }
        map.take("fail")?.let { fail -> return source.string(fail)?.let { WorkflowStep.Fail(it, at) } }
        val condition = map.take("if")
        val value = if (condition == null) map.take("switch") else null
        val item = if (condition == null && value == null) map.take("for each") else null
        if (condition == null && value == null && item == null) return null
        val name = map.take("name")?.let { source.name(it) }
        return when {
            condition != null ->
                WorkflowStep.If(name, source.expression(condition), block(map), map.take("else")?.let { steps(it) }, at)
            value != null ->
                WorkflowStep.Switch(
                    name,
                    source.expression(value),
                    map.need("cases")?.let { c -> source.items(c).map { case(it) } }.orEmpty(),
                    map.take("else")?.let { steps(it) },
                    at,
                )
            else -> forEach(map, item!!, name, at)
        }
    }

    private fun forEach(
        map: YamlMap,
        item: Field,
        name: Name?,
        at: org.tatrman.ttrp.ast.SourceLocation,
    ): WorkflowStep? {
        val each = source.name(item)
        val over = map.need("in")?.let { o -> source.parse(o, rule = { it.dottedRef() }) { dottedRef(it) } }
        val steps = block(map)
        return if (each == null || over == null) null else WorkflowStep.ForEach(name, each, over, steps, at)
    }

    private fun block(map: YamlMap): List<WorkflowStep> = map.need("steps")?.let { steps(it) }.orEmpty()

    private fun case(f: Field): WorkflowCase {
        val map = YamlMap(source, f, YamlBlock.STEP_CASE)
        val value = source.expression(map.need("case") ?: f)
        val steps = block(map)
        map.close()
        return WorkflowCase(value, steps, source.at(f))
    }

    /** One step makes one call: the keys after the first are reported. */
    private fun more(calls: List<Field>) =
        calls.drop(1).forEach { source.wrong("a second call; each step makes one", source.atKey(it)) }

    /** `30 seconds`, `2`, `none`; which there are, and for which step, is the checker's. */
    private fun settings(f: Field): List<StepSetting> =
        source.someEntries(f).mapNotNull { s ->
            val name = source.keyName(s) ?: return@mapNotNull null
            source.parse(
                s,
                rule = { p ->
                    val amount =
                        p.inputStream
                            .LT(1)
                            .takeIf { it.type == TTRPLexer.INT }
                            ?.also { p.inputStream.consume() }
                    val word = if (amount == null || p.inputStream.LA(1) != TTRPLexer.EOF) p.identifier() else null
                    amount?.text to word?.text
                },
            ) { (amount, word) -> StepSetting(name, amount, word, source.cover(s)) }
        }
}

/** The arguments of a call: a map of a name to an expression, empty for a call without one. */
internal fun YamlSource.arguments(f: Field): List<RuleSetArg> =
    entries(f).mapNotNull { a -> keyName(a)?.let { RuleSetArg(it.text, expression(a), cover(a)) } }
