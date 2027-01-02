// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.apache.calcite.config.CalciteConnectionConfig
import org.apache.calcite.config.CalciteConnectionConfigImpl
import org.apache.calcite.config.CalciteConnectionProperty
import org.apache.calcite.config.CalciteSystemProperty
import org.apache.calcite.jdbc.CalciteSchema
import org.apache.calcite.plan.ConventionTraitDef
import org.apache.calcite.plan.RelOptCluster
import org.apache.calcite.plan.RelOptUtil
import org.apache.calcite.plan.volcano.VolcanoPlanner
import org.apache.calcite.prepare.CalciteCatalogReader
import org.apache.calcite.prepare.PlannerImpl
import org.apache.calcite.rel.RelCollationTraitDef
import org.apache.calcite.rel.RelRoot
import org.apache.calcite.rel.type.RelDataType
import org.apache.calcite.rex.RexBuilder
import org.apache.calcite.runtime.Hook
import org.apache.calcite.schema.SchemaPlus
import org.apache.calcite.sql.SqlNode
import org.apache.calcite.sql.util.SqlOperatorTables
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql2rel.SqlToRelConverter
import org.apache.calcite.tools.FrameworkConfig
import org.apache.calcite.tools.Planner
import org.apache.calcite.tools.ValidationException
import org.apache.calcite.util.Pair
import org.tatrman.translator.wire.KeptIn

/**
 * Calcite's own planner, but with [ColumnFirstValidator].
 *
 * It is here because [PlannerImpl] makes its validator in a private method and lets nobody hand in another one. So
 * [validate] and [rel] are written again, step by step as in Calcite 1.41. Everything that they need is read from the
 * one [config] that [PlannerImpl] reads too: nothing is configured here but [TiedSelectList]. `ColumnFirstPlannerSpec` compares the plans of
 * the two, so that an upgrade of Calcite shows what has moved.
 *
 * As with every [Planner]: one statement, one planner. [transform][Planner.transform] is not served, nothing calls it.
 */
internal class ColumnFirstPlanner(
    private val config: FrameworkConfig,
) : PlannerImpl(config) {
    private val connection = connectionOf(config)
    private lateinit var validator: SqlValidator
    private lateinit var validated: SqlNode

    override fun validate(sqlNode: SqlNode): SqlNode {
        val catalog = catalog()
        validator =
            ColumnFirstValidator(
                SqlOperatorTables.chain(config.operatorTable, catalog),
                catalog,
                typeFactory,
                config.sqlValidatorConfig
                    .withDefaultNullCollation(connection.defaultNullCollation())
                    .withLenientOperatorLookup(connection.lenientOperatorLookup())
                    .withConformance(connection.conformance())
                    .withIdentifierExpansion(true),
            )
        validated =
            try {
                validator.validate(sqlNode)
            } catch (e: RuntimeException) {
                throw ValidationException(e)
            }
        return validated
    }

    override fun validateAndGetType(sqlNode: SqlNode): Pair<SqlNode, RelDataType> {
        val node = validate(sqlNode)
        return Pair.of(node, validator.getValidatedNodeType(node))
    }

    override fun getParameterRowType(): RelDataType = validator.getParameterRowType(validated)

    override fun rel(sql: SqlNode): RelRoot {
        val planner = VolcanoPlanner(config.costFactory, config.context)
        RelOptUtil.registerDefaultRules(planner, connection.materializationsEnabled(), Hook.ENABLE_BINDABLE.get(false))
        planner.executor = config.executor
        val traits = config.traitDefs
        if (traits == null) {
            planner.addRelTraitDef(ConventionTraitDef.INSTANCE)
            if (CalciteSystemProperty.ENABLE_COLLATION_TRAIT.value()) {
                planner.addRelTraitDef(RelCollationTraitDef.INSTANCE)
            }
        } else {
            traits.forEach(planner::addRelTraitDef)
        }
        val cluster = RelOptCluster.create(planner, RexBuilder(typeFactory))
        val conversion =
            config.sqlToRelConverterConfig.withTrimUnusedFields(false).withRelBuilderFactory(TiedSelectList.FACTORY)
        val converter =
            SqlToRelConverter(this, validator, catalog(), cluster, config.convertletTable, conversion)
        val root = converter.convertQuery(validated, false, true)
        val flat = root.withRel(converter.flattenTypes(root.rel, true))
        val builder = conversion.relBuilderFactory.create(cluster, null)
        return flat.withRel(ConstantGroups.decorrelate(KeptIn.restore(flat.rel), builder))
    }

    private fun catalog(): CalciteCatalogReader {
        val schema = requireNotNull(config.defaultSchema)
        val root: SchemaPlus = generateSequence(schema) { it.parentSchema }.last()
        val path = CalciteSchema.from(schema).path(null)
        return CalciteCatalogReader(CalciteSchema.from(root), path, typeFactory, connection)
    }

    private companion object {
        fun connectionOf(config: FrameworkConfig): CalciteConnectionConfig {
            val given =
                config.context
                    .maybeUnwrap(CalciteConnectionConfigImpl::class.java)
                    .orElse(CalciteConnectionConfig.DEFAULT as CalciteConnectionConfigImpl)
            val parser = config.parserConfig
            return listOf(
                CalciteConnectionProperty.CASE_SENSITIVE to parser.caseSensitive(),
                CalciteConnectionProperty.CONFORMANCE to parser.conformance(),
            ).fold(given) { connection, (property, value) ->
                if (connection.isSet(property)) connection else connection.set(property, value.toString())
            }
        }
    }
}
