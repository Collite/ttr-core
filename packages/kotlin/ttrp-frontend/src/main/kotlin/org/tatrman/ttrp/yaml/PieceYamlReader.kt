// SPDX-License-Identifier: Apache-2.0

package org.tatrman.ttrp.yaml

import org.antlr.v4.runtime.ParserRuleContext
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.PackageDecl
import org.tatrman.ttrp.ast.ParamDecl
import org.tatrman.ttrp.ast.SchemaColumn
import org.tatrman.ttrp.ast.SchemaDecl
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.Statement
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.dialect.sql.TtrSqlLoc
import org.tatrman.ttrp.parser.TtrpParseResult
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.parser.generated.TTRPLexer
import org.tatrman.ttrp.parser.generated.TTRPParser

/**
 * Reads a piece (a workflow, a recipe or a rule set) from its canonical YAML into the tree the `.ttrp` parser builds.
 * The blocks of the grammar are maps and lists under the grammar's own words; an expression, a reference, a cell and a
 * statement are texts in TTR's spelling, each read by its own rule of the grammar. No TTR text is made on the way, and
 * every place in the tree is a place in the YAML.
 */
internal class PieceYamlReader(
    private val text: String,
    private val fileName: String,
    private val parameterAliases: Map<String, String>,
) {
    private val source = YamlSource(text, fileName)

    /** The tagged texts by the place of their interior. */
    private val interiors = mutableMapOf<SourceLocation, TextPlaces>()

    fun read(): TtrpParseResult {
        val statements = source.root?.let { document(it) }.orEmpty()
        val document = TtrpDocument(statements, source.file.span(0, source.file.points.size))
        return TtrpParser.finish(
            document,
            source.diagnostics,
            source.conceptForms,
            text,
            parameterAliases,
        ) { TtrSqlLoc(it, interiors[it]) }
    }

    private fun document(root: Field): List<Statement> {
        val map = YamlMap(source, root, YamlBlock.FILE)
        // The keys of a file have no order that says anything, and the line stands first in the tree.
        val named = map.take("package")?.let { packageOf(it) }
        val built = mutableListOf<Pair<Field, List<Statement>>>()
        map.take("uses world")?.let { f ->
            built += f to listOfNotNull(source.string(f)?.let { UsesWorld(it, source.cover(f)) })
        }
        map.take("import")?.let { f -> built += f to source.someItems(f).mapNotNull { import(it) } }
        map.takeNamed("def schema").forEach { built += it to listOfNotNull(schema(it)) }
        map.takeNamed("param").forEach { built += it to listOfNotNull(param(it)) }

        val pieces = mutableListOf<Pair<Field, () -> Statement?>>()
        map.takeNamed("rules").forEach { f -> pieces += f to { RulesYaml(source).read(f) } }
        map.take("recipe")?.let { f -> pieces += f to { RecipeYaml(source, interiors, parameterAliases).read(f) } }
        map.takeNamed("workflow").forEach { f -> pieces += f to { WorkflowYaml(source).read(f) } }
        if (pieces.isEmpty()) {
            source.wrong("the file holds no piece: `rules <name>`, `recipe` or `workflow <name>`", source.at(root))
        }
        pieces.sortedBy { (f, _) -> source.atKey(f).offsetStart }.forEachIndexed { i, (f, read) ->
            if (i > 0) source.wrong("a second piece; a YAML file holds one", source.atKey(f))
            built += f to listOfNotNull(read())
        }
        map.close()
        return listOfNotNull(named) + built.sortedBy { (f, _) -> source.atKey(f).offsetStart }.flatMap { it.second }
    }

    private fun packageOf(f: Field): PackageDecl? =
        source.parse(f, rule = { it.qname() }) { PackageDecl(qname(it), source.cover(f)) }

    /** `hartland.model`, or `hartland.model.*` for everything in it. */
    private fun import(f: Field): ImportDecl? =
        source.parse(
            f,
            rule = { p ->
                val name = p.qname()
                val all = p.inputStream.LA(1) == TTRPLexer.DOT && p.inputStream.LA(2) == TTRPLexer.STAR
                if (all) repeat(2) { p.inputStream.consume() }
                name to all
            },
        ) { (name, all) -> ImportDecl(qname(name), all, source.at(f)) }

    private fun schema(f: Field): SchemaDecl? {
        val name = source.keyName(f, "def schema") ?: return null
        val columns =
            source.entries(f).mapNotNull { c ->
                val column = source.keyName(c)
                val type = source.parse(c, rule = { columnType(it) }) { it.text }
                if (column == null || type == null) null else SchemaColumn(column.text, type, source.cover(c))
            }
        return SchemaDecl(name.text, columns, source.cover(f))
    }

    private fun columnType(p: TTRPParser): ParserRuleContext =
        if (p.inputStream.LA(2) == TTRPLexer.DOT) p.closedListType() else p.typeName()

    private fun param(f: Field): ParamDecl? {
        val name = source.keyName(f, "param")
        val map = YamlMap(source, f, YamlBlock.PARAM)
        val typed = map.need("type")
        val type = typed?.let { t -> source.parse(t, rule = { it.typeName() }) { it.text } }
        val default =
            map.take("default")?.let { d ->
                source.parse(d, rule = { it.paramDefault() }) { paramDefault(it) }
            }
        map.close()
        if (name == null || type == null) return null
        return ParamDecl(name.text, type, source.at(typed), default, source.cover(f), name.location)
    }
}
