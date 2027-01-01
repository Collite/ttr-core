// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.framework

import org.tatrman.plan.v1.SchemaCode
import org.tatrman.plan.v1.schemaCodeToToken
import org.apache.calcite.config.CalciteConnectionConfig
import org.apache.calcite.config.CalciteConnectionProperty
import org.apache.calcite.config.Lex
import org.apache.calcite.config.NullCollation
import org.apache.calcite.plan.Contexts
import org.apache.calcite.schema.SchemaPlus
import org.apache.calcite.sql.parser.SqlParser
import org.apache.calcite.sql.validate.SqlValidator
import org.apache.calcite.sql2rel.SqlToRelConverter
import org.apache.calcite.tools.FrameworkConfig
import org.apache.calcite.tools.Frameworks
import org.apache.calcite.tools.Planner
import org.apache.calcite.tools.RelBuilder
import org.tatrman.translator.functions.CalciteOperatorTables
import org.tatrman.translator.functions.FunctionCatalog
import org.tatrman.translator.parser.impl.CalciteExtParserImpl
import org.tatrman.translator.schema.SchemaPlusAdapter

/**
 * Per-query Calcite framework lifecycle holder.
 *
 * Calcite engagement rule #2: a [Planner] is single-use. The planner's internal
 * state (cluster, RelOptUtil caches, validator) cannot be reused across
 * compilations without subtle correctness bugs. Construct a fresh
 * [TranslatorFramework] for every query, call [newPlanner] / [newRelBuilder] at
 * most once per stage, and discard the framework after the query completes.
 *
 * This class is intentionally thin — it is the place where the rest of the
 * codebase obtains a planner so that the rule is enforced by convention.
 */
class TranslatorFramework(
    val model: ModelHandle,
    val schemaCode: SchemaCode = DEFAULT_SCHEMA_CODE,
    val namespace: String = DEFAULT_NAMESPACE,
) {
    val schemaPlusAdapter = SchemaPlusAdapter(model)

    val rootSchema: SchemaPlus =
        Frameworks.createRootSchema(true).also {
            if (model.namespaces(SchemaCode.DB).isNotEmpty()) it.add("db", schemaPlusAdapter.db)
            if (model.namespaces(SchemaCode.ER).isNotEmpty()) it.add("er", schemaPlusAdapter.er)
            if (model.namespaces(SchemaCode.OBJ).isNotEmpty()) it.add("obj", schemaPlusAdapter.obj)
        }

    private val operatorTable = CalciteOperatorTables.forModel(model, schemaCode, namespace)

    /**
     * TF-P5 — the wire-name catalog matching this framework's operator table: a plan decoded here
     * resolves the model-declared functions the parse resolved.
     */
    val functionCatalog: FunctionCatalog by lazy { FunctionCatalog.forTable(operatorTable) }

    private val frameworkConfig: FrameworkConfig =
        Frameworks
            .newConfigBuilder()
            // CalciteExtParser (decision D7) — use the generated custom parser so the T-SQL
            // extension productions (COLLATE / DATEADD / (TRY_)CONVERT) parse; `SqlParser.parseQuery`
            // uses the same factory so schema detection stays aligned with the validator.
            .parserConfig(
                SqlParser
                    .config()
                    .withLex(Lex.MYSQL_ANSI)
                    .withParserFactory(CalciteExtParserImpl.FACTORY),
            )
            // Operator resolution: our custom overrides (COLLATE + faithful CONVERT/TRY_CONVERT) and
            // the grounding catalog chain FIRST, then STANDARD + the MS SQL / PostgreSQL library
            // operator tables (loaded wholesale via SqlLibraryOperatorTableFactory) — so the full
            // T-SQL function surface (CONCAT, IIF, ISNULL, LEFT/RIGHT, LEN, DATEADD, …) resolves and
            // validates, while our custom operators win any name collision. See
            // [CalciteOperatorTables.permissiveUnion] for the ordering + the "don't double-chain
            // SqlStdOperatorTable" rationale.
            // TF-P5 (G C1) — the functions the model declares chain first ([CalciteOperatorTables.forModel]).
            .operatorTable(operatorTable)
            // TF-P3.S1 — TIMESTAMP/TIME precision up to 7 (T-SQL datetime2/time), and a decimal up to 38 digits; see [TsqlTypeSystem].
            .typeSystem(TsqlTypeSystem)
            // Two exact numbers that meet keep their own types; see [ImpliedNumericCasts].
            .convertletTable(ImpliedNumericCasts)
            // TF-P2.S2 (G A8; contracts §3.6) — source SQL is T-SQL, which sorts NULLs FIRST ascending
            // and LAST descending (`NullCollation.LOW`). Calcite's default (`HIGH`) gave every sort key
            // the opposite direction, so the MSSQL dialect (also LOW) "corrected" it with a
            // `CASE WHEN x IS NULL THEN 1 ELSE 0 END, x` prefix — changing the query's order from what
            // its author wrote. The emulation now fires only for an explicit NULLS FIRST/LAST that
            // disagrees with the target dialect.
            // `PlannerImpl` builds its validator from `sqlValidatorConfig` but then OVERWRITES the null
            // collation with the connection config it unwraps from the context (1.41
            // `PlannerImpl.createSqlValidator`) — so the context carries it; the validator config is
            // set too for any path that reads it directly.
            // T-SQL string→datetime operand coercion (`DATEDIFF(day, '19000101', …)`), see
            // [TsqlTypeCoercion]. PlannerImpl keeps the factory when it re-derives the config.
            .sqlValidatorConfig(
                SqlValidator.Config.DEFAULT
                    .withDefaultNullCollation(NullCollation.LOW)
                    .withTypeCoercionFactory(TsqlTypeCoercion.FACTORY),
            )
            // The TTR stamps that ride Calcite as hints (`condition_required`, `expanded_from`) must be known to the
            // cluster, or a correlated sub-query's decorrelation fails on them: [TtrHintStrategies].
            .sqlToRelConverterConfig(SqlToRelConverter.config().withHintStrategyTable(TtrHintStrategies.TABLE))
            .context(
                Contexts.of(
                    CalciteConnectionConfig.DEFAULT.set(
                        CalciteConnectionProperty.DEFAULT_NULL_COLLATION,
                        NullCollation.LOW.name,
                    ),
                ),
            ).defaultSchema(
                rootSchema
                    .subSchemas()
                    .get(schemaCodeToToken(schemaCode))
                    ?.let { topLevel ->
                        if (namespace.isNotEmpty()) {
                            topLevel.subSchemas().get(namespace) ?: topLevel
                        } else {
                            topLevel
                        }
                    }
                    ?: rootSchema,
            ).build()

    /**
     * Hand back a fresh [Planner] for a single query stage. Callers must NOT
     * reuse the returned instance beyond the stage that constructed it.
     */
    fun newPlanner(): Planner = Frameworks.getPlanner(frameworkConfig)

    /**
     * Hand back a fresh [RelBuilder] anchored to the framework's root schema.
     */
    fun newRelBuilder(): RelBuilder =
        RelBuilder.create(frameworkConfig).also { it.cluster.hintStrategies = TtrHintStrategies.TABLE }

    companion object {
        val DEFAULT_SCHEMA_CODE = SchemaCode.DB
        const val DEFAULT_NAMESPACE = "dbo"
    }
}
