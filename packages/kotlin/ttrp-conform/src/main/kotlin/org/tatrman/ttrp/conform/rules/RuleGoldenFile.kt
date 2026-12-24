// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.conform.rules

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag
import java.io.StringReader

/** A golden file that cannot be read as one; the message says where. */
class RuleGoldenException(
    message: String,
) : RuntimeException(message)

/**
 * The golden cases of one rule set:
 *
 * ```yaml
 * rules: overdue_invoice
 * cases:
 *   - name: under the tolerance
 *     inputs: { overdue: [{ open_amount: 40.00 }], tolerance: 100.00 }
 *     expect: { route: release, because: "owed 40.00 is under the tolerance" }
 * ```
 *
 * Scalars stay the text the author wrote: the rule set's declared types read them, so `40.10` never passes through a
 * binary float and a state called `no` is not `false`.
 */
data class RuleGoldenFile(
    val ruleSet: String,
    val cases: List<Case>,
) {
    data class Case(
        val name: String,
        val line: Int,
        /** By input: a [Value.One] or a [Value.Rows]. An input left out has no row for this candidate. */
        val inputs: Map<String, Value>,
        /** One expected verdict, or one per matching row of a `mode: all` table, in the order of the rows. */
        val expect: List<Expect>,
    )

    sealed interface Value {
        data class One(
            val text: String?,
        ) : Value

        data class Rows(
            val rows: List<Map<String, String?>>,
        ) : Value
    }

    sealed interface Expect {
        data class Verdict(
            val route: String?,
            /** Null = not written, so not checked. */
            val because: String?,
            val checksBecause: Boolean,
            val values: Map<String, String?>,
        ) : Expect

        data class Refused(
            val reason: String,
            val names: String?,
        ) : Expect
    }

    companion object {
        /** Null when [text] is YAML of another kind: a mapping without `rules:`. */
        fun parse(text: String): RuleGoldenFile? {
            val root =
                try {
                    Yaml(LoaderOptions().apply { isAllowDuplicateKeys = false }).compose(StringReader(text))
                } catch (e: YAMLException) {
                    throw RuleGoldenException("not YAML: ${e.message}")
                }
            if (root !is MappingNode || root.value.none { (it.keyNode as? ScalarNode)?.value == "rules" }) return null
            val file = fields(root, "the file", setOf("rules", "cases"))
            val cases = file["cases"] ?: fail(root, "the file has no `cases:`")
            if (cases !is SequenceNode) fail(cases, "`cases:` is a list")
            val parsed = cases.value.map { case(it) }
            parsed.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let {
                throw RuleGoldenException("line ${it[1].line}: two cases are named `${it[1].name}`")
            }
            return RuleGoldenFile(scalar(file.getValue("rules")) ?: fail(root, "`rules:` names no rule set"), parsed)
        }

        private fun case(n: Node): Case {
            val c = fields(n, "a case", setOf("name", "inputs", "expect"))
            val inputs = c["inputs"] ?: fail(n, "a case has `inputs:`")
            val expect = c["expect"] ?: fail(n, "a case has `expect:`")
            return Case(
                name = c["name"]?.let { scalar(it) } ?: fail(n, "a case has a `name:`"),
                line = line(n),
                inputs = fields(inputs, "`inputs:`", null).mapValues { (_, v) -> value(v) },
                expect = if (expect is SequenceNode) expect.value.map { expected(it) } else listOf(expected(expect)),
            )
        }

        private fun value(n: Node): Value =
            when (n) {
                is SequenceNode ->
                    Value.Rows(
                        n.value.map { row ->
                            fields(row, "a row of a set", null).mapValues { (_, v) -> scalar(v) }
                        },
                    )
                else -> Value.One(scalar(n))
            }

        private fun expected(n: Node): Expect {
            val e = fields(n, "`expect:`", setOf("route", "because", "values", "refused", "names"))
            val refused = e["refused"]
            if (refused != null) {
                if (e.keys.any { it != "refused" && it != "names" }) {
                    fail(
                        n,
                        "a refused candidate has no verdict beside it",
                    )
                }
                val names =
                    e["names"]?.let { names ->
                        if (names is SequenceNode) {
                            names.value.joinToString(
                                ", ",
                            ) { scalar(it).orEmpty() }
                        } else {
                            scalar(names)
                        }
                    }
                return Expect.Refused(scalar(refused) ?: fail(n, "`refused:` gives a reason"), names)
            }
            if ("names" in e) fail(n, "`names:` goes with `refused:`")
            val route = e["route"] ?: fail(n, "`expect:` has a `route:` or a `refused:`")
            return Expect.Verdict(
                route = scalar(route),
                because = e["because"]?.let { scalar(it) },
                checksBecause = "because" in e,
                values =
                    e["values"]
                        ?.let { v ->
                            fields(v, "`values:`", null).mapValues { scalar(it.value) }
                        }.orEmpty(),
            )
        }

        private fun fields(
            n: Node,
            what: String,
            allowed: Set<String>?,
        ): Map<String, Node> {
            if (n !is MappingNode) fail(n, "$what is a mapping")
            val out = LinkedHashMap<String, Node>()
            for (t in n.value) {
                val key = scalar(t.keyNode) ?: fail(t.keyNode, "an empty key")
                if (allowed != null && key !in allowed) fail(t.keyNode, "$what has no `$key:`")
                if (out.put(key, t.valueNode) != null) fail(t.keyNode, "`$key:` is written twice")
            }
            return out
        }

        private fun scalar(n: Node): String? {
            if (n !is ScalarNode) fail(n, "one value belongs here")
            return if (n.tag == Tag.NULL) null else n.value
        }

        private fun line(n: Node) = n.startMark.line + 1

        private fun fail(
            n: Node,
            message: String,
        ): Nothing = throw RuleGoldenException("line ${line(n)}: $message")
    }
}
