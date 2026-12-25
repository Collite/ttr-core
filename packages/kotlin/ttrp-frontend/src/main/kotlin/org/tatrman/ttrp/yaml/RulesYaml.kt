// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.tatrman.ttrp.ast.CellTest
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.RuleDecision
import org.tatrman.ttrp.ast.RuleIf
import org.tatrman.ttrp.ast.RuleInput
import org.tatrman.ttrp.ast.RuleOutcome
import org.tatrman.ttrp.ast.RuleTable
import org.tatrman.ttrp.ast.RuleValue
import org.tatrman.ttrp.ast.RulesDecl
import org.tatrman.ttrp.parser.PieceShapes
import org.tatrman.ttrp.parser.generated.TTRPLexer

/** The rule set of a YAML piece. */
internal class RulesYaml(
    private val source: YamlSource,
) {
    private val shapes = PieceShapes(source.diagnostics)

    fun read(f: Field): RulesDecl? {
        val name = source.keyName(f, "rules")
        val map = YamlMap(source, f, YamlBlock.RULES)
        val inputs = map.take("inputs")?.let { i -> source.someEntries(i).mapNotNull { input(it) } }.orEmpty()
        val bindings = map.take("values")?.let { values(it) }.orEmpty()
        val decision = decision(map)
        map.close()
        if (name == null) return null
        return RulesDecl(name.text, name.location, inputs, bindings, listOfNotNull(decision), source.cover(f))
    }

    /** `text`, `decimal(12,2)`, `invoice`, `closed_list.remark_types`, or `set of` one of them. */
    private fun input(f: Field): RuleInput? {
        val name = source.keyName(f) ?: return null
        return source.parse(
            f,
            rule = { p ->
                val isSet = p.inputStream.LA(1) == TTRPLexer.SET && p.inputStream.LA(2) == TTRPLexer.OF
                if (isSet) repeat(2) { p.inputStream.consume() }
                isSet to p.ruleType()
            },
        ) { (isSet, type) -> RuleInput(name.text, type.text, isSet, source.cover(f)) }
    }

    private fun values(f: Field): List<RuleValue> =
        source.someEntries(f).mapNotNull { v ->
            source.keyName(v)?.let { RuleValue(it.text, source.expression(v, inRules = true), source.cover(v)) }
        }

    private fun decision(map: YamlMap): RuleDecision? {
        val from = map.takenCount
        val switch = map.take("switch")
        if (switch != null) {
            val columns = source.someItems(switch).mapNotNull { reference(it) }
            val mode = map.take("mode")?.let { source.name(it) }
            val cases = map.need("cases")?.let { c -> source.items(c).map { case(it) } }.orEmpty()
            val otherwise = map.take("else")?.let { otherwise(it) }
            val rows = cases.flatMap { shapes.rows(it, columns) }
            return RuleTable(columns, mode?.text, rows, otherwise, map.coverSince(from)!!)
        }
        val branches = map.take("if") ?: return null
        val pairs = source.someItems(branches).mapNotNull { branch(it) }
        val otherwise = map.need("else")?.let { otherwise(it) } ?: return null
        return RuleIf(pairs, otherwise, map.coverSince(from)!!)
    }

    private fun reference(f: Field): DottedRef? = source.parse(f, rule = { it.dottedRef() }) { dottedRef(it) }

    private fun case(f: Field): PieceShapes.Case {
        val map = YamlMap(source, f, YamlBlock.CASE)
        val cells =
            map
                .need("case")
                ?.let { source.someItems(it) }
                .orEmpty()
                .map { c -> source.parse(c, true, { it.ruleCell() }) { cell -> ruleCell(cell).read() } ?: unread(c) }
        val inner = map.take("cases")
        if (inner != null) {
            val nestedElse = map.take("else")?.let { source.cover(it) }
            map.close()
            return PieceShapes.Case(cells, source.at(f), null, source.items(inner).map { case(it) }, nestedElse)
        }
        val outcome = outcome(map)
        map.close()
        return PieceShapes.Case(cells, source.at(f), outcome?.let { { it } }, null)
    }

    /**
     * A cell with an error, which has been reported. It keeps its place, so the cells after it test their own columns, and
     * takes only a missing value, so no row below it looks as if it could never be reached.
     */
    private fun unread(f: Field) = PieceShapes.Cell(null, source.at(f)) { listOf(CellTest.Missing(source.at(f))) }

    private fun branch(f: Field) =
        YamlMap(source, f, YamlBlock.BRANCH).let { map ->
            val condition = map.need("if")?.let { source.expression(it, inRules = true) }
            val outcome = outcome(map)
            map.close()
            if (condition == null || outcome == null) null else condition to outcome
        }

    private fun otherwise(f: Field): RuleOutcome? =
        YamlMap(source, f, YamlBlock.OUTCOME).let { map -> outcome(map).also { map.close() } }

    /** `then`, `because` and `set`. */
    private fun outcome(map: YamlMap): RuleOutcome? {
        val from = map.takenCount
        val route = map.need("then")?.let { source.name(it) }
        val because = map.take("because")?.let { source.string(it) }
        val set = map.take("set")?.let { values(it) }.orEmpty()
        return route?.let { RuleOutcome(it.text, because, set, map.coverSince(from)!!) }
    }
}
