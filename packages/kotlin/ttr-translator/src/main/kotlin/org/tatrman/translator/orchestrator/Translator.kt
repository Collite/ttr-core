// SPDX-License-Identifier: Apache-2.0
package org.tatrman.translator.orchestrator

import org.tatrman.plan.v1.PlanNode
import org.tatrman.translate.v1.Language
import org.tatrman.plan.v1.SchemaCode
import org.tatrman.translate.v1.SqlDialect as SqlDialectProto
import org.tatrman.translator.codec.dfdsl.DfDslCodec
import org.tatrman.translator.codec.dfdsl.DfDslParseException
import org.tatrman.translator.codec.dfdsl.DfDslUnparseException
import org.tatrman.translator.codec.sql.BareJoinMarker
import org.tatrman.translator.codec.sql.PostgresTableNameCollision
import org.tatrman.translator.codec.sql.RelToSqlUnparser
import org.tatrman.translator.codec.sql.ModelJoinRewriter
import org.tatrman.translator.codec.sql.SqlValidationError
import org.tatrman.translator.codec.sql.SqlValidator
import org.tatrman.translator.codec.sql.StoreDmlUnparser
import org.tatrman.translator.codec.sql.LimitByName
import org.tatrman.translator.codec.sql.PreParseRails
import org.tatrman.translator.codec.sql.TableHintSpec
import org.tatrman.translator.codec.sql.ValidateResult
import org.tatrman.translator.codec.sql.bound
import org.tatrman.translator.functions.TsqlPlusLowering
import org.tatrman.translator.codec.transdsl.TransDslCodec
import org.tatrman.translator.codec.transdsl.TransDslParseException
import org.tatrman.translator.codec.transdsl.TransDslUnparseException
import org.apache.calcite.rel.RelNode
import org.apache.calcite.sql.util.SqlShuttle
import org.slf4j.LoggerFactory
import org.tatrman.translator.detect.SchemaDecision
import org.tatrman.translator.detect.SchemaDetector
import org.tatrman.translator.framework.ModelHandle
import org.tatrman.translator.framework.NumberBesideDate
import org.tatrman.translator.framework.TranslatorFramework
import org.tatrman.translator.joiner.JoinerMessages
import org.tatrman.translator.joiner.JoinerLogical
import org.tatrman.translator.joiner.JoinerPhysical
import org.tatrman.translator.params.FoundParameterTypes
import org.tatrman.translator.params.KindsInCase
import org.tatrman.translator.params.ParameterBridge
import org.tatrman.translator.params.ParameterInStringLiteralException
import org.tatrman.translator.params.ParameterPairs
import org.tatrman.translator.params.PositionalParameters
import org.tatrman.translator.params.PreparedSql
import org.tatrman.translator.params.SqlParam
import org.tatrman.translator.params.UndeclaredParameter
import org.tatrman.translator.schema.ExpandLogicalBodies
import org.tatrman.translator.schema.ExpandLogicalBodiesResult
import org.tatrman.translator.schema.MapToPhysical
import org.tatrman.translator.schema.MapToPhysicalResult
import org.tatrman.translator.schema.Resolve
import org.tatrman.translator.schema.Unfold
import org.tatrman.translator.schema.UnfoldResult
import org.tatrman.translator.wire.PlanNodeDecoder
import org.tatrman.translator.wire.PlanNodeEncoder

/**
 * Public-facing entry point for the query-translator library.
 *
 * Composes the per-stage building blocks into the four Translator RPC shapes
 * defined by `org.tatrman.translate.v1`:
 *
 *   - [parseToRelNode]     PARSE → TO_REL → RESOLVE → UNFOLD → EXPAND_JOINS-logical →
 *                          (MAP_TO_PHYSICAL → EXPAND_JOINS-physical when `targetSchema = DB`).
 *                          REL_NODE re-entry skips PARSE / TO_REL but runs the same stage chain.
 *   - [unparseFromRelNode] OPTIMIZE → TO_AST → UNPARSE. Rejects pre-physical plans (any
 *                          `Scan(ER, ...)` leaf) with `unparse_rejects_pre_physical` — REL_NODE
 *                          target exempt (proto bytes round-trip losslessly).
 *   - [translate]          chains the two halves
 *   - [explain]            captures per-stage artefacts
 *
 * **Engine assertions (ttr-core#159).** Calcite reports a broken internal invariant with an
 * [AssertionError] (`RexLiteral.getValueAs`, `Util.unexpected`, `RexChecker` under `-ea`,
 * `RelDecorrelator`, …). It is an `Error`, so a `catch (Exception)` lets it escape: a gRPC caller
 * sees a bare `UNKNOWN` and nothing is logged. Every boundary below catches it next to `Exception`,
 * logs it and returns the same structured failure.
 *
 * Every front-half stage is **semantically idempotent**, so REL_NODE re-entry from a previously
 * returned `target=ER` plan safely re-runs the chain to produce the `target=DB` form (the
 * two-half pipeline pattern the validator's pass-1 / pass-2 design depends on).
 *
 * Rule #2 reminder: each public call constructs a fresh [TranslatorFramework]
 * (and thus a fresh Calcite [org.apache.calcite.tools.Planner] etc.) — the
 * library never reuses planner state across calls.
 */
class Translator(
    private val model: ModelHandle,
) {
    private val log = LoggerFactory.getLogger(Translator::class.java)

    /**
     * @param queryRefs for TransDSL only — a map of `query_ref` string → resolved canonical
     *   [PlanNode] (the caller fetches these from the metadata service first; see
     *   [org.tatrman.translator.codec.transdsl.TransDslCodec.parse]). `null` keeps the legacy
     *   placeholder behaviour. Ignored for SQL / RelNode / DataFrame-DSL sources.
     * @param parameters the typed parameter bindings carried alongside the query
     *   (`PipelineContext.parameters`). For SQL sources with a non-empty list, the `{name}`
     *   placeholders in `source` are rewritten to Calcite positional `?` via [ParameterBridge]
     *   and each `?` is pre-typed from the declared `type` via `ParameterTyper`. Empty (the
     *   default) keeps the verbatim-SQL behaviour — `{…}` is left untouched so free-SQL using
     *   JDBC escapes / literal curlies is unaffected. Ignored for RelNode / TransDSL / DF-DSL.
     * @param strictLane LQ (contract L-7) — parse a **saved query** in the lane it is declared in.
     *   `true` runs [SchemaDetector] even though [sourceSchema] is stated (a lenient parse skips it)
     *   and refuses anything the detector does not `CONFIRM`: `mixed_lanes` when the body reads
     *   entities and tables together, `lane_mismatch` otherwise (the other lane, unknown names, no
     *   stated lane, or a body that names nothing) — both name the offending identifiers. A saved-query
     *   reference (`obj.query.<name>`) counts by what it unfolds to, checked on the plan. A query
     *   stated `ER` (a logical query) with [parameters] is `logical_query_parameters` (ruling LQ-5).
     *   A body that does not parse keeps the parser's own error. SQL only. Default `false` keeps
     *   every existing caller byte-identical; the metadata workers set it for saved queries.
     * @param expandLogicalBodies LQ (contract L-8) — end the ER half with EXPAND_LOGICAL_BODIES: every entity
     *   stacked on a logical query (a saved query over entities, stored at the ER level) is expanded in place
     *   under a boundary Project stamped `expanded_from = <entity>`, so a validator's ER pass sees — and can
     *   secure — the entities the body reads. Applies when [targetSchema] is `ER` (the first call of the
     *   two-half pipeline); with a `DB` target MAP_TO_PHYSICAL inlines the bodies anyway and the option is a
     *   no-op. Default `false`: byte-identical to today. See [org.tatrman.translator.schema.ExpandLogicalBodies].
     * @param refuseUnconditionedBareJoins ttr-server#232 — refuse a SQL statement with a **bare** join (`JOIN` with no
     *   `ON`) that stays a Cartesian product: the model's relations cannot condition it (none, more than one, or one
     *   with no join pairs), and the physical stage cannot condition it from a table foreign key either. Failure
     *   `join_unconditioned` ([org.tatrman.translator.joiner.JoinerMessages.UNCONDITIONED]), naming the join's sides
     *   and why. The comma list and `CROSS JOIN` are the author's own Cartesian products and keep their warning; so
     *   does a bare join the physical stage conditions. A bare INNER join its WHERE conditions (a comparison between
     *   its two sides) is the author's join, and is not refused; its plan is the one this option off gives
     *   ([BareJoinMarker.lift]). The SQL carrier marks each bare join it leaves unconditioned
     *   (`JoinNode.condition_required`) and the refusal is decided per join where the physical stage runs: on this
     *   call for a `DB` target; for an `ER` target (the first call of the two-half pipeline) the plan carries the mark,
     *   and the REL_NODE re-entry refuses on it — whatever its own value of this option, which only SQL reads. Default
     *   `false`: no mark, and the join stays a Cartesian product with its `JOIN_*` warning, byte-identical to today.
     *
     * `@JvmOverloads` keeps the explicit-argument 0.11.x JVM signatures (callers that pass every argument, e.g.
     * Java). A Kotlin caller compiled against 0.11.x that omitted a defaulted argument goes through the
     * synthetic `$default` method, whose signature changed — it must be recompiled (consumers are, at the pin bump).
     */
    @JvmOverloads
    fun parseToRelNode(
        source: String,
        sourceLanguage: Language,
        targetSchema: SchemaCode = SchemaCode.DB,
        queryRefs: Map<String, PlanNode>? = null,
        sourceSchema: SchemaCode = SchemaCode.SCHEMA_CODE_UNSPECIFIED,
        parameters: List<SqlParam> = emptyList(),
        strictLane: Boolean = false,
        expandLogicalBodies: Boolean = false,
        refuseUnconditionedBareJoins: Boolean = false,
    ): ParseResult =
        try {
            // Promote Calcite's default literal charset to UTF-8 before any Calcite class loads
            // (else Czech literals outside Latin-1 fail to encode). Idempotent; see CalciteCharset.
            org.tatrman.translator.framework.CalciteCharset
                .ensureUtf8()
            when (sourceLanguage) {
                Language.SQL ->
                    parseSql(
                        source,
                        targetSchema,
                        sourceSchema,
                        parameters,
                        strictLane,
                        expandLogicalBodies,
                        refuseUnconditionedBareJoins,
                    )
                Language.REL_NODE -> parseRelNodeBytes(source, targetSchema, expandLogicalBodies)
                Language.TRANSFORMATION_DSL -> parseTransDsl(source, queryRefs)
                Language.DATAFRAME_DSL -> parseDfDsl(source)
                Language.LANGUAGE_UNSPECIFIED,
                Language.UNRECOGNIZED,
                ->
                    ParseResult.Failure(
                        code = "language_unspecified",
                        message = "Source language must be set; got '$sourceLanguage'",
                    )
            }
        } catch (ex: Exception) {
            return ParseResult.Failure(
                code = "parse_exception",
                message = "Error parsing source: ${ex.message}",
            )
        } catch (ex: AssertionError) {
            // An engine assertion (see the class KDoc): always an engine bug, so unlike the above, log it.
            log.error("Parse failed on an engine assertion (sourceLanguage={})", sourceLanguage, ex)
            return ParseResult.Failure(
                code = "parse_exception",
                message = "Error parsing source: ${ex.message}",
            )
        }

    fun unparseFromRelNode(
        plan: PlanNode,
        targetLanguage: Language,
        targetDialect: SqlDialectProto,
        optimize: Boolean = true,
        parameters: List<org.tatrman.plan.v1.ParameterBinding> = emptyList(),
    ): UnparseResult {
        // Promote Calcite's default literal charset to UTF-8 before any Calcite class loads —
        // the unparse half (Optimizer / RelToSql) can be the first Calcite touch (e.g. warm-up,
        // UnparseFromRelNode RPC). Idempotent; see CalciteCharset.
        org.tatrman.translator.framework.CalciteCharset
            .ensureUtf8()
        if (ProcedureCalls.nestedIn(plan)) {
            return UnparseResult.Failure(ProcedureCalls.NESTED, ProcedureCalls.NESTED_MESSAGE)
        }
        // F-2 invariant: pre-physical plans (still containing `Scan(ER, ...)`) cannot reach the
        // unparser — the two-half pipeline expects MAP_TO_PHYSICAL to have run. REL_NODE target
        // is exempt because the proto bytes round-trip losslessly (callers using REL_NODE for
        // inspection / debugging should still be able to see ER trees).
        if (targetLanguage != Language.REL_NODE && containsErScan(plan)) {
            return UnparseResult.Failure(
                code = "unparse_rejects_pre_physical",
                message = "Plan contains `Scan(ER, ...)` nodes; run MAP_TO_PHYSICAL before unparsing",
            )
        }
        val textTarget =
            targetLanguage == Language.SQL ||
                targetLanguage == Language.TRANSFORMATION_DSL ||
                targetLanguage == Language.DATAFRAME_DSL
        if (textTarget && plan.hasProcedureCall()) {
            return UnparseResult.Failure(ProcedureCalls.NO_TEXT, ProcedureCalls.noTextMessage(plan))
        }
        if (textTarget) LimitByName.inPlan(plan)?.let { return UnparseResult.Failure(LimitByName.CODE, it) }
        return when (targetLanguage) {
            Language.SQL -> unparseSql(plan, targetDialect, optimize, parameters)
            Language.TRANSFORMATION_DSL -> unparseTransDsl(plan)
            Language.DATAFRAME_DSL -> unparseDfDsl(plan)
            Language.REL_NODE -> unparseRelNodeBytes(plan)
            Language.LANGUAGE_UNSPECIFIED,
            Language.UNRECOGNIZED,
            ->
                UnparseResult.Failure(
                    code = "language_unspecified",
                    message = "Target language must be set; got '$targetLanguage'",
                )
        }
    }

    /** True if [plan] contains any `ScanNode` whose qname's schema_code is [SchemaCode.ER]. */
    private fun containsErScan(plan: PlanNode): Boolean =
        when (plan.nodeCase) {
            PlanNode.NodeCase.SCAN -> plan.scan.getObject().schemaCode == SchemaCode.ER
            PlanNode.NodeCase.PROJECT ->
                containsErScan(plan.project.input) ||
                    plan.project.expressionsList.any { exprContainsErScan(it.expression) }
            PlanNode.NodeCase.FILTER ->
                containsErScan(plan.filter.input) || exprContainsErScan(plan.filter.condition)
            PlanNode.NodeCase.JOIN ->
                containsErScan(plan.join.left) ||
                    containsErScan(plan.join.right) ||
                    (plan.join.hasCondition() && exprContainsErScan(plan.join.condition))
            PlanNode.NodeCase.AGGREGATE -> containsErScan(plan.aggregate.input)
            PlanNode.NodeCase.SORT -> containsErScan(plan.sort.input)
            PlanNode.NodeCase.LIMIT_OFFSET -> containsErScan(plan.limitOffset.input)
            PlanNode.NodeCase.SUBQUERY -> containsErScan(plan.subquery.subquery)
            PlanNode.NodeCase.UNION -> plan.union.inputsList.any { containsErScan(it) }
            // A Store wrapping an ER SELECT must still trip the pre-physical guard (else the write
            // would slip past MAP_TO_PHYSICAL and blow up at DML unparse).
            PlanNode.NodeCase.STORE -> containsErScan(plan.store.input)
            PlanNode.NodeCase.ROW_WRITES -> plan.rowWrites.rowsList.any { it.target.schemaCode == SchemaCode.ER }
            else -> false
        }

    /** True if [expr] embeds an expression-level subquery whose plan still carries an `Scan(ER)`. */
    private fun exprContainsErScan(expr: org.tatrman.plan.v1.Expression): Boolean =
        when (expr.exprCase) {
            org.tatrman.plan.v1.Expression.ExprCase.SUBQUERY ->
                containsErScan(expr.subquery.subquery) ||
                    expr.subquery.operandsList.any { exprContainsErScan(it) }
            org.tatrman.plan.v1.Expression.ExprCase.FUNCTION ->
                expr.function.operandsList.any { exprContainsErScan(it) }
            org.tatrman.plan.v1.Expression.ExprCase.CAST -> exprContainsErScan(expr.cast.value)
            else -> false
        }

    @JvmOverloads
    fun translate(
        source: String,
        sourceLanguage: Language,
        targetLanguage: Language,
        targetSchema: SchemaCode = SchemaCode.DB,
        targetDialect: SqlDialectProto = SqlDialectProto.MSSQL,
        optimize: Boolean = true,
        queryRefs: Map<String, PlanNode>? = null,
        sourceSchema: SchemaCode = SchemaCode.SCHEMA_CODE_UNSPECIFIED,
        parameters: List<SqlParam> = emptyList(),
        expandLogicalBodies: Boolean = false,
        refuseUnconditionedBareJoins: Boolean = false,
    ): TranslateResult =
        when (
            val parse =
                parseToRelNode(
                    source,
                    sourceLanguage,
                    targetSchema,
                    queryRefs,
                    sourceSchema,
                    parameters,
                    expandLogicalBodies = expandLogicalBodies,
                    refuseUnconditionedBareJoins = refuseUnconditionedBareJoins,
                )
        ) {
            is ParseResult.Failure -> TranslateResult.Failure(parse.code, parse.message)
            is ParseResult.Success ->
                // Intentionally omits the `parameters` arg: the string-only translate RPC produces
                // SQL text for inspection, not an executable bound statement, so no positional
                // binding expansion is needed here (the gRPC unparse path passes bindings).
                when (val unparse = unparseFromRelNode(parse.plan, targetLanguage, targetDialect, optimize)) {
                    is UnparseResult.Failure -> TranslateResult.Failure(unparse.code, unparse.message)
                    is UnparseResult.Success ->
                        TranslateResult.Success(output = unparse.output, plan = parse.plan, warnings = parse.warnings)
                }
        }

    fun explain(
        source: String,
        sourceLanguage: Language,
        targetLanguage: Language = Language.SQL,
        targetDialect: SqlDialectProto = SqlDialectProto.MSSQL,
        refuseUnconditionedBareJoins: Boolean = false,
    ): ExplainResult {
        val stages = mutableListOf<StageArtifact>()
        val parse =
            parseToRelNode(source, sourceLanguage, refuseUnconditionedBareJoins = refuseUnconditionedBareJoins)
        stages += stage("parse_and_to_rel", parse.toString())
        // MJ — what the engine actually joined (contracts §4): the statement after ModelJoinRewriter, or a
        // marker when no bare join was there to condition (also for non-SQL sources and REL_NODE re-entry).
        stages += stage("model_joins", parse.modelJoinsSql ?: "(no bare joins)")
        if (parse is ParseResult.Failure) {
            return ExplainResult(stages = stages, finalOutput = null, finalError = parse.message)
        }
        val parseSuccess = parse as ParseResult.Success
        val unparse = unparseFromRelNode(parseSuccess.plan, targetLanguage, targetDialect)
        stages += stage("optimize_and_unparse", unparse.toString())
        return when (unparse) {
            is UnparseResult.Success -> ExplainResult(stages = stages, finalOutput = unparse.output, finalError = null)
            is UnparseResult.Failure -> ExplainResult(stages = stages, finalOutput = null, finalError = unparse.message)
        }
    }

    private fun parseSql(
        source: String,
        targetSchema: SchemaCode,
        sourceSchema: SchemaCode,
        parameters: List<SqlParam>,
        strictLane: Boolean = false,
        expandLogicalBodies: Boolean = false,
        refuseUnconditionedBareJoins: Boolean = false,
    ): ParseResult {
        // LQ (L-2, L-7) — a strict saved-query parse needs its lane; a logical query takes no parameters.
        if (strictLane) {
            if (sourceSchema == SchemaCode.SCHEMA_CODE_UNSPECIFIED) {
                return ParseResult.Failure(
                    code = LANE_MISMATCH,
                    message =
                        "a strict saved-query parse needs the lane the query is declared in (er or db); " +
                            "none stated",
                )
            }
            if (sourceSchema == SchemaCode.ER && parameters.isNotEmpty()) {
                return ParseResult.Failure(
                    code = LOGICAL_QUERY_PARAMETERS,
                    message =
                        "a logical query (er lane) takes no parameters; got ${parameters.joinToString { it.name }} " +
                            "— a parametrized query stays a db query",
                )
            }
        }
        val textSource = PreParseRails.prepare(source)
        val preSource = textSource.cleanedSql
        val hintsByTable = textSource.hintsByTable
        // Parameter rail: when typed bindings are supplied, rewrite `{name}` → Calcite positional
        // `?` BEFORE anything parses the SQL (schema detection AND validation must see `?`, never
        // the raw `{name}` token — the latter is what produced the opaque "Incorrect syntax near
        // LIKE" parse errors for pattern queries). The bridge throws on a `{name}` with no matching
        // binding; surface that as a precise `parameter_unknown` rather than a generic parse error.
        // No bindings → leave `source` verbatim (free-SQL with JDBC escapes / literal `{` is
        // unaffected, since the bridge would otherwise treat any `{…}` as a placeholder).
        val prepared: PreparedSql? =
            if (parameters.isNotEmpty()) {
                try {
                    ParameterBridge.prepareSqlForCalcite(preSource, parameters)
                } catch (ex: ParameterInStringLiteralException) {
                    // TF-P4 (G C2) — a declared `{name}` in a literal the bridge cannot rewrite
                    // (`'a {x} b'`): distinct code, so the author gets the CONCAT hint rather
                    // than a misleading "unknown parameter".
                    return ParseResult.Failure(
                        code = "parameter_in_string_literal",
                        message = ex.message ?: "Parameter placeholder inside a SQL string literal",
                    )
                } catch (ex: IllegalArgumentException) {
                    return ParseResult.Failure(
                        code = "parameter_unknown",
                        message = ex.message ?: "SQL references an undeclared parameter",
                    )
                }
            } else {
                null
            }
        val effectiveSql = prepared?.sql ?: preSource
        val limits = LimitByName.InText.of(effectiveSql, prepared?.parameterOrder.orEmpty())
        limits.withoutName()?.let { return ParseResult.Failure(LimitByName.CODE, it) }
        // LQ (L-7) — the strict lane gate, on the SQL the validator will see (rails applied, `{name}` → `?`).
        // The detector reads only FROM clauses and leaves saved-query references (`obj.query.<name>`) out of
        // its verdict. NOT_APPLICABLE (no lane names there — the lane may sit in a sub-query or an unfolded
        // saved query — or a body the detector cannot parse) is no verdict: the parse below decides — its
        // error stands — and the plan-level check in runFrontHalfStages proves the lane (laneCheck).
        if (strictLane) {
            val lane =
                SchemaDetector.detect(
                    effectiveSql,
                    Language.SQL,
                    sourceSchema,
                    model,
                    savedQueryRefsNeutral = true,
                )
            when (lane.decision) {
                SchemaDecision.CONFIRMED, SchemaDecision.NOT_APPLICABLE -> Unit
                else -> return laneFailure(lane, sourceSchema)
            }
        }
        // Calcite's default schema for resolving unqualified identifiers.
        //   - explicit `sourceSchema`               → honour it (the caller knows the catalog).
        //   - UNSPECIFIED + identifiers resolve to a
        //     single schema                         → derive it from the query content, so a
        //     caller that built ER-level SQL but forgot to set `source_schema` doesn't get a
        //     spurious "object not found" against `db`. This mirrors what query-runner does up
        //     front via the DetectSourceSchema RPC, run inline here so any direct
        //     ParseToRelNode / Translate caller self-heals.
        //   - UNSPECIFIED + inconclusive            → fall back to `targetSchema`, preserving
        //     query-runner's single-knob two-pass (pass 1 sends target=ER ⇒ er catalog; pass 2
        //     re-enters with REL_NODE which doesn't take this code path).
        // When the caller left `source_schema` UNSPECIFIED we try to derive the catalog from the
        // query's own tables. `detected == null` means detection was inconclusive (AMBIGUOUS /
        // MIXED / UNKNOWN / unparseable) — we then guess via `targetSchema` but flag the guess as
        // auto-correctable below, since a validation failure may just mean we picked wrong.
        val detected: SchemaCode? =
            if (sourceSchema == SchemaCode.SCHEMA_CODE_UNSPECIFIED) detectCatalogSchema(effectiveSql) else null
        val catalogSchema =
            when {
                sourceSchema != SchemaCode.SCHEMA_CODE_UNSPECIFIED -> sourceSchema
                detected != null -> detected
                else -> targetSchema
            }
        val autoCorrectEligible = sourceSchema == SchemaCode.SCHEMA_CODE_UNSPECIFIED && detected == null
        log.debug("Detected catalog schema: $catalogSchema for source: $effectiveSql")

        // A TranslatorFramework is single-use (its planner/validator/cluster cannot be shared
        // across compilations). The typed-parameter fallback below needs a second compilation, so
        // build a fresh framework per validation attempt rather than reusing one.
        fun newFramework(schema: SchemaCode): TranslatorFramework =
            when (schema) {
                SchemaCode.ER -> TranslatorFramework(model, SchemaCode.ER, "entity")
                SchemaCode.OBJ -> TranslatorFramework(model, SchemaCode.OBJ, "query")
                else -> TranslatorFramework(model) // DB / UNSPECIFIED → db.dbo defaults
            }

        // Validate `effectiveSql` against one candidate [schema]'s catalog, with the typed-parameter
        // fallback: a bare `?` is untypeable in contexts Calcite can't infer — chiefly inside `||` /
        // `CONCAT`, whose operand-type inference is null, so `s_store_id LIKE {x} || '%'` fails with
        // "Illegal use of dynamic parameter". Retry once with each placeholder wrapped as
        // `CAST(? AS <type>)` from its declared type; ParameterTyper unwraps the synthetic cast
        // post-validation so the executed SQL stays cast-free. Only attempt when typed parameters
        // were supplied, and keep the ORIGINAL error if the typed retry also fails — it diagnoses
        // the author's SQL, not the crutch. Only where the retry asks for a parameter's type is its error the better one.
        // MJ (model joins, contracts §1) — the SQL carrier runs only for ER-catalog validations; the DB
        // catalog has no relations to draw on (FK-conditioned bare joins are gated v2). One fresh
        // rewriter per attempt (a SqlShuttle is single-use); `lastRewrittenSql` feeds the DEBUG log and the
        // `explain` stage whether the validation then succeeds or not.
        fun preValidation(schema: SchemaCode): List<ModelJoinRewriter> =
            if (schema == SchemaCode.ER) {
                listOf(ModelJoinRewriter(model, "entity", markUnconditioned = refuseUnconditionedBareJoins))
            } else {
                emptyList()
            }

        fun attempt(
            schema: SchemaCode,
            sql: String,
            marks: List<SqlShuttle> = emptyList(),
            inCasts: Boolean = false,
        ): Attempt {
            val framework = newFramework(schema)
            val rewriters = preValidation(schema)
            val names = prepared?.parameterOrder.orEmpty()
            val result =
                SqlValidator.validateAndConvert(framework.newPlanner(), sql, rewriters + marks, names, inCasts)
            val modelJoinsSql = rewriters.firstNotNullOfOrNull { it.lastRewrittenSql }
            if (modelJoinsSql != null) log.debug("Model joins rewrote SQL: $modelJoinsSql")
            return Attempt(result, framework, modelJoinsSql)
        }

        fun validateAgainst(schema: SchemaCode): Attempt {
            val hasParameters = prepared != null && prepared.parameterOrder.isNotEmpty()
            val marks =
                prepared
                    ?.takeIf { hasParameters }
                    ?.let { listOf(ParameterPairs.beforeTypes(), NumberBesideDate.Marker(it)) }
            val first = attempt(schema, effectiveSql, marks.orEmpty())
            return when (first.result) {
                is ValidateResult.Success -> first
                is ValidateResult.Failure ->
                    if (hasParameters) {
                        // No parser takes a cast as a limit, so that `?` stays bare.
                        val typed =
                            ParameterBridge.prepareSqlForCalcite(
                                preSource,
                                parameters,
                                typed = true,
                                bare = limits.places,
                            )

                        fun retryWith(kinds: KindsInCase) =
                            attempt(
                                schema,
                                typed.sql,
                                listOf(UndeclaredParameter.Marker(typed, kinds), ParameterPairs.ofUndeclared()),
                                inCasts = true,
                            )
                        val kinds = KindsInCase()
                        val united = retryWith(kinds)
                        val besideTwoKinds = kinds.besideTwoKinds()
                        val retry =
                            besideTwoKinds
                                .takeIf { it.isNotEmpty() }
                                ?.let { retryWith(KindsInCase(left = it)) }
                                ?.takeIf { it.result is ValidateResult.Success }
                                ?: united
                        val error = (retry.result as? ValidateResult.Failure)?.error
                        if (error == null || error.asksForType || error.isNumberBesideDate) {
                            retry
                        } else {
                            // Another `?` without a type can hide the limit from the first try; the retry gets as far as that.
                            val limit =
                                limits.notTaken(first.result.error.message)
                                    ?: LimitByName.InText.of(typed.sql, typed.parameterOrder).notTaken(error.message)
                            limit?.let {
                                first.copy(result = ValidateResult.Failure(SqlValidationError(LimitByName.CODE, it)))
                            } ?: first
                        }
                    } else {
                        first
                    }
            }
        }

        var (validated, validatedFramework, modelJoinsSql) = validateAgainst(catalogSchema)
        // Schema auto-correction. When the caller left `source_schema` UNSPECIFIED and content
        // detection was inconclusive, we validated against the `targetSchema` guess; a failure there
        // may just mean the source's tables live in the OTHER catalog (e.g. query-runner's pass-1
        // sends target=ER but the SQL reads db tables). Retry against the remaining considered
        // schema(s) and adopt the first that validates — this completes the detection the parser
        // couldn't. The original error is kept when none succeed, so genuine failures still diagnose
        // the author's SQL rather than reporting a misleading wrong-catalog "object not found".
        if (validated is ValidateResult.Failure && autoCorrectEligible) {
            for (alt in SchemaDetector.CONSIDERED.filter { it != catalogSchema }) {
                val (altResult, altFramework, altModelJoinsSql) = validateAgainst(alt)
                if (altResult is ValidateResult.Success) {
                    log.info(
                        "source_schema was inconclusive; auto-corrected catalog to {} after {} validation failed",
                        alt,
                        catalogSchema,
                    )
                    validated = altResult
                    validatedFramework = altFramework
                    modelJoinsSql = altModelJoinsSql
                    break
                }
            }
        }
        log.debug("Detected framework schema: $validatedFramework for source: $effectiveSql")
        return when (val v = validated) {
            is ValidateResult.Failure -> ParseResult.Failure(v.error.code, v.error.message, modelJoinsSql)
            is ValidateResult.Success -> {
                // ttr-server#232 — the SQL carrier's marks move onto their joins as hints before any rel pass.
                val rel = if (refuseUnconditionedBareJoins) BareJoinMarker.lift(v.rel) else v.rel
                val r =
                    runFrontHalfStages(
                        rel,
                        validatedFramework,
                        targetSchema,
                        prepared,
                        hintsByTable = hintsByTable,
                        expandLogicalBodies = expandLogicalBodies,
                        strictLane = if (strictLane) sourceSchema else null,
                    )
                when (r) {
                    is ParseResult.Success -> r.copy(modelJoinsSql = modelJoinsSql)
                    is ParseResult.Failure -> r.copy(modelJoinsSql = modelJoinsSql)
                }
            }
        }
    }

    /**
     * LQ (L-2) — the refusal for a strict parse whose lane the detector did not confirm. Names the offending
     * identifiers: per lane for `mixed_lanes`, the other lane's names (or the unknown ones) for `lane_mismatch`.
     */
    private fun laneFailure(
        lane: org.tatrman.translator.detect.SchemaDetectionResult,
        stated: SchemaCode,
    ): ParseResult.Failure {
        fun only(
            schema: SchemaCode,
            other: SchemaCode,
        ): List<String> =
            lane.perTableSchemas
                .filter { (_, s) -> schema in s && other !in s }
                .keys
                .sorted()
        val entities = only(SchemaCode.ER, SchemaCode.DB)
        val tables = only(SchemaCode.DB, SchemaCode.ER)
        val statedToken = schemaToken(stated)
        return when (lane.decision) {
            SchemaDecision.MIXED ->
                ParseResult.Failure(
                    code = MIXED_LANES,
                    message =
                        "the query reads entities (${entities.joinToString()}) and tables (${tables.joinToString()}) " +
                            "together; a saved query reads one lane — entities in a logical (er) query, tables in a " +
                            "db query",
                )
            SchemaDecision.UNKNOWN -> {
                val hints =
                    lane.suggestions
                        .filter { it.candidates.isNotEmpty() }
                        .joinToString("") { "; '${it.unknownName}' — did you mean ${it.candidates.joinToString()}?" }
                ParseResult.Failure(
                    code = LANE_MISMATCH,
                    message =
                        "the query names objects that are neither entities nor tables: " +
                            "${lane.unknownTables.joinToString()}$hints",
                )
            }
            else -> {
                val read = if (lane.effectiveSchema == SchemaCode.DB) tables else entities
                val readNoun = laneNoun(lane.effectiveSchema)
                ParseResult.Failure(
                    code = LANE_MISMATCH,
                    message =
                        if (read.isNotEmpty()) {
                            "the query is declared in the $statedToken lane but reads $readNoun: " +
                                "${read.joinToString()}; a saved query reads ${laneNoun(stated)} of the lane " +
                                "it is declared in"
                        } else {
                            "the query is declared in the $statedToken lane but its names do not confirm it " +
                                "(${lane.decision}): ${lane.referencedTables.joinToString()}"
                        },
                )
            }
        }
    }

    /**
     * LQ (L-2) — a strict parse's plan must read its lane and only its lane: an ER-lane plan at least one entity and
     * no table, a DB-lane plan at least one table and no entity — anywhere, expression sub-queries and unfolded
     * saved queries included. Null when it holds; else `mixed_lanes` naming both sets when it reads both lanes, or
     * `lane_mismatch` when it reads only the other lane, or nothing.
     */
    private fun laneCheck(
        plan: PlanNode,
        lane: SchemaCode,
    ): ParseResult.Failure? {
        val entities = sortedSetOf<String>()
        val tables = sortedSetOf<String>()

        org.tatrman.translator.joiner.JoinerPlanWalker.forEachNode(plan) { node ->
            when (node.nodeCase) {
                PlanNode.NodeCase.TABLE_SCAN -> tables += node.tableScan.table.name
                PlanNode.NodeCase.SCAN ->
                    if (node.scan.getObject().schemaCode == SchemaCode.ER) entities += node.scan.getObject().name
                else -> Unit
            }
        }
        val (own, other) = if (lane == SchemaCode.ER) entities to tables else tables to entities
        val otherLane = if (lane == SchemaCode.ER) SchemaCode.DB else SchemaCode.ER
        when {
            other.isEmpty() && own.isNotEmpty() -> return null
            other.isEmpty() ->
                return ParseResult.Failure(
                    code = LANE_MISMATCH,
                    message =
                        "the query names no ${laneNoun(lane)}; a saved query declared in the ${schemaToken(lane)} " +
                            "lane must read ${laneNoun(lane)}",
                )
            own.isEmpty() ->
                return ParseResult.Failure(
                    code = LANE_MISMATCH,
                    message =
                        "the query is declared in the ${schemaToken(lane)} lane but reads ${laneNoun(otherLane)}: " +
                            "${other.joinToString()} — through a sub-query or a referenced saved query; a saved " +
                            "query reads ${laneNoun(lane)} of the lane it is declared in",
                )
        }
        return ParseResult.Failure(
            code = MIXED_LANES,
            message =
                "the query reads entities (${entities.joinToString()}) and tables (${tables.joinToString()}) " +
                    "together — a sub-query or a referenced saved query reads the other lane; a saved query " +
                    "reads one lane — entities in a logical (er) query, tables in a db query",
        )
    }

    private fun laneNoun(schema: SchemaCode): String =
        when (schema) {
            SchemaCode.ER -> "entities"
            SchemaCode.DB -> "tables"
            else -> "objects"
        }

    private fun schemaToken(schema: SchemaCode): String =
        when (schema) {
            SchemaCode.ER -> "er"
            SchemaCode.DB -> "db"
            else -> schema.name.lowercase()
        }

    /** One validation attempt of [parseSql]: the outcome, its (single-use) framework, and the MJ artefact. */
    private data class Attempt(
        val result: ValidateResult,
        val framework: TranslatorFramework,
        val modelJoinsSql: String?,
    )

    /**
     * Derive the catalog schema for [source] from the schemas its own table identifiers belong
     * to (used only when the caller left `source_schema` UNSPECIFIED). Reuses [SchemaDetector] —
     * the same logic query-runner runs via the DetectSourceSchema RPC — so the two stay in sync.
     *
     * Returns the schema only when detection is unambiguous (`AUTODETECTED` — a single candidate
     * schema with no stated schema to confirm/correct). For AMBIGUOUS / UNKNOWN / MIXED /
     * NOT_APPLICABLE it returns `null`, leaving the caller's `targetSchema` fallback to govern —
     * those cases surface their own diagnostics through the DetectSourceSchema path / validator.
     */
    private fun detectCatalogSchema(source: String): SchemaCode? {
        val result =
            SchemaDetector.detect(
                source = source,
                sourceLanguage = Language.SQL,
                statedSchema = SchemaCode.SCHEMA_CODE_UNSPECIFIED,
                model = model,
            )
        return if (result.decision == SchemaDecision.AUTODETECTED) result.effectiveSchema else null
    }

    /**
     * Run the front-half pipeline stages on a [RelNode] and return the encoded result.
     *
     * Stage chain (execution order):
     *   1. **RESOLVE** — always. Field-name attachment + parameter type pre-supply.
     *   2. **Encode** — RelNode → PlanNode. After this point everything is wire-form.
     *   3. **UNFOLD** — always. Inline `obj.query.*` saved-query bodies.
     *      Blocking failures: `query_reference_cycle`, `saved_query_output_mismatch`.
     *   4. **EXPAND_JOINS-logical** — always. Insert relation-based join conditions between
     *       entity scans; warnings on Cartesian fall-through and ambiguity.
     *   5. **MAP_TO_PHYSICAL** — only when `targetSchema = DB` (or UNSPECIFIED, defaulted to DB).
     *       Rewrite entity Scans to physical TableScans.
     *       Blocking failures: `entity_unmapped`, `mapping_kind_not_supported`.
     *   6. **EXPAND_JOINS-physical** — only when `targetSchema = DB`. Insert FK-based conditions
     *       between physical TableScans; "don't double-join" leaves logical-stage conditions intact.
     *       A join still marked `condition_required` and unconditioned after it refuses the parse as
     *       `join_unconditioned` (ttr-server#232; the mark exists only when a SQL parse asked for it).
     *   4b. **EXPAND_LOGICAL_BODIES** (LQ, opt-in) — only when `targetSchema = ER` and
     *       `expandLogicalBodies`: entities stacked on logical queries are expanded in place under a stamped
     *       boundary Project (L-8). Blocking failure: `entity_query_mapping_cycle`.
     *
     * When `targetSchema = ER`, stages 5 and 6 are skipped; the returned plan keeps its ER
     * scans for the two-half pipeline (call-1 produces ER, validator pass 1 runs against it,
     * call-2 re-enters with REL_NODE source and `targetSchema = DB` to finish).
     *
     * Every stage is **semantically idempotent**, so REL_NODE re-entry re-runs the chain safely.
     *
     * Warnings from JoinerLogical / JoinerPhysical ride on [ParseResult.Success.warnings] (MJ, contracts §4);
     * the service maps them to `ResponseMessage` via `JoinerMessages`.
     */
    private fun runFrontHalfStages(
        rel: RelNode,
        framework: TranslatorFramework,
        targetSchema: SchemaCode,
        preparedSql: PreparedSql? = null,
        relNodeNames: Map<Int, String> = emptyMap(),
        relNodeTypes: FoundParameterTypes? = null,
        hintsByTable: Map<String, List<TableHintSpec>> = emptyMap(),
        expandLogicalBodies: Boolean = false,
        strictLane: SchemaCode? = null,
    ): ParseResult =
        try {
            // NX-A: decorrelate correlated `[NOT] EXISTS` / `IN` sub-queries before encode. A
            // correlated sub-query reaches this seam as a `RexSubQuery` bearing a `RexFieldAccess`
            // over a `RexCorrelVariable`, which has no `plan.v1` form. No-op unless a
            // correlated sub-query is present, so uncorrelated sub-queries keep their
            // `SubqueryExpression` encoding and REL_NODE re-entry stays byte-stable.
            val decorrelated = SubqueryNormalizer.apply(rel, framework)

            // TF-P2.S1 (contracts §3.4) — pass 2 of T-SQL `+`/`-`: with operand types known, lower each
            // TsqlPlus/TsqlMinus call to `||` (CONCAT), `DATEADD(DAY, n, d)` or plain PLUS/MINUS. The wire
            // carries none of the T-SQL operators, so this is a no-op on REL_NODE re-entry.
            val lowered = TsqlPlusLowering.apply(decorrelated)

            // 1. RESOLVE on RelNode. When the SQL carried parameters, `preparedSql` lets RESOLVE
            //    pre-type each `?` (RexDynamicParam) from the declared parameter type via
            //    ParameterTyper; null (free-SQL / RelNode re-entry) is a no-op for typing.
            val resolved = Resolve.apply(lowered, framework, preparedSql)

            // 2. Encode once. The encoder expands every `SEARCH($ref, Sarg[…])` — the converter's fold of an
            //    `IN`-list / comparison range, which `plan.v1` cannot carry — into plain comparisons, in
            //    sub-query bodies too (Expressions.encode, ttr-core#159). Restore each `?`'s original
            //    `{name}` on its wire ParameterRef so the unparse side can bind by name (a name used N
            //    times must be bound at all N positions — see PositionalParameters). Names come from the SQL parse (`preparedSql`), or, on
            //    REL_NODE re-entry, from the incoming plan (`relNodeNames`) so they survive the
            //    round-trip rather than reverting to the positional `?N` fallback.
            val parameterNames: Map<Int, String> =
                preparedSql
                    ?.parameterOrder
                    ?.withIndex()
                    ?.associate { (i, name) -> i to name }
                    ?: relNodeNames
            var plan = PlanNodeEncoder.encode(resolved, parameterNames, hintsByTable)
            // The type of a parameter for which none is declared, in the same way from the SQL or from the plan.
            val foundTypes = preparedSql?.let { FoundParameterTypes.of(lowered, it.parameterOrder) } ?: relNodeTypes
            plan = foundTypes?.writeInto(plan) ?: plan

            // 3. UNFOLD.
            plan =
                when (val unfolded = Unfold.apply(plan, model)) {
                    is UnfoldResult.Success -> unfolded.plan
                    is UnfoldResult.Error -> return ParseResult.Failure(unfolded.code, unfolded.message)
                }

            // 4. EXPAND_JOINS-logical — always. MJ: warnings ride on the result (contracts §4); the two
            // carriers' verdicts on the same join are reconciled by JoinerWarnings.merge.
            val logical = JoinerLogical.apply(plan, model)
            plan = logical.plan
            var warnings: List<org.tatrman.translator.joiner.JoinerWarning> = logical.warnings

            // LQ (L-2) — the strict lane, on the plan itself: the detector reads only the FROM clauses, so a
            // sub-query (WHERE / select list / HAVING) or an unfolded saved query could still bring in the
            // other lane — or be the only place the query's own lane is read. Checked before MAP_TO_PHYSICAL,
            // which would turn entity scans into tables.
            if (strictLane != null) laneCheck(plan, strictLane)?.let { return it }

            // 4b. EXPAND_LOGICAL_BODIES (LQ, L-8) — the end of the ER half, opt-in, ER target only.
            if (expandLogicalBodies && targetSchema == SchemaCode.ER) {
                plan =
                    when (val expanded = ExpandLogicalBodies.apply(plan, model)) {
                        is ExpandLogicalBodiesResult.Success -> expanded.plan
                        is ExpandLogicalBodiesResult.Failure -> return ParseResult.Failure(
                            expanded.code,
                            expanded.message,
                        )
                    }
            }

            // 5 + 6. Physical stages — gated on targetSchema.
            if (targetSchema == SchemaCode.DB || targetSchema == SchemaCode.SCHEMA_CODE_UNSPECIFIED) {
                plan =
                    when (val mapped = MapToPhysical.apply(plan, model)) {
                        is MapToPhysicalResult.Success -> mapped.plan
                        is MapToPhysicalResult.Failure -> return ParseResult.Failure(mapped.code, mapped.message)
                    }
                val physical = JoinerPhysical.apply(plan, model)
                plan = physical.plan
                // ttr-server#232 — a bare join the SQL carrier marked (on this call, or on the ER half this REL_NODE
                // re-entry continues) that neither carrier conditioned: refused, not run as a Cartesian product.
                org.tatrman.translator.joiner.JoinerWarnings
                    .unconditioned(plan, logical, physical)
                    ?.let { return ParseResult.Failure(JoinerMessages.UNCONDITIONED, it) }
                warnings =
                    org.tatrman.translator.joiner.JoinerWarnings
                        .merge(logical, physical)
            }

            ParseResult.Success(plan = plan, warnings = warnings)
        } catch (ex: Exception) {
            frontHalfFailure(targetSchema, ex)
        } catch (ex: AssertionError) {
            frontHalfFailure(targetSchema, ex) // an engine assertion — see the class KDoc
        }

    private fun frontHalfFailure(
        targetSchema: SchemaCode,
        ex: Throwable,
    ): ParseResult.Failure {
        // The front-half stage chain (RESOLVE → encode → UNFOLD → EXPAND_JOINS-logical →
        // MAP_TO_PHYSICAL → EXPAND_JOINS-physical) previously let any unexpected exception
        // escape the gRPC handler, surfacing to callers (query-runner / golem) as a bare
        // `UNKNOWN` with no description and nothing logged. Mirror the unparseSql /
        // parseTransDsl / parseDfDsl paths: log the cause WITH stack trace so the throwing
        // stage is visible, and return a structured Failure so the worker — and ultimately
        // the user — get a real diagnostic instead of a cancelled stream.
        log.error("Front-half pipeline failed (targetSchema={})", targetSchema, ex)
        return ParseResult.Failure(
            code = "parse_pipeline_failed",
            message = ex.message ?: ex.javaClass.simpleName,
        )
    }

    private fun unparseSql(
        plan: PlanNode,
        targetDialect: SqlDialectProto,
        optimize: Boolean,
        parameters: List<org.tatrman.plan.v1.ParameterBinding> = emptyList(),
    ): UnparseResult {
        return try {
            if (plan.nodeCase == PlanNode.NodeCase.ROW_WRITES) {
                if (plan.rowWrites.rowsCount == 0) {
                    return UnparseResult.Failure("row_writes_empty", "RowWrites must contain at least one RowWrite")
                }
                if (plan.rowWrites.rowsCount > 1) {
                    return UnparseResult.Failure(
                        "row_writes_one_row",
                        "unparse one RowWrite per call; the executor owns the order, seq and the transaction",
                    )
                }
                org.tatrman.translator.dialects.Dialects
                    .requireRowWrites(targetDialect)
                val schemas = physicalSchemas()
                val statements =
                    plan.rowWrites.rowsList.map { row ->
                        val keys =
                            model
                                .tables(
                                    row.target.schemaCode,
                                    row.target.namespace,
                                )[row.target]
                                ?.primaryKey
                                .orEmpty()
                        org.tatrman.translator.codec.sql.RowWriteUnparser
                            .unparse(
                                row,
                                targetDialect,
                                parameters,
                                keys,
                                physicalSchema = writtenSchema(row.target, schemas),
                            )
                    }
                return UnparseResult.Success(
                    output = statements.single().sql,
                    parameters = statements.flatMap { it.parameters },
                )
            }
            val framework = TranslatorFramework(model)
            // A StoreNode is a write root: decode/optimize/unparse only its `input` (the RHS read plan)
            // through the normal read path, then assemble the DML around that SELECT (StoreDmlUnparser).
            val readPlan = if (plan.nodeCase == PlanNode.NodeCase.STORE) plan.store.input else plan
            val rel = PlanNodeDecoder.decode(readPlan, framework)
            val optimized = if (optimize) Optimizer.optimize(rel, targetDialect) else rel
            val schemas = physicalSchemas()
            val storeTarget =
                if (plan.hasStore()) {
                    RelToSqlUnparser.StoreTarget(
                        identity = storeTargetIdentity(plan.store.target),
                        physicalSchema = writtenSchema(plan.store.target, schemas),
                    )
                } else {
                    null
                }
            val innerSql = RelToSqlUnparser.unparseWithParams(optimized, targetDialect, schemas, storeTarget)
            val unparsed =
                if (plan.nodeCase == PlanNode.NodeCase.STORE) {
                    val columns = optimized.rowType.fieldNames.toList()
                    StoreDmlUnparser.assemble(
                        plan.store,
                        innerSql,
                        columns,
                        targetDialect,
                        physicalSchema = storeTarget?.physicalSchema,
                    )
                } else {
                    innerSql
                }
            // Expand the named bindings into one-per-`?` positional order (repeats included), using
            // the true `?`-appearance order Calcite reports. The conversion lives in the shared lib
            // so every worker binds identically; see PositionalParameters.
            val positional =
                PositionalParameters.positional(
                    order = unparsed.dynamicParamOrder,
                    namesByIndex = PositionalParameters.namesByIndex(plan),
                    bindings = parameters,
                )
            UnparseResult.Success(output = unparsed.sql, parameters = positional)
        } catch (ex: org.tatrman.translator.codec.sql.RowWriteUnparseException) {
            UnparseResult.Failure(ex.code, ex.message.orEmpty())
        } catch (ex: PostgresTableNameCollision) {
            UnparseResult.Failure("sql_unparse_failed", ex.message.orEmpty())
        } catch (ex: Exception) {
            sqlUnparseFailure(targetDialect, optimize, ex)
        } catch (ex: AssertionError) {
            sqlUnparseFailure(targetDialect, optimize, ex) // an engine assertion — see the class KDoc
        }
    }

    private fun storeTargetIdentity(target: org.tatrman.plan.v1.QualifiedName): org.tatrman.plan.v1.QualifiedName {
        val table = model.tables(target.schemaCode, target.namespace)[target] ?: return target
        return target.toBuilder().setNamespace(table.qname.namespace).build()
    }

    /**
     * SB-C5 — the unparse's lookup of a db table's physical schema, read from [model]: per namespace, the
     * tables keyed by name, exactly as [org.tatrman.translator.schema.TableNamespaceSchema] names them for
     * Calcite (so the table the SQL names is the table whose schema is written). Memoised per call.
     */
    private fun physicalSchemas(): (org.tatrman.plan.v1.QualifiedName) -> String? {
        val byNamespace = HashMap<Pair<SchemaCode, String>, Map<String, String?>>()
        return { table ->
            byNamespace
                .getOrPut(table.schemaCode to table.namespace) {
                    model
                        .tables(table.schemaCode, table.namespace)
                        .entries
                        .associate { (qname, t) -> qname.name to t.physicalSchema }
                }[table.name]
        }
    }

    /**
     * The physical schema of the table that a row write or a store writes. The model's table of exactly this name
     * comes first, because two packages may each have a table of one handle and name. Without one, it is the table
     * that a read of the handle and name finds ([schemas]).
     */
    private fun writtenSchema(
        target: org.tatrman.plan.v1.QualifiedName,
        schemas: (org.tatrman.plan.v1.QualifiedName) -> String?,
    ): String? {
        val table =
            model.tables(target.schemaCode, target.namespace)[target]
                ?: return schemas.bound(target.namespace, target.name)
        return table.physicalSchema?.takeIf { it.isNotBlank() }
    }

    private fun sqlUnparseFailure(
        targetDialect: SqlDialectProto,
        optimize: Boolean,
        ex: Throwable,
    ): UnparseResult.Failure {
        // The SQL unparse path (Calcite decode → optimize → RelToSql for the
        // target dialect) previously let exceptions escape the gRPC handler,
        // surfacing to callers as a bare UNKNOWN with no detail (and nothing
        // logged). Mirror the TransDSL/DfDSL paths: log the cause and return a
        // structured Failure so the worker — and ultimately the user — see why.
        log.error("SQL unparse failed (dialect={}, optimize={})", targetDialect, optimize, ex)
        return UnparseResult.Failure(
            code = "sql_unparse_failed",
            message = ex.message ?: ex.javaClass.simpleName,
        )
    }

    private fun parseTransDsl(
        source: String,
        queryRefs: Map<String, PlanNode>?,
    ): ParseResult =
        try {
            if (queryRefs.orEmpty().values.any { it.hasProcedureCall() || ProcedureCalls.nestedIn(it) }) {
                ParseResult.Failure(ProcedureCalls.NESTED, ProcedureCalls.NESTED_MESSAGE)
            } else {
                ParseResult.Success(plan = TransDslCodec.parseJson(source, queryRefs))
            }
        } catch (ex: TransDslParseException) {
            ParseResult.Failure(code = ex.code, message = ex.message ?: "TransDSL parse failed")
        } catch (ex: Exception) {
            ParseResult.Failure(code = "transdsl_parse_failed", message = ex.message ?: "TransDSL JSON parse failed")
        }

    private fun unparseTransDsl(plan: PlanNode): UnparseResult =
        try {
            UnparseResult.Success(output = TransDslCodec.unparseJson(plan))
        } catch (ex: TransDslUnparseException) {
            UnparseResult.Failure(code = ex.code, message = ex.message ?: "TransDSL unparse failed")
        }

    private fun parseDfDsl(source: String): ParseResult =
        try {
            ParseResult.Success(plan = DfDslCodec.parseJson(source))
        } catch (ex: DfDslParseException) {
            ParseResult.Failure(code = ex.code, message = ex.message ?: "DataFrame DSL parse failed")
        } catch (ex: Exception) {
            ParseResult.Failure(code = "dfdsl_parse_failed", message = ex.message ?: "DataFrame DSL JSON parse failed")
        }

    private fun unparseDfDsl(plan: PlanNode): UnparseResult =
        try {
            UnparseResult.Success(output = DfDslCodec.unparseJson(plan))
        } catch (ex: DfDslUnparseException) {
            UnparseResult.Failure(code = ex.code, message = ex.message ?: "DataFrame DSL unparse failed")
        }

    private fun unparseRelNodeBytes(plan: PlanNode): UnparseResult {
        // Mirror the Latin-1 wire convention used by parseRelNodeBytes —
        // proto bytes encoded as a string so the gRPC `output: string` slot
        // round-trips losslessly.
        val text = String(plan.toByteArray(), Charsets.ISO_8859_1)
        return UnparseResult.Success(output = text)
    }

    /**
     * REL_NODE re-entry: skip PARSE / TO_REL, decode the proto bytes directly to a [RelNode],
     * then run the front-half stages (idempotent) per the two-half pipeline pattern.
     *
     * Two distinct failure modes the caller may see:
     *   - `rel_node_decode_failed` — malformed proto bytes.
     *   - `rel_node_schema_resolution_failed` — the proto parsed, but it does not decode against the current model:
     *     **any** decode failure, not only a `Scan` / `TableScan` qname the model's SchemaPlus tree does not expose
     *     (callers match on the code, so it stays one code). The message names the exception's class, its message
     *     and the plan node that failed (`IllegalArgumentException: no message at PROJECT`); the WARN log carries
     *     the stack (ttr-core#407).
     */
    private fun parseRelNodeBytes(
        sourceText: String,
        targetSchema: SchemaCode,
        expandLogicalBodies: Boolean = false,
    ): ParseResult {
        val plan =
            try {
                // For REL_NODE source the caller passed the proto bytes encoded as a Latin-1
                // string (matches the Translator service's wire convention).
                PlanNode.parseFrom(sourceText.toByteArray(Charsets.ISO_8859_1))
            } catch (ex: Exception) {
                return ParseResult.Failure(
                    code = "rel_node_decode_failed",
                    message = ex.message ?: "could not decode REL_NODE source",
                )
            }
        // A procedure call reads no model: it is returned as it came, whatever the target schema.
        if (plan.nodeCase == PlanNode.NodeCase.PROCEDURE_CALL) return ParseResult.Success(plan = plan)
        if (ProcedureCalls.nestedIn(plan)) {
            return ParseResult.Failure(ProcedureCalls.NESTED, ProcedureCalls.NESTED_MESSAGE)
        }
        LimitByName.twice(plan)?.let { return ParseResult.Failure(LimitByName.CODE, it) }
        // Ordered DML has no relational result set: preserve its wire form through both halves.
        if (plan.nodeCase == PlanNode.NodeCase.ROW_WRITES) {
            return if (targetSchema == SchemaCode.DB || targetSchema == SchemaCode.SCHEMA_CODE_UNSPECIFIED) {
                when (val mapped = MapToPhysical.apply(plan, model)) {
                    is MapToPhysicalResult.Success -> ParseResult.Success(plan = mapped.plan)
                    is MapToPhysicalResult.Failure -> ParseResult.Failure(mapped.code, mapped.message)
                }
            } else {
                ParseResult.Success(plan = plan)
            }
        }
        val framework = TranslatorFramework(model)
        val rel =
            try {
                PlanNodeDecoder.decodeNamed(plan, framework)
            } catch (ex: PlanNodeDecoder.DecodeException) {
                return relNodeDecodeFailure(targetSchema, plan.nodeCase, ex.nodeCase, ex.cause)
            } catch (ex: Exception) {
                // Outside any node's decode (the final build): named by the root.
                return relNodeDecodeFailure(targetSchema, plan.nodeCase, plan.nodeCase, ex)
            } catch (ex: AssertionError) {
                return relNodeDecodeFailure(targetSchema, plan.nodeCase, plan.nodeCase, ex)
            }
        // Preserve the original `{name}` parameter names carried on the incoming plan's
        // ParameterRefs so the re-encode doesn't revert them to the positional `?N` fallback
        // (the names are what the unparse side binds by — see PositionalParameters).
        return runFrontHalfStages(
            rel,
            framework,
            targetSchema,
            relNodeNames = PositionalParameters.namesByIndex(plan),
            relNodeTypes = FoundParameterTypes.of(plan),
            expandLogicalBodies = expandLogicalBodies,
        )
    }

    /**
     * ttr-core#407 — a REL_NODE decode failure: logged at WARN with the root and the failing node and the stack; the
     * code stays `rel_node_schema_resolution_failed` (callers match on it), the message is
     * [PlanNodeDecoder.describe]'s `"<Class>: <message|no message> at <nodeCase>"`.
     */
    private fun relNodeDecodeFailure(
        targetSchema: SchemaCode,
        root: PlanNode.NodeCase,
        failed: PlanNode.NodeCase,
        cause: Throwable,
    ): ParseResult.Failure {
        log.warn(
            "REL_NODE decode failed (targetSchema={}, node={})",
            targetSchema,
            if (failed == root) "$failed" else "$root > $failed",
            cause,
        )
        return ParseResult.Failure(
            code = "rel_node_schema_resolution_failed",
            message = PlanNodeDecoder.describe(cause, failed),
        )
    }

    private fun stage(
        code: String,
        summary: String,
    ): StageArtifact = StageArtifact(code, summary)

    companion object {
        /** LQ (L-2) — a strict saved-query parse whose body reads another lane than it is declared in. */
        const val LANE_MISMATCH: String = "lane_mismatch"

        /** LQ (L-2) — a strict saved-query parse whose body reads entities and tables together. */
        const val MIXED_LANES: String = "mixed_lanes"

        /** LQ (L-2, ruling LQ-5) — a logical (er-lane) query declares parameters. */
        const val LOGICAL_QUERY_PARAMETERS: String = "logical_query_parameters"

        /**
         * LQ (L-4) — reserved for the metadata workers: an entity stacked on a query binds an attribute to a
         * column the query's body does not output. The translator never returns it; the workers compare the
         * bindings against [outputColumnNames] of the stored body.
         */
        const val ENTITY_QUERY_OUTPUT_MISMATCH: String = "entity_query_output_mismatch"

        /**
         * LQ (L-4) — the output column names of a parsed (stored) query body, in order: what an entity stacked
         * on the query binds its attributes to. The same derivation UNFOLD's cardinality check uses.
         */
        fun outputColumnNames(plan: PlanNode): List<String> = Unfold.outputColumnNames(plan)

        /**
         * LQ (L-24) — the saved queries [source] reads as `obj.<namespace>.<name>` (OBJ qnames, as written,
         * deduplicated, first occurrence first): what a metadata worker parses before it parses [source]. Empty for
         * a body that does not parse — its parse reports the error — and for a non-SQL [language]. Pure: no model.
         */
        fun savedQueryReferences(
            source: String,
            language: Language,
        ): List<org.tatrman.plan.v1.QualifiedName> =
            if (language == Language.SQL) {
                org.tatrman.translator.detect.SavedQueryReferenceExtractor
                    .fromSource(source)
            } else {
                emptyList()
            }
    }
}

sealed interface ParseResult {
    /**
     * MJ — debug artefact: the SQL statement after `ModelJoinRewriter` conditioned at least one bare join
     * (one line, Calcite dialect), else null. Not part of the wire contract; `explain` exposes it as stage
     * `model_joins`. Present on a failure too, so a validation error after the rewrite can be read against
     * the SQL the validator actually saw.
     */
    val modelJoinsSql: String?

    data class Success(
        val plan: PlanNode,
        /**
         * MJ (model joins) — what EXPAND_JOINS could not condition and why. Empty when every join between
         * entities resolved (or the plan has none). Mapped to `ResponseMessage(WARNING/INFO, code, text)`
         * by the caller via [org.tatrman.translator.joiner.JoinerMessages].
         */
        val warnings: List<org.tatrman.translator.joiner.JoinerWarning> = emptyList(),
        override val modelJoinsSql: String? = null,
    ) : ParseResult

    data class Failure(
        val code: String,
        val message: String,
        override val modelJoinsSql: String? = null,
    ) : ParseResult
}

sealed interface UnparseResult {
    data class Success(
        val output: String,
        /**
         * For SQL targets carrying parameters: the bindings in **positional** order — one entry per
         * `?` in [output], with repeated names expanded (see [org.tatrman.translator.params.PositionalParameters]).
         * The worker binds these 1:1 to JDBC positions. Empty for non-SQL targets, param-less
         * queries, or when no bindings were supplied to unparse.
         */
        val parameters: List<org.tatrman.plan.v1.ParameterBinding> = emptyList(),
    ) : UnparseResult

    data class Failure(
        val code: String,
        val message: String,
    ) : UnparseResult
}

sealed interface TranslateResult {
    data class Success(
        val output: String,
        val plan: PlanNode,
        /** MJ — the parse half's joiner warnings, carried through unchanged. See [ParseResult.Success.warnings]. */
        val warnings: List<org.tatrman.translator.joiner.JoinerWarning> = emptyList(),
    ) : TranslateResult

    data class Failure(
        val code: String,
        val message: String,
    ) : TranslateResult
}

data class ExplainResult(
    val stages: List<StageArtifact>,
    val finalOutput: String?,
    val finalError: String?,
)

data class StageArtifact(
    val code: String,
    val summary: String,
)
