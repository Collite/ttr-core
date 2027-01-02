// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttr.md.resolve.MemberSnapshot
import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.Relation
import org.tatrman.ttr.semantics.md.MdModel
import org.tatrman.ttr.metadata.world.ResolvedStorage
import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttrp.SchemaSource
import org.tatrman.ttrp.TtrpFrontend
import org.tatrman.ttrp.ast.Arg
import org.tatrman.ttrp.ast.Assignment
import org.tatrman.ttrp.ast.ChainStmt
import org.tatrman.ttrp.ast.ContainerDecl
import org.tatrman.ttrp.ast.DottedRef
import org.tatrman.ttrp.ast.ExprArg
import org.tatrman.ttrp.ast.FlowBody
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.OpCall
import org.tatrman.ttrp.ast.PortKind
import org.tatrman.ttrp.ast.RelationArg
import org.tatrman.ttrp.ast.SchemaColumn
import org.tatrman.ttrp.ast.SchemaLiteralArg
import org.tatrman.ttrp.ast.SourceLocation
import org.tatrman.ttrp.ast.TtrpDocument
import org.tatrman.ttrp.ast.UsesWorld
import org.tatrman.ttrp.diagnostics.Severity
import org.tatrman.ttrp.diagnostics.TtrpDiagnostic
import org.tatrman.ttrp.diagnostics.TtrpDiagnosticId
import org.tatrman.ttrp.dialect.sql.SqlOperands
import org.tatrman.ttrp.expr.Column
import org.tatrman.ttrp.expr.ColumnRef
import org.tatrman.ttrp.expr.ExpressionTypechecker
import org.tatrman.ttrp.expr.MdContext
import org.tatrman.ttrp.expr.MdResolution
import org.tatrman.ttrp.expr.TtrpType
import org.tatrman.ttrp.parser.TtrpParser
import org.tatrman.ttrp.project.TtrpManifest

/** What is said of an attribute that is bound to an expression, wherever it is named. */
internal const val BOUND_TO_EXPRESSION =
    "is bound to an expression, which is not carried out yet; bind it to a column, or leave the binding out where " +
        "the query has a column of that name"

/**
 * The binding tier (Stage 1.3): parse → world/model resolution → position typing →
 * er→db early rewrite (provenance) → declared-schema handling → expression typing.
 * The `ttrp check` front-half. Everything model/world goes through ttr-metadata (D-g).
 */
class TtrpChecker(
    private val manifest: TtrpManifest,
    modelsRoot: java.nio.file.Path = manifest.modelsRoot(),
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val mdModel: MdModel? = null,
    private val memberSnapshot: MemberSnapshot? = null,
    // Connected-mode member catalog (S6-B): when present (and no snapshot is injected directly), a
    // snapshot is taken once per pass at the resolved `asof` — the ModelHandle "capture at construction
    // of the pass" idiom. Null ⇒ disconnected (R13). `memberSnapshot` (direct) still wins, for the S3-A
    // unit fixtures that inject a snapshot without a catalog.
    private val memberCatalog: org.tatrman.ttr.md.resolve.MemberCatalog? = null,
    /** A host may reuse an immutable loaded snapshot until the project's model files change. */
    private val modelIndex: ModelIndex? =
        ModelRepo.indexOf(
            modelsRoot,
            manifest.extraModelRootPaths(),
            org.tatrman.ttrp.project.ProjectModel
                .schemas(manifest)
                .first,
        ),
) {
    private val typechecker = ExpressionTypechecker()

    /** For the steps of an SQL text that the database runs itself. */
    private val textTypechecker = ExpressionTypechecker(wholeQuotients = true)

    data class Report(
        val document: TtrpDocument,
        val diagnostics: List<TtrpDiagnostic>,
        val world: ResolvedWorld?,
        val rewrites: List<ErRewrite>,
        /**
         * Resolved output schema per SSA-variable / container-port name (the dataflow
         * pass's result), keyed **by scope then by name** so same-named vars in different
         * containers never collide. The outer key is the enclosing scope label — `""` for
         * program level, the container name for a container body (matching
         * `SourceNav.scopeLabel`). The inner column list is null when typing was deferred
         * (unresolved source). Exposed for LSP hover / authoring-context (Stage 4.1 T4.1.5).
         */
        val schemas: Map<String, Map<String, List<Column>?>> = emptyMap(),
        /**
         * The resolved model repo (db tables / er entities), if one loaded. Exposed for
         * authoring-context's `modelObjects` enumeration (Stage 7.2 tail).
         */
        val modelIndex: ModelIndex? = null,
        /**
         * MD dot-paths that resolved in expression positions (S3-A): canonical form + shape +
         * explanation, for the frontend API / future ttrp-lsp hover. Empty until an [MdModel] is
         * injected (production model loading is a later seam).
         */
        val mdResolutions: List<MdResolution> = emptyList(),
        /**
         * The resolved MD `asof` (D17) for the bundle manifest (S4-B5, decision-13 staleness): the
         * `[ttrp] md-asof` value, else the compile-pass clock. Null when no [MdModel] is in play (a
         * non-MD program records no asof). Paired with [memberFingerprint].
         */
        val mdAsof: java.time.Instant? = null,
        /**
         * The [MemberSnapshot] fingerprint recorded alongside [mdAsof] (decision-13 staleness). Null in
         * disconnected mode (no snapshot) — production snapshot loading is the S6-B seam.
         */
        val memberFingerprint: String? = null,
        /**
         * AG-P0: the physical source of every model-object `load(...)`, keyed by the load **op**'s
         * location (the graph builder's Load node location) — the er→db binding resolved to a table or
         * an inline query/view text, with logical→physical columns. Lets a SQL emitter name real tables
         * without re-resolving the model. Empty when no model repo loaded.
         */
        val loadSources: Map<org.tatrman.ttrp.ast.SourceLocation, LoadSource> = emptyMap(),
        /**
         * Action displays (grammar 0.14): every `display(<name>)` op whose name is a row schema declared in an
         * imported package, keyed by the display **op**'s location (= the graph's Display node location) →
         * that schema. A display absent here is an ordinary (evidence) display. The graph carries it onto the
         * Display node; the emitters project the display's rows to it.
         */
        val displaySchemas: Map<org.tatrman.ttrp.ast.SourceLocation, DisplaySchema> = emptyMap(),
        /**
         * AU-core-P1: the row schema every `load(...)` resolved to, keyed by the load **op**'s location (= the graph's
         * Load node location) — model objects, stdlib entities and a recipe's own verdict entities alike. The recipe
         * checker infers its rows from these.
         */
        val loadSchemas: Map<org.tatrman.ttrp.ast.SourceLocation, List<Column>> = emptyMap(),
        /** The rule sets of the project, when the document writes one or its recipe's decision names one. */
        val ruleLibrary: org.tatrman.ttrp.rules.RuleLibrary? = null,
        /**
         * For a bare file: where the parts of the program around it stand in the file. The [diagnostics] have the places
         * of the file already, and the [document] has those of that program.
         */
        val barePlaces: org.tatrman.ttrp.dialect.bare.BarePlaces? = null,
    ) {
        val errors: List<TtrpDiagnostic> get() = diagnostics.filter { it.severity == Severity.ERROR }
        val imports: List<ImportScope> get() = ModelIndex.importsOf(document)
        val automationScope: AutomationScope? by lazy { modelIndex?.automationScope(imports) }
    }

    fun check(
        source: String,
        fileName: String = "<memory>",
        manifestDiagnostics: List<TtrpDiagnostic> = emptyList(),
    ): Report {
        // A marked bare fragment file (.ttr.sql/.ttr.py/.ttrb) desugars to a canonical wrapper program
        // (T6.3.3, C0); the wrapper is derived — the file's source text is never rewritten (C2-f).
        val synth =
            org.tatrman.ttrp.dialect.bare.WrapperSynthesizer
                .synthesize(fileName, source, manifest)
        val effectiveSource = synth?.wrapperSource ?: source

        val initialParse = TtrpParser.parseString(effectiveSource, fileName)
        val importsForLabels = ModelIndex.importsOf(initialParse.document)
        val declaredParameters =
            initialParse.document.statements
                .filterIsInstance<org.tatrman.ttrp.ast.RecipeDecl>()
                .flatMap {
                    it.parameters
                }.map { it.text }
                .toSet()
        val aliases =
            modelIndex
                ?.automationInScope(importsForLabels)
                .orEmpty()
                .filterIsInstance<org.tatrman.ttr.metadata.model.AutomationParameter>()
                .filter {
                    it.qname.name in
                        declaredParameters
                }.flatMap { p ->
                    p.label.byLanguage.values.map { label ->
                        org.tatrman.ttrp.dialect.b.TtrbSkin
                            .fold(label) to
                            p.qname.name
                    }
                }.groupBy(
                    { it.first },
                    { it.second },
                ).filterValues { it.distinct().size == 1 }
                .mapValues { it.value.first() }
        val parsed = if (aliases.isEmpty()) initialParse else TtrpParser.parseString(effectiveSource, fileName, aliases)
        val diags = mutableListOf<TtrpDiagnostic>()
        diags += manifestDiagnostics
        // The program around a bare file says the text's findings again, so they count only where there is none.
        synth?.takeIf { it.places == null }?.let { diags += it.diagnostics }
        diags += parsed.diagnostics
        // TTR-B action sentences become container OUT ports + program-level display wiring (AG B4).
        val written =
            org.tatrman.ttrp.recipe.ContextForms
                .desugar(
                    org.tatrman.ttrp.dialect.b.FragmentActionWiring
                        .apply(parsed.document),
                    modelIndex,
                ).also { diags += it.diagnostics }
                .document
                .let {
                    org.tatrman.ttrp.recipe.LdForms
                        .desugar(it)
                }

        // ---- rule sets (RUL): checked with the project's others, reported where they are written ----
        val namesRules =
            written.statements.filterIsInstance<org.tatrman.ttrp.ast.RecipeDecl>().any { r ->
                r.decisions.any { it.rules != null }
            }
        var ruleLibrary: org.tatrman.ttrp.rules.RuleLibrary? = null
        if (namesRules || written.statements.any { it is org.tatrman.ttrp.ast.RulesDecl }) {
            val others =
                org.tatrman.ttrp.rules.RuleProject
                    .documents(manifest.manifestDir, fileName)
            val misread = parsed.diagnostics.any { it.severity == Severity.ERROR }
            val library =
                org.tatrman.ttrp.rules
                    .RuleSetChecker(modelIndex)
                    .check(
                        listOf(written) + others.sources.map { it.document },
                        if (misread) others.misreadFiles + fileName else others.misreadFiles,
                        others::alsoIn,
                    )
            val missing =
                written.statements.filterIsInstance<org.tatrman.ttrp.ast.RecipeDecl>().any { r ->
                    r.decisions.any { d -> d.rules?.let { it.name !in library.written } ?: false }
                }
            ruleLibrary =
                if (missing) {
                    library.copy(
                        unread =
                            org.tatrman.ttrp.yaml.PieceForms
                                .unread(manifest.manifestDir),
                    )
                } else {
                    library
                }
            diags += library.diagnosticsOf(fileName)
        }

        // ---- world selection + resolution (WLD) ----
        val pin = written.statements.filterIsInstance<UsesWorld>().firstOrNull()
        val selection =
            TtrpWorldResolver.resolve(
                modelIndex?.snapshot,
                manifest,
                pin?.world,
                pin?.location,
                modelIndex?.let { it::packageOf },
            )
        // A document of rule sets alone runs nowhere by itself, so it selects no world.
        val rulesOnly =
            written.statements.any { it is org.tatrman.ttrp.ast.RulesDecl } &&
                written.statements.all {
                    it is org.tatrman.ttrp.ast.RulesDecl ||
                        it is org.tatrman.ttrp.ast.SchemaDecl ||
                        it is ImportDecl ||
                        it is org.tatrman.ttrp.ast.PackageDecl
                }
        if (!rulesOnly) diags += selection.diagnostics
        modelIndex?.let {
            diags +=
                org.tatrman.ttrp.project.ProjectNames
                    .check(manifest.manifestDir, it, written, fileName)
        }
        diags +=
            org.tatrman.ttrp.yaml.PieceForms
                // As it is written: what a recipe names is filled in in `doc`, and other files are read without that.
                .check(manifest.manifestDir, initialParse.document, fileName)
        val world = selection.world
        // A text is read once more where its engine does not run it as it is written.
        val doc = EngineReading.of(written, world).also { diags += it.diagnostics }.document

        // ---- imports (RES-006) ----
        val imports = mutableListOf<ImportScope>()
        for (imp in doc.statements.filterIsInstance<ImportDecl>()) {
            val scope = ModelIndex.importScope(imp.qname.parts, imp.qname.text)
            if (modelIndex != null && !modelIndex.packageExists(scope.pkg)) {
                diags +=
                    diag(TtrpDiagnosticId.RES_006, "import `${imp.qname.text}.*` resolves to no package", imp.location)
            } else {
                imports += scope
            }
        }

        // ---- program-level declared schemas (SCH-001 duplicates, SCH-003 bad types) ----
        val programSchemas = mutableMapOf<String, List<Column>>()
        val seenSchemaNames = mutableSetOf<String>()
        for (s in doc.statements.filterIsInstance<org.tatrman.ttrp.ast.SchemaDecl>()) {
            if (!seenSchemaNames.add(s.name)) {
                diags += diag(TtrpDiagnosticId.SCH_001, "duplicate program schema `${s.name}`", s.location)
            }
            programSchemas[s.name] = columnsOf(s.columns, diags)
        }

        // ---- a container's name is the name of its script and of the files that it writes and reads ----
        val containerNames = mutableMapOf<String, String>()
        for (c in doc.statements.filterIsInstance<ContainerDecl>()) {
            val first = containerNames.putIfAbsent(c.name.lowercase(), c.name)
            if (first != null) {
                val message =
                    if (first == c.name) {
                        "a second container is called `${c.name}`"
                    } else {
                        "a container is called `${c.name}` and another `$first`: $ONE_FILE"
                    }
                diags += diag(TtrpDiagnosticId.CTL_007, message, c.location)
            }
            val inputs = mutableMapOf<String, String>()
            for (input in c.ports.filter { it.kind == PortKind.IN }) {
                val other = inputs.putIfAbsent(input.name.lowercase(), input.name) ?: continue
                if (other == input.name) continue
                val message = "`${c.name}` has an input `${input.name}` and an input `$other`: $ONE_FILE"
                diags += diag(TtrpDiagnosticId.CTL_007, message, input.location, "give each input a name of its own")
            }
        }

        val rewrites = mutableListOf<ErRewrite>()
        val varSchema = mutableMapOf<String, List<Column>?>()
        val schemasByScope = mutableMapOf<String, MutableMap<String, List<Column>?>>()
        val ctx =
            Ctx(
                world,
                imports,
                programSchemas,
                varSchema,
                schemasByScope,
                rewrites,
                diags,
                recipeEntities =
                    org.tatrman.ttrp.recipe.RecipeCatalog
                        .ownEntities(doc, fileName, modelIndex),
            )

        // ---- resolution + dataflow pass ----
        for (stmt in doc.statements) {
            when (stmt) {
                is ContainerDecl -> resolveContainer(stmt, ctx)
                is Assignment -> assign(stmt.target, stmt.chain.elements, ctx, scope = "")
                is ChainStmt -> evalChain(stmt.chain.elements, ctx, varSchema)
                // AU-core-P1: a recipe's `target` role containers and its decision resolve like containers (the
                // decision as a canonical body on the candidates' engine — its placement is the P2 compile's).
                is org.tatrman.ttrp.ast.RecipeDecl ->
                    org.tatrman.ttrp.recipe.RecipeContainers
                        .of(stmt)
                        .forEach { resolveContainer(it, ctx) }
                else -> Unit
            }
        }

        diags += TableNames.check(doc)
        diags += SetOperations.check(doc, world)
        diags += DatabaseTexts(doc, world, schemasByScope[""].orEmpty(), ctx.loadSchemas, ::columnsOfTable).check()
        diags += UnnamedSteps.check(doc)

        // Recipe placement runs once in TtrpPipeline after sugar lowering, so synthesized loads
        // receive the same checks and source locations as authored loads.

        // ---- action displays (DSP, grammar 0.14): display(<name>) held to an imported row schema ----
        val displaySchemas = checkDisplays(doc, world, imports, programSchemas, diags)
        diags += datesBesideNumbers(effectiveSource, doc, world, imports, programSchemas)

        // ---- expression typing via the resolved schema source (EXP/FN/AGG/TYP) + MD dot-paths ----
        // `asof` is the compile-time parameter (D17): the manifest's declared value, else defaulted
        // from the injectable compile-pass clock; threaded verbatim to the resolver. The MdModel /
        // member snapshot are injection seams (production loading is a later stage) — MD resolution
        // is a no-op until a model is supplied.
        val asof = manifest.mdAsof ?: clock.instant()
        // Connected mode: take the catalog's snapshot once, at the resolved compile-pass `asof`
        // (contracts §7.1). A directly-injected `memberSnapshot` wins (S3-A fixtures); else the catalog;
        // else disconnected (null). GI-19 degradation (S6-B): a catalog unreachable at pass start throws
        // CatalogUnavailable — a hard error, let it propagate (the CLI surfaces it cleanly); a mid-session
        // loss serves a held snapshot + signals staleness, which becomes a TTRP-MD-013 warning below.
        val staleSignals = mutableListOf<org.tatrman.ttr.md.resolve.StaleSnapshot>()
        val snapshot = memberSnapshot ?: memberCatalog?.snapshot(asof) { staleSignals += it }
        val mdContext = MdContext(mdModel, snapshot, asof)
        val resolved = ResolvedSchemaSource(varSchema)
        val exprCheck = TtrpFrontend.checkExpressions(doc, resolved, mdContext)
        diags += exprCheck.diagnostics
        for (sig in staleSignals) {
            diags +=
                TtrpDiagnostic(
                    id = TtrpDiagnosticId.MD_013,
                    severity = Severity.WARNING,
                    message =
                        "member catalog lost mid-session — compiling against the held snapshot " +
                            "(fingerprint ${sig.heldFingerprint}, asof ${sig.heldAsof})",
                    location = org.tatrman.ttrp.ast.SourceLocation.UNKNOWN,
                    suggestedAlternative = "re-run once the catalog is reachable to refresh members",
                )
        }

        return Report(
            doc,
            synth?.places?.of(diags) ?: diags,
            world,
            rewrites,
            schemasByScope.mapValues { it.value.toMap() },
            modelIndex,
            exprCheck.mdResolutions,
            // Record the resolved asof + snapshot fingerprint only when an MD model is active — a
            // non-MD program carries no MD staleness anchor (BundleAssembler emits no `md` block).
            mdAsof = if (mdModel != null) asof else null,
            memberFingerprint = snapshot?.fingerprint,
            loadSources = ctx.loadSources.toMap(),
            displaySchemas = displaySchemas,
            loadSchemas = ctx.loadSchemas.toMap(),
            ruleLibrary = ruleLibrary,
            barePlaces = synth?.places,
        )
    }

    private class Ctx(
        val world: ResolvedWorld?,
        val imports: List<ImportScope>,
        val programSchemas: Map<String, List<Column>>,
        val varSchema: MutableMap<String, List<Column>?>,
        /** Resolved schemas partitioned by scope label (`""` = program, else container name). */
        val schemasByScope: MutableMap<String, MutableMap<String, List<Column>?>>,
        val rewrites: MutableList<ErRewrite>,
        val diags: MutableList<TtrpDiagnostic>,
        val varEntity: MutableMap<String, Entity> = mutableMapOf(),
        /** The er entity a chain just loaded (set by `load`, consumed by the enclosing assignment). */
        var pendingEntity: Entity? = null,
        /**
         * The display pass ([checkDisplays]) re-evaluates the program in a throwaway context with sharper row
         * types than the main pass keeps: `select` narrows, a program-level `c.port` ref reads the container's
         * port schema, and an IN port is seeded from the OUT port wired into it. Off for the main pass, whose
         * schemas feed expression typing (unchanged).
         */
        val shadow: Boolean = false,
        val containerNames: Set<String> = emptySet(),
        /** Display pass: (container, IN port) → the (container, OUT port) wired into it at program level. */
        val inPortFeeds: Map<Pair<String, String>, Pair<String, String>> = emptyMap(),
        /** Display pass: every `display(...)` op met, with the row type flowing into it (null = unknown). */
        val displaySites: MutableList<DisplaySite>? = null,
        /**
         * AU-core-P1: the entities the document's recipe generates (`<recipe>_verdict`, …) — a recipe may read its
         * own past verdicts before the P2 compile has written their catalog. Name → columns.
         */
        val recipeEntities: Map<String, List<Column>> = emptyMap(),
        /** What looks for a number beside a date, in the pass that is made for it ([datesBesideNumbers]). */
        val dates: DateBesideNumber? = null,
    ) {
        /** Whether the current container is a text that its database runs as it is written. */
        var isDatabaseText = false

        /** Whether the current container's steps become a Polars script. */
        var onPolars = false

        /** Whether its engine ends the run where a column of texts stands beside a date. */
        var endsOnTextBesideDate = false

        /** Which operand a reference in the container's text names ([org.tatrman.ttrp.ast.FragmentDecomposition]). */
        var refOperands: Map<org.tatrman.ttrp.ast.SourceLocation, String> = emptyMap()

        /** What types the computed columns of the current container. */
        var typechecker = ExpressionTypechecker()

        /** AG-P0: load-op location → the model object's physical source (see [Report.loadSources]). */
        val loadSources = LinkedHashMap<org.tatrman.ttrp.ast.SourceLocation, LoadSource>()

        /** AU-core-P1: load-op location → the resolved row schema (see [Report.loadSchemas]). */
        val loadSchemas = LinkedHashMap<org.tatrman.ttrp.ast.SourceLocation, List<Column>>()

        /** Record a name→schema binding both in the flat resolution map and its scope partition. */
        fun bindSchema(
            scope: String,
            name: String,
            cols: List<Column>?,
        ) {
            varSchema[name] = cols
            schemasByScope.getOrPut(scope) { mutableMapOf() }[name] = cols
        }
    }

    // ----- containers -----

    private fun resolveContainer(
        c: ContainerDecl,
        ctx: Ctx,
    ) {
        // target position: engine (RES-003).
        resolveTarget(c.target.parts.last(), c.target.location, ctx)
        val body = c.body
        // A FlowBody, or a P6-decomposed fragment, resolves its (canonical) statements
        // against the container in-ports (C2-d-iii: ports-as-tables). An undecomposed
        // fragment (ttrb — P7) stays opaque here.
        val statements =
            when {
                body is FlowBody -> body.statements
                body is org.tatrman.ttrp.ast.FragmentBody -> body.decomposition?.statements
                else -> null
            }
        ctx.refOperands = (body as? org.tatrman.ttrp.ast.FragmentBody)?.decomposition?.refOperands.orEmpty()
        val text = body as? org.tatrman.ttrp.ast.FragmentBody
        ctx.isDatabaseText = text?.tag == "sql" && text.decomposition?.compiled != true
        val engine = EngineReading.engineOf(c, ctx.world)
        ctx.onPolars = engine?.let(EngineReading::runsSteps) == true
        ctx.endsOnTextBesideDate = engine?.let(EngineReading::endsOnTextBesideDate) == true
        ctx.typechecker = if (ctx.isDatabaseText) textTypechecker else typechecker
        if (statements != null) {
            // in-ports start unknown (fragment/wiring-fed; interior schema deferred to Stage 2) — except in the
            // display pass, which seeds each from the OUT port wired into it (resolved earlier, topo order).
            for (p in c.ports) {
                if (p.kind != PortKind.IN) continue
                val feed = ctx.inPortFeeds[c.name to p.name]
                ctx.bindSchema(c.name, p.name, feed?.let { ctx.schemasByScope[it.first]?.get(it.second) })
            }
            var last: List<Column>? = null
            // What fills the rejected rows is not the output's value (the graph builder's rule).
            val rejected =
                c.ports
                    .filter { it.kind == PortKind.ERR }
                    .map { it.name }
                    .toSet()
            // `… -> <out port>` is `<out port> = …` (ChainToPort) — the port carries the chain's row type.
            val outPorts =
                c.ports
                    .filter { it.kind == PortKind.OUT }
                    .map { it.name }
                    .toSet()
            for (authored in statements) {
                val stmt =
                    (authored as? ChainStmt)?.let {
                        org.tatrman.ttrp.ast.ChainToPort
                            .asAssignment(it, outPorts)
                    }
                        ?: authored
                when (stmt) {
                    is Assignment -> {
                        assign(stmt.target, stmt.chain.elements, ctx, scope = c.name)
                        last = ctx.schemasByScope[c.name]?.get(stmt.target).takeIf { stmt.target !in rejected }
                    }
                    is ChainStmt ->
                        last =
                            evalChain(stmt.chain.elements, ctx, ctx.varSchema).takeIf {
                                org.tatrman.ttrp.ast.ChainToPort
                                    .asAssignment(stmt, rejected) == null
                            }
                    else -> Unit
                }
            }
            // The only output maps to the body's final value when no `<out> = …` bound it (the
            // graph builder's rule) — the display pass needs that port's row type too.
            if (ctx.shadow) {
                val out = c.ports.singleOrNull { it.kind == PortKind.OUT }?.name
                if (out != null &&
                    ctx.schemasByScope[c.name]?.containsKey(out) != true
                ) {
                    ctx.bindSchema(c.name, out, last)
                }
            }
        }
    }

    /** Binds a chain's output schema to [target] in [scope], recording the underlying er entity (if any). */
    private fun assign(
        target: String,
        elements: List<org.tatrman.ttrp.ast.ChainElem>,
        ctx: Ctx,
        scope: String,
    ) {
        ctx.pendingEntity = null
        ctx.bindSchema(scope, target, evalChain(elements, ctx, ctx.varSchema))
        ctx.pendingEntity?.let { ctx.varEntity[target] = it }
    }

    private fun resolveTarget(
        name: String,
        loc: SourceLocation,
        ctx: Ctx,
    ) {
        val world = ctx.world ?: return
        if (world.engines.any { it.qname.name == name }) return
        val asStorage = world.storages.firstOrNull { it.qname.name == name }
        if (asStorage != null) {
            ctx.diags +=
                diag(
                    TtrpDiagnosticId.RES_003,
                    "`target` expects an engine; `$name` is a storage",
                    loc,
                )
        } else {
            ctx.diags += diag(TtrpDiagnosticId.RES_003, "no engine named `$name` in the world", loc)
        }
    }

    // ----- chain evaluation -----

    /** Evaluates a chain to its output schema, resolving refs and threading dataflow. */
    private fun evalChain(
        elements: List<org.tatrman.ttrp.ast.ChainElem>,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        var prevOut: List<Column>? = null
        for ((i, elem) in elements.withIndex()) {
            prevOut =
                when (elem) {
                    is OpCall -> resolveOp(elem, prevOut, ctx, scope, isFirst = i == 0)
                    is DottedRef -> refSchema(elem, ctx, scope)
                }
        }
        return prevOut
    }

    /**
     * A chain-element ref's row type: a variable / in-scope port by its head (`x`, `b.true` → `b`). In the
     * display pass a program-level `container.port` ref reads that container's port schema; the main pass
     * leaves it unknown (wiring `node.port` → null), as before.
     */
    private fun refSchema(
        ref: DottedRef,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        val head = ref.parts.first()
        if (ctx.shadow && ref.parts.size >= 2 && head in ctx.containerNames && !scope.containsKey(head)) {
            return ctx.schemasByScope[head]?.get(ref.parts[1])
        }
        if (ctx.dates != null && ref.parts.drop(1).any { it in OTHER_ROWS }) return null
        return scope[head]
    }

    private fun resolveOp(
        op: OpCall,
        prevOut: List<Column>?,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
        isFirst: Boolean,
    ): List<Column>? {
        ctx.dates?.let { return typedOutput(op, prevOut, it, ctx, scope, isFirst) }
        refuseExpressions(op, prevOut, ctx, scope)
        refuseUnnamed(op, ctx)
        return outputOf(op, prevOut, ctx, scope, isFirst)
    }

    private fun outputOf(
        op: OpCall,
        prevOut: List<Column>?,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
        isFirst: Boolean,
    ): List<Column>? =
        when (op.name) {
            "load" -> resolveLoad(op, ctx, scope).also { cols -> if (cols != null) ctx.loadSchemas[op.location] = cols }
            "store" -> {
                resolveStore(op, ctx)
                null
            }
            // A display is a sink: its argument is the display NAME, never a source. The display pass records
            // the row type flowing into it (the chain predecessor).
            "display" -> {
                ctx.displaySites?.add(DisplaySite(op, prevOut))
                null
            }
            "select" -> if (ctx.shadow) selectOutput(op, prevOut, scope) else inputOf(op, prevOut, scope)
            "join" -> resolveJoin(op, ctx, scope)
            "aggregate" -> aggregateOutput(op, inputOf(op, prevOut, scope), ctx, scope)
            "calc" -> calcOutput(op, inputOf(op, prevOut, scope), ctx)
            "union" -> if (isFirst) firstSource(op, scope) else prevOut
            "branch", "filter", "sort", "distinct", "limit", "sample", "head", "tail" -> {
                sourceVar(op)?.let { ctx.varEntity[it] }?.let { recordAttributeRewrites(op, it, ctx) }
                inputOf(op, prevOut, scope)
            }
            else -> inputOf(op, prevOut, scope)
        }

    /**
     * A `sort` and a `select` hold columns by name, so an expression without one would be left out without a word. A
     * `select(k = a - b)` is a `calc` before it by now, and has a name.
     */
    private fun refuseUnnamed(
        op: OpCall,
        ctx: Ctx,
    ) {
        val (id, message) =
            when (op.name) {
                "sort" -> TtrpDiagnosticId.EXP_002 to "a `sort` key is a column, not an expression"
                "select" -> TtrpDiagnosticId.EXP_004 to "an expression in a `select` needs a name"
                else -> return
            }
        for (value in op.args.mapNotNull { (it.value as? ExprArg)?.expr }) {
            if (value !is ColumnRef) ctx.diags += diag(id, message, value.location)
        }
    }

    /**
     * An operation that names an attribute bound to an expression: no row carries it. The columns say which it is, so
     * it is found behind a `filter`, a `join` or in a chain too, and not where a `calc` has given its name a value.
     */
    private fun refuseExpressions(
        op: OpCall,
        prevOut: List<Column>?,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
    ) {
        if (op.name in setOf("load", "store", "display")) return
        val source = op.args.firstOrNull { it.name == null }?.takeIf { firstSource(op, scope) != null }
        val ports = mutableMapOf<String, List<Column>>()
        val refs = mutableListOf<ColumnRef>()
        for (arg in op.args) {
            val expr = (arg.value as? ExprArg)?.expr ?: continue
            if (arg === source) continue
            val rows = (expr as? ColumnRef)?.takeIf { arg.name != null && it.port == null }?.let { scope[it.column] }
            if (rows != null) ports[arg.name!!] = rows else refs += exprColumnRefs(expr)
        }
        for (entry in op.config?.entries.orEmpty()) {
            when (entry) {
                is org.tatrman.ttrp.ast.AssignEntry -> refs += exprColumnRefs(entry.value)
                is org.tatrman.ttrp.ast.GroupByEntry ->
                    refs += entry.keys.map { entry.sources[it] ?: ColumnRef(null, it, entry.location) }
            }
        }
        val input = inputOf(op, prevOut, scope) ?: ports.values.flatten()
        for (ref in refs) {
            // Behind a join with a port the rows are unknown, and a reference in SQL still says which table it means.
            // In a text that reads one table, its alias is no side of a join.
            val columns =
                ctx.refOperands[ref.location]?.let { scope[SqlOperands.variable(it)] }
                    ?: ref.port?.let { ports[it] }
                    ?: input
            val named = columns.filter { it.name == ref.column }
            if (named.any { it.expression == null }) continue // a column of that name is carried
            named.firstOrNull()?.expression?.let {
                ctx.diags += diag(TtrpDiagnosticId.RES_005, "attribute `$it` $BOUND_TO_EXPRESSION", ref.location)
            }
        }
    }

    // ----- a number beside a date -----

    /**
     * Looks for a number beside a date in the steps. The types go from one container to the next, as for the displays,
     * and from a variable of the program into a container that reads it. So the program's own statements are evaluated
     * before the containers, and again behind them, when the types of their outputs are known.
     */
    private fun datesBesideNumbers(
        source: String,
        doc: TtrpDocument,
        world: ResolvedWorld?,
        imports: List<ImportScope>,
        programSchemas: Map<String, List<Column>>,
    ): List<TtrpDiagnostic> {
        val containers = doc.statements.filterIsInstance<ContainerDecl>()
        val feeds = feedsOf(doc, containers, withVariables = true)
        val dates = DateBesideNumber(source, doc.location.file)
        val ctx =
            Ctx(
                world,
                imports,
                programSchemas,
                mutableMapOf(),
                mutableMapOf(),
                mutableListOf(),
                mutableListOf(),
                shadow = true,
                containerNames = containers.map { it.name }.toSet(),
                inPortFeeds = feeds,
                dates = dates,
            )
        evaluateProgram(doc, ctx)
        for (c in wiringOrder(containers, feeds)) resolveContainer(c, ctx)
        ctx.refOperands = emptyMap()
        ctx.isDatabaseText = false
        ctx.onPolars = false
        // Nobody says here which engine a statement of the program runs on.
        ctx.endsOnTextBesideDate = world?.engines.orEmpty().all(EngineReading::endsOnTextBesideDate)
        evaluateProgram(doc, ctx)
        return dates.found
    }

    /**
     * The columns that [op] gives, each with its type where that is certain, and null where nobody knows which columns
     * there are. The other passes guess here and there, for a wrong guess costs them a better message. Here it would
     * refuse a program that has an answer.
     */
    private fun typedOutput(
        op: OpCall,
        prevOut: List<Column>?,
        dates: DateBesideNumber,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
        isFirst: Boolean,
    ): List<Column>? {
        if (op.name in SOURCES_AND_SINKS) return if (op.name == "load") resolveLoad(op, ctx, scope) else null

        fun rowsOf(arg: Arg?): List<Column>? {
            val table = (arg?.value as? ExprArg)?.expr as? ColumnRef ?: return null
            // The rows that a step has rejected are not those that it gives.
            return if (table.port != null && table.column in OTHER_ROWS) null else scope[table.port ?: table.column]
        }
        val source = op.args.firstOrNull { it.name == null }?.takeIf { isFirst && op.name != "join" }
        val input = if (source != null) rowsOf(source) else prevOut
        val sides = op.args.filter { it.name in SIDES && (op.name == "join" || op.name in OF_TABLES) }
        val tables = if (op.name in OF_TABLES) op.args.filter { it.value is ExprArg } else sides + listOfNotNull(source)
        val joined =
            // In a chain the left side is what stands before the join.
            mapOf("left" to prevOut, "right" to null) + sides.associate { it.name!! to rowsOf(it) }

        fun columnsOf(ref: ColumnRef): List<Column> {
            // A reference in an SQL text says which table it means, also behind a join. In a text that reads one table
            // its alias is no side of a join.
            val operand = ctx.refOperands[ref.location]
            val rows =
                when {
                    operand != null -> scope[SqlOperands.variable(operand)]
                    op.name != "join" -> input
                    ref.port != null -> joined[ref.port]
                    else -> bothSides(joined)
                }
            return rows.orEmpty().filter { it.name == ref.column }
        }

        fun typeOf(e: org.tatrman.ttrp.expr.Expression): TtrpType =
            dates.typeOf(e, ctx.isDatabaseText, ctx.onPolars, ctx.endsOnTextBesideDate) { ref ->
                sameType(columnsOf(ref))
            } ?: UNKNOWN

        val listed =
            op.args.filter { it !in tables }.mapNotNull { arg ->
                val value = (arg.value as? ExprArg)?.expr ?: return@mapNotNull null
                val type = typeOf(value)
                (arg.name ?: (value as? ColumnRef)?.column)?.let { Column(it, type) }
            }
        val written =
            op.config?.entries.orEmpty().flatMap { entry ->
                when (entry) {
                    is org.tatrman.ttrp.ast.AssignEntry -> listOf(Column(entry.name, typeOf(entry.value)))
                    is org.tatrman.ttrp.ast.GroupByEntry ->
                        entry.keys.map {
                            Column(it, typeOf(entry.sources[it] ?: ColumnRef(null, it, entry.location)))
                        }
                }
            }
        return when (op.name) {
            "project", "select" -> listed
            "aggregate" -> written
            "calc" -> input?.filter { old -> written.none { it.name == old.name } }?.plus(written)
            "join" -> bothSides(joined)?.let(::eachOnce)
            in OF_TABLES -> {
                val all = listOfNotNull(prevOut.takeUnless { isFirst }) + tables.map { rowsOf(it) ?: return null }
                if (!isFirst && prevOut == null) return null
                // The first one names the columns, and a type is known where all of them have it.
                all.firstOrNull()?.map { column ->
                    val same = all.map { rows -> sameType(rows.filter { it.name == column.name }) }.distinct()
                    Column(column.name, same.singleOrNull() ?: UNKNOWN)
                }
            }
            in KEEPS_COLUMNS -> input
            else -> null
        }
    }

    /** The columns of both sides of a join, or null where those of one are not known. */
    private fun bothSides(joined: Map<String, List<Column>?>): List<Column>? =
        joined.values.map { it ?: return null }.flatten()

    /** Which of two columns with one name goes on is not asked here, so their type is known where it is the same. */
    private fun eachOnce(columns: List<Column>): List<Column> =
        columns.groupBy { it.name }.map { (name, same) -> Column(name, sameType(same) ?: UNKNOWN) }

    private fun sameType(columns: List<Column>): TtrpType? = columns.map { it.type }.distinct().singleOrNull()

    /** The bare source variable name of a single-input op (its first unnamed arg). */
    private fun sourceVar(op: OpCall): String? {
        val first = op.args.firstOrNull { it.name == null }?.value as? ExprArg ?: return null
        return (first.expr as? ColumnRef)?.takeIf { it.port == null }?.column
    }

    private fun attributeOf(name: org.tatrman.ttr.metadata.model.QualifiedName): Attribute? =
        modelIndex
            ?.objectsByQname
            ?.values
            ?.filterIsInstance<Entity>()
            ?.firstNotNullOfOrNull { e -> e.attributes.firstOrNull { it.qname.name == name.name } }

    /** Why [attribute] has no column. */
    private fun noColumn(attribute: Attribute?): String =
        if (attribute != null && modelIndex?.isExpression(attribute) == true) {
            BOUND_TO_EXPRESSION
        } else {
            "has no er2db binding reachable"
        }

    /**
     * er→db attribute rewrite (E-d): for an op whose input is an er entity, every
     * attribute reference in a predicate/config expr is rewritten to its db column
     * (mandatory provenance). An attribute with no er2db binding on a bound entity is
     * `TTRP-RES-005` (the entity-load path covers the unbound-entity case).
     */
    private fun recordAttributeRewrites(
        op: OpCall,
        entity: Entity,
        ctx: Ctx,
    ) {
        val entityBound = modelIndex?.erToDb(entity.qname)?.dbQname != null
        if (!entityBound) return
        val refs = mutableListOf<ColumnRef>()
        val sourceArg = op.args.firstOrNull { it.name == null }
        for (arg in op.args) {
            if (arg === sourceArg) continue // the data source, not a predicate
            (arg.value as? ExprArg)?.let { refs += exprColumnRefs(it.expr) }
        }
        op.config?.entries?.forEach { e ->
            if (e is org.tatrman.ttrp.ast.AssignEntry) refs += exprColumnRefs(e.value)
        }
        for (ref in refs) {
            val attr =
                entity.attributes.firstOrNull { it.qname.name.substringAfterLast('.') == ref.column } ?: continue
            val binding = modelIndex!!.erToDb(attr.qname)
            if (modelIndex?.isExpression(attr) == true) continue // said by refuseExpressions
            if (binding.dbQname == null) {
                ctx.diags +=
                    diag(
                        TtrpDiagnosticId.RES_005,
                        "attribute `${entity.qname.name}.${ref.column}` has no er2db binding reachable",
                        ref.location,
                    )
            } else {
                ctx.rewrites +=
                    ErRewrite(
                        erSpelling = ref.column,
                        dbSpelling = binding.dbQname!!.name.substringAfterLast('.'),
                        provenance =
                            Provenance("er.entity.${attr.qname.name}", ref.column, ref.location),
                        location = ref.location,
                    )
            }
        }
    }

    private fun exprColumnRefs(e: org.tatrman.ttrp.expr.Expression): List<ColumnRef> =
        when (e) {
            is ColumnRef -> listOf(e)
            is org.tatrman.ttrp.expr.FunctionCall -> e.args.flatMap { exprColumnRefs(it) }
            is org.tatrman.ttrp.expr.AggregateCall -> e.args.flatMap { exprColumnRefs(it) }
            is org.tatrman.ttrp.expr.Cast -> exprColumnRefs(e.expr)
            is org.tatrman.ttrp.expr.CaseWhen ->
                e.branches.flatMap { exprColumnRefs(it.first) + exprColumnRefs(it.second) } +
                    (e.elseExpr?.let { exprColumnRefs(it) } ?: emptyList())
            is org.tatrman.ttrp.expr.InList -> exprColumnRefs(e.expr) + e.items.flatMap { exprColumnRefs(it) }
            is org.tatrman.ttrp.expr.IsNull -> exprColumnRefs(e.expr)
            is org.tatrman.ttrp.expr.Literal -> emptyList()
            // MD dot-path is not a column ref; MD resolution is a separate pass (S3, R23).
            is org.tatrman.ttrp.expr.MdPath -> emptyList()
            // AU-core-P0: a `:name` binding / a duration names no column.
            is org.tatrman.ttrp.expr.ParamRef, is org.tatrman.ttrp.expr.DurationExpr -> emptyList()
            // TTRP 0.5: a cn definition form names concepts and labels, not columns (and is refused, TTRP-CN-001).
            is org.tatrman.ttrp.expr.ConceptForm -> emptyList()
        }

    /** The single-input schema of an op: its bare source arg, else the chain predecessor. */
    private fun inputOf(
        op: OpCall,
        prevOut: List<Column>?,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? = firstSource(op, scope) ?: prevOut

    private fun firstSource(
        op: OpCall,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        val first = op.args.firstOrNull { it.name == null }?.value
        if (first is ExprArg) {
            val ref = first.expr as? ColumnRef ?: return null
            if (ref.port == null) return scope[ref.column]
        }
        return null
    }

    // ----- load -----

    private fun resolveLoad(
        op: OpCall,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        val srcArg = op.args.firstOrNull { it.name == null } ?: return null
        val parts = refParts(srcArg) ?: return null
        val loc = srcArg.location
        val schemaArg = op.args.filter { it.name == "schema" }

        if (schemaArg.size > 1) {
            ctx.diags += diag(TtrpDiagnosticId.SCH_001, "more than one `schema:` on one load", loc)
        }

        if (parts.size == 1) {
            // Bare load: a model object (db table / er entity) by imported simple name (D-b-iii).
            val head = parts[0]
            // No-first-wins (C2-d/D-b): a case-insensitive same-name clash across imports is ambiguous.
            val clash = modelIndex?.findLoadableCi(head, ctx.imports)?.distinctBy { it.qname.name } ?: emptyList()
            if (clash.size > 1) {
                ctx.diags +=
                    diag(
                        TtrpDiagnosticId.RES_002,
                        "`$head` is ambiguous — it matches ${clash.joinToString(", ") { it.qname.name }}; qualify it",
                        loc,
                    )
                return null
            }
            val objs = ctx.imports.let { modelIndex?.findLoadable(head, it) } ?: emptyList()
            when {
                objs.size == 1 -> return loadModelObject(objs[0], loc, ctx, op.location)
                objs.size > 1 -> {
                    ctx.diags +=
                        diag(
                            TtrpDiagnosticId.RES_002,
                            "`$head` is ambiguous — exported by ${objs.size} imports; qualify it",
                            loc,
                        )
                    return null
                }
                else -> {
                    // A storage bare-load, or nothing.
                    val storage = ctx.world?.storages?.firstOrNull { it.qname.name == head }
                    if (storage == null) {
                        ctx.diags += diag(TtrpDiagnosticId.RES_001, "no storage or model object named `$head`", loc)
                    }
                    return null
                }
            }
        }

        // `er.entity.<name>` — the TTR-M reference spelling (the recipes', AU 17): the er entity named <name> the
        // imports bring into scope, no package path needed (AU-core-P1).
        if (parts.size == 3 && parts[0] == "er" && parts[1] == "entity") {
            ctx.recipeEntities[parts[2]]?.let { cols ->
                // A recipe's own verdict entity (06 A-11): the world's automation storage holds it (AU-core-P2).
                ctx.loadSources[op.location] =
                    LoadSourceResolver.unbound(
                        parts.joinToString("."),
                        parts[2],
                        cols.map {
                            it.name to
                                spelling(it.type)
                        },
                    )
                return cols
            }
            // The automation stdlib (`obligation`, `state_history`, `approvals`) needs no import (a prelude).
            val entities =
                (modelIndex?.findEntities(parts[2], ctx.imports) ?: emptyList())
                    .ifEmpty { modelIndex?.findStdlibEntities(parts[2]) ?: emptyList() }
            when {
                entities.size == 1 -> return loadModelObject(entities[0], loc, ctx, op.location)
                entities.size > 1 ->
                    ctx.diags +=
                        diag(
                            TtrpDiagnosticId.RES_002,
                            "`${parts.joinToString(".")}` is ambiguous — ${entities.size} imported packages define it",
                            loc,
                        )
                else ->
                    ctx.diags +=
                        diag(TtrpDiagnosticId.RES_001, "no er entity `${parts[2]}` in the imported packages", loc)
            }
            return null
        }

        // Dotted head.member.
        val head = parts[0]
        val member = parts.drop(1).joinToString(".")
        val storage = ctx.world?.storages?.firstOrNull { it.qname.name == head }
        if (storage != null) {
            return resolveStorageLoad(storage, member, schemaArg.firstOrNull(), loc, ctx)
        }
        // Qualified model loads use the same optional trailing tier as imports.
        val scope = ModelIndex.importScope(parts.dropLast(1), parts.joinToString("."))
        val objs =
            modelIndex?.findByPackage(scope.pkg, parts.last())?.filter {
                scope.tier == null || it.qname.schemaCode == scope.tier
            } ?: emptyList()
        if (objs.size == 1) return loadModelObject(objs[0], loc, ctx, op.location)
        ctx.diags +=
            diag(TtrpDiagnosticId.RES_001, "no storage or model object named `${parts.joinToString(".")}`", loc)
        return null
    }

    /** The columns of the database table with the full name [name]; null where the model has none. Nothing is reported. */
    private fun columnsOfTable(name: String): List<Column>? {
        val path = name.split('.')
        if (path.size == 1) return null
        val scope = ModelIndex.importScope(path.dropLast(1), name)
        val found = modelIndex?.findByPackage(scope.pkg, path.last()).orEmpty()
        val table = found.singleOrNull { scope.tier == null || it.qname.schemaCode == scope.tier }
        return (table as? DbTable)?.let(::columnsOf)
    }

    private fun columnsOf(table: DbTable): List<Column> =
        table.columns.map {
            Column(it.qname.name.substringAfterLast('.'), TtrpType.parse(it.dataType, it.length, it.precision))
        }

    private fun loadModelObject(
        obj: org.tatrman.ttr.metadata.model.ModelObject,
        loc: SourceLocation,
        ctx: Ctx,
        opLocation: SourceLocation? = null,
    ): List<Column>? {
        if (opLocation != null) {
            modelIndex?.let { idx ->
                LoadSourceResolver
                    .resolve(
                        obj,
                        idx,
                        allowUnbound =
                            if (ctx.recipeEntities.isEmpty()) {
                                null
                            } else {
                                ctx.world?.let { RecipePlacement.writable(obj.qname.dotted(), it) } == true
                            },
                    )?.let {
                        ctx.loadSources[opLocation] =
                            it
                    }
            }
        }
        return loadModelObjectSchema(obj, loc, ctx)
    }

    private fun loadModelObjectSchema(
        obj: org.tatrman.ttr.metadata.model.ModelObject,
        loc: SourceLocation,
        ctx: Ctx,
    ): List<Column>? =
        when (obj) {
            is DbTable -> columnsOf(obj)
            is Entity -> {
                ctx.pendingEntity = obj
                // er entity → db table via er2db (E-d early rewrite, mandatory provenance).
                val binding = modelIndex!!.erToDb(obj.qname)
                val physical = modelIndex.bindingTarget(obj)
                // Of a recipe the build says it, with the rest of what the recipe reads. A binding that leads nowhere
                // ends the plan before that, so it is said here.
                val nowhere = physical == null && binding.dbQname != null
                val wrong = if (ctx.recipeEntities.isEmpty() || nowhere) modelIndex.bindingError(obj) else null
                if (wrong != null) {
                    ctx.diags += diag(TtrpDiagnosticId.RES_005, wrong, loc)
                } else if (physical !is DbTable &&
                    physical !is org.tatrman.ttr.metadata.model.Query &&
                    physical !is org.tatrman.ttr.metadata.model.DbView
                ) {
                    // A stdlib entity is bound by the deploying world's automation storage, never by er2db.
                    if (LoadSourceResolver.resolve(
                            obj,
                            modelIndex,
                            allowUnbound =
                                if (ctx.recipeEntities.isEmpty()) {
                                    null
                                } else {
                                    ctx.world?.let { RecipePlacement.writable(obj.qname.dotted(), it) } == true
                                },
                        ) == null
                    ) {
                        ctx.diags +=
                            diag(
                                TtrpDiagnosticId.RES_005,
                                "entity `${obj.qname.namespace}.${obj.qname.name}` " +
                                    modelIndex.unreachable(obj, ctx.world).orEmpty(),
                                loc,
                            )
                    }
                } else {
                    ctx.rewrites +=
                        ErRewrite(
                            erSpelling = obj.qname.name,
                            dbSpelling = binding.dbQname!!.name,
                            provenance = Provenance("er.${obj.qname.namespace}.${obj.qname.name}", obj.qname.name, loc),
                            location = loc,
                        )
                }
                // Schema for typing stays er-named (logical attributes) at Stage 1.3.
                modelIndex.attributesOf(obj).map {
                    val name = it.qname.name.substringAfterLast('.')
                    val expression = if (modelIndex.isExpression(it)) "${obj.qname.name}.$name" else null
                    Column(name, TtrpType.parse(it.type, it.length, it.precision), expression)
                }
            }
            else -> null
        }

    private fun resolveStorageLoad(
        storage: ResolvedStorage,
        member: String,
        schemaArg: Arg?,
        loc: SourceLocation,
        ctx: Ctx,
    ): List<Column>? {
        // Schema precedence (D-c): inline > named-in-program > world-declared.
        val inline = schemaArg?.value as? SchemaLiteralArg
        if (inline != null) return columnsOf(inline.columns, ctx.diags)

        val schemaName = (schemaArg?.value as? ExprArg)?.let { (it.expr as? ColumnRef)?.column } ?: member
        ctx.programSchemas[schemaName]?.let { return it }
        val worldSchema = storage.schemas.firstOrNull { it.qname.name.substringAfterLast('.') == schemaName }
        if (worldSchema != null) {
            return worldSchema.columns.map { Column(it.key, TtrpType.written(it.value)) }
        }
        // No schema resolved anywhere.
        if (schemaArg != null) {
            ctx.diags +=
                diag(TtrpDiagnosticId.RES_001, "no schema named `$schemaName` — checked program and world", loc)
        } else if (storage.schemas.isNotEmpty()) {
            ctx.diags +=
                diag(
                    TtrpDiagnosticId.RES_001,
                    "no dataset `$member` on storage `${storage.qname.name}` and no schema given",
                    loc,
                )
        } else {
            ctx.diags +=
                diag(
                    TtrpDiagnosticId.SCH_002,
                    "ad-hoc load of `${storage.qname.name}.$member` has no schema anywhere",
                    loc,
                )
        }
        return null
    }

    // ----- store -----

    private fun resolveStore(
        op: OpCall,
        ctx: Ctx,
    ) {
        val srcArg = op.args.firstOrNull { it.name == null } ?: return
        val parts = refParts(srcArg) ?: return
        val head = parts[0]
        val world = ctx.world ?: return
        if (world.storages.any { it.qname.name == head }) return
        if (world.engines.any { it.qname.name == head }) {
            ctx.diags +=
                diag(TtrpDiagnosticId.MOV_001, "`store` expects a storage; `$head` is an engine", srcArg.location)
        } else {
            ctx.diags += diag(TtrpDiagnosticId.RES_001, "no storage named `$head`", srcArg.location)
        }
    }

    // ----- join + relation -----

    private fun resolveJoin(
        op: OpCall,
        ctx: Ctx,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        val left = (op.args.firstOrNull { it.name == "left" }?.value as? ExprArg)?.let { colName(it) }
        val right = (op.args.firstOrNull { it.name == "right" }?.value as? ExprArg)?.let { colName(it) }
        // on: relation X → er relation between the joined entities (RES-004) + rewrite.
        val onArg = op.args.firstOrNull { it.name == "on" }
        val rel = onArg?.value as? RelationArg
        if (rel != null) {
            resolveRelation(rel, left, right, ctx, portRows = { v -> v?.let { scope[it] } })
        }
        val leftCols = left?.let { scope[it] }
        val rightCols = right?.let { scope[it] }
        return merge(leftCols, rightCols)
    }

    private fun resolveRelation(
        rel: RelationArg,
        leftVar: String?,
        rightVar: String?,
        ctx: Ctx,
        /** A side's rows by its variable, when the scope knows them (review-119 m5: the port side's columns). */
        portRows: (String?) -> List<Column>? = { null },
    ) {
        val name = rel.qname.parts.last()
        val relations = modelIndex?.findRelations(name, ctx.imports) ?: emptyList()
        if (relations.isEmpty()) {
            ctx.diags +=
                diag(TtrpDiagnosticId.RES_004, "no relation named `$name` between the joined entities", rel.location)
            return
        }
        var leftEntity = leftVar?.let { ctx.varEntity[it] }
        var rightEntity = rightVar?.let { ctx.varEntity[it] }
        // AU-core-P2: a side that is no loaded entity — a chain's input, a container's port (`orders -> join(right:
        // load(er.entity.sales_line), on: relation rel_order_line)`) — is the relation's other endpoint; its rows carry
        // that entity's attributes by their logical names. Without one known side the join cannot be conditioned.
        var portSide: String? = null
        if ((leftEntity == null) != (rightEntity == null)) {
            val known = (leftEntity ?: rightEntity)!!
            val other =
                relations
                    .firstOrNull { known.qname.name == it.fromEntity.name || known.qname.name == it.toEntity.name }
                    ?.let { r -> if (r.fromEntity.name == known.qname.name) r.toEntity else r.fromEntity }
                    ?.let { q -> modelIndex?.entityInScope(q.name.substringAfterLast('.'), ctx.imports) }
            if (other != null && other.qname.name != known.qname.name) {
                if (leftEntity == null) {
                    leftEntity = other
                    portSide = "left"
                } else {
                    rightEntity = other
                    portSide = "right"
                }
            }
        }
        if (leftEntity == null || rightEntity == null) {
            ctx.diags +=
                diag(
                    TtrpDiagnosticId.RES_004,
                    "`on: relation $name` cannot be conditioned: neither joined side is an entity the relation names " +
                        "(load one side, or write the `on:` condition)",
                    rel.location,
                )
            return
        }
        run {
            val endpoints = setOf(leftEntity.qname.name, rightEntity.qname.name)
            val match =
                relations.firstOrNull {
                    setOf(it.fromEntity.name, it.toEntity.name) == endpoints
                }
            if (match == null) {
                val r = relations.first()
                ctx.diags +=
                    diag(
                        TtrpDiagnosticId.RES_004,
                        "relation `$name` is between `${r.fromEntity.name}` and `${r.toEntity.name}`, " +
                            "not `${leftEntity.qname.name}` and `${rightEntity.qname.name}`",
                        rel.location,
                    )
                return
            }
            // The port side's rows must carry the attributes the relation joins on (review-119 m5) — else they are
            // not the relation's other entity, and the condition would read whatever column has the name.
            if (portSide != null) {
                val cols = portRows(if (portSide == "left") leftVar else rightVar)?.map { it.name }?.toSet()
                val portEntity = (if (portSide == "left") leftEntity else rightEntity).qname.name
                val attrs =
                    match.joinPairs.map { p ->
                        (if (match.fromEntity.name == portEntity) p.fromAttr else p.toAttr).name.substringAfterLast('.')
                    }
                val missing = attrs.filter { cols != null && it !in cols }
                if (missing.isNotEmpty()) {
                    ctx.diags +=
                        diag(
                            TtrpDiagnosticId.RES_004,
                            "`on: relation $name` joins the $portSide rows as `${portEntity.substringAfterLast(
                                '.',
                            )}`, " +
                                "but they carry no `${missing.joinToString("`, `")}` — write the `on:` condition",
                            rel.location,
                        )
                    return
                }
            }
            synthesizeJoinCondition(match, leftEntity, rightEntity, rel, ctx, portSide)
        }
    }

    /**
     * The `on: relation X` → port-qualified join-condition `Expression` synthesis
     * (T2.1.0, review-001 1.3-A). For each of the relation's `joinPairs`, resolve
     * both er attributes to their db columns via er2db (E-d) and emit a
     * `left.<col> = right.<col>` equality (`op.eq`); AND them together (`op.and`).
     * The `left`/`right` ports follow which join arm loaded the relation's from/to
     * entity. Mandatory provenance (E-d) lets the condition render er-first. A
     * binding miss on any endpoint is `TTRP-RES-005` (E-d "bind it or reference db").
     */
    private fun synthesizeJoinCondition(
        match: Relation,
        leftEntity: Entity,
        rightEntity: Entity,
        rel: RelationArg,
        ctx: Ctx,
        /** The side whose rows are a port's (AU-core-P2): its columns are the logical attribute names. */
        portSide: String? = null,
    ) {
        val name = match.qname.name

        // Map the relation's fromEntity/toEntity onto the join's left/right ports. For a
        // self-relation (both arms load the same entity) entity identity can't disambiguate
        // orientation, so fall back to the relation's own orientation: from → left, to → right.
        val fromPort: String?
        val toPort: String?
        if (leftEntity.qname.name == rightEntity.qname.name) {
            fromPort = "left"
            toPort = "right"
        } else {
            fun portFor(entity: String): String? =
                when (entity) {
                    leftEntity.qname.name -> "left"
                    rightEntity.qname.name -> "right"
                    else -> null
                }
            fromPort = portFor(match.fromEntity.name)
            toPort = portFor(match.toEntity.name)
        }
        val eqs = mutableListOf<org.tatrman.ttrp.expr.Expression>()
        val logicalEqs = mutableListOf<org.tatrman.ttrp.expr.Expression>()
        val erSides = mutableListOf<String>()
        val dbSides = mutableListOf<String>()
        for (pair in match.joinPairs) {
            val fromCol = modelIndex?.erToDb(pair.fromAttr)?.dbQname
            val toCol = modelIndex?.erToDb(pair.toAttr)?.dbQname
            if (fromCol == null) {
                ctx.diags +=
                    diag(
                        TtrpDiagnosticId.RES_005,
                        "join key `${pair.fromAttr.name}` " + noColumn(attributeOf(pair.fromAttr)),
                        rel.location,
                    )
                return
            }
            if (toCol == null) {
                ctx.diags +=
                    diag(
                        TtrpDiagnosticId.RES_005,
                        "join key `${pair.toAttr.name}` " + noColumn(attributeOf(pair.toAttr)),
                        rel.location,
                    )
                return
            }
            val fromColName =
                if (fromPort ==
                    portSide
                ) {
                    pair.fromAttr.name.substringAfterLast('.')
                } else {
                    fromCol.name.substringAfterLast('.')
                }
            val toColName =
                if (toPort == portSide) pair.toAttr.name.substringAfterLast('.') else toCol.name.substringAfterLast('.')
            eqs +=
                org.tatrman.ttrp.expr.FunctionCall(
                    function = org.tatrman.ttrp.expr.CatalogId.EQ,
                    args =
                        listOf(
                            ColumnRef(fromPort, fromColName, rel.location),
                            ColumnRef(toPort, toColName, rel.location),
                        ),
                    location = rel.location,
                )
            logicalEqs +=
                org.tatrman.ttrp.expr.FunctionCall(
                    function = org.tatrman.ttrp.expr.CatalogId.EQ,
                    args =
                        listOf(
                            ColumnRef(fromPort, pair.fromAttr.name.substringAfterLast('.'), rel.location),
                            ColumnRef(toPort, pair.toAttr.name.substringAfterLast('.'), rel.location),
                        ),
                    location = rel.location,
                )
            erSides += "${pair.fromAttr.name} = ${pair.toAttr.name}"
            dbSides += "${fromPort ?: "?"}.$fromColName = ${toPort ?: "?"}.$toColName"
        }
        val condition =
            eqs.reduceOrNull { a, b ->
                org.tatrman.ttrp.expr
                    .FunctionCall(org.tatrman.ttrp.expr.CatalogId.AND, listOf(a, b), rel.location)
            }
        ctx.rewrites +=
            ErRewrite(
                erSpelling = erSides.joinToString(" and ").ifEmpty { name },
                dbSpelling = dbSides.joinToString(" and ").ifEmpty { "join-condition($name)" },
                provenance = Provenance("er.relation.$name", name, rel.location),
                location = rel.location,
                joinCondition = condition,
                logicalJoinCondition =
                    logicalEqs.reduceOrNull { a, b ->
                        org.tatrman.ttrp.expr
                            .FunctionCall(org.tatrman.ttrp.expr.CatalogId.AND, listOf(a, b), rel.location)
                    },
            )
    }

    // ----- aggregate output -----

    private fun aggregateOutput(
        op: OpCall,
        input: List<Column>?,
        ctx: Ctx,
        scope: Map<String, List<Column>?>,
    ): List<Column> {
        val config = op.config ?: return input ?: emptyList()
        val out = mutableListOf<Column>()
        val schemaMap = input?.let { mapOf("" to it) }
        for (entry in config.entries) {
            when (entry) {
                is org.tatrman.ttrp.ast.GroupByEntry ->
                    entry.keys.forEach { key ->
                        val source = entry.sources[key]
                        val operand = source?.let { ctx.refOperands[it.location] }
                        val rows = operand?.let { scope[SqlOperands.variable(it)] } ?: input
                        val t = rows?.firstOrNull { it.name == (source?.column ?: key) }?.type ?: TtrpType.Str
                        out += Column(key, t)
                    }
                is org.tatrman.ttrp.ast.AssignEntry -> {
                    val t =
                        ctx.typechecker.check(entry.value, schemaMap, aggregatesAllowed = true).type
                            ?: TtrpType.Named("agg")
                    out += Column(entry.name, t)
                }
            }
        }
        return out
    }

    /**
     * `select(a, b, …)` keeps exactly the listed columns, in that order (display pass only — the main pass keeps
     * the input row type, as it always has). A bare first arg naming an in-scope variable is the source when the
     * chain supplies none (`select(v, a, b)`); a listed column the input lacks comes out untyped.
     */
    private fun selectOutput(
        op: OpCall,
        prevOut: List<Column>?,
        scope: MutableMap<String, List<Column>?>,
    ): List<Column>? {
        var refs = op.args.mapNotNull { (it.value as? ExprArg)?.expr as? ColumnRef }
        var input = prevOut
        if (input == null) {
            val first = refs.firstOrNull()
            val source = first?.port == null && op.args.firstOrNull()?.name == null
            if (first != null && source && scope.containsKey(first.column)) {
                input = scope[first.column]
                refs = refs.drop(1)
            }
        }
        if (input == null) return null
        val byName = input.associateBy { it.name }
        return refs.map { byName[it.column] ?: Column(it.column, TtrpType.Named("")) }
    }

    // ----- action displays (DSP, grammar 0.14) -----

    /**
     * The display pass. Re-evaluates the program in a throwaway context ([Ctx.shadow]: sharper row types, its
     * diagnostics/rewrites discarded) — containers in wiring order so each IN port sees the OUT port feeding
     * it — collecting every `display(...)` site with the row type flowing into it. Then, per site whose name is
     * a row schema an import brings into scope, holds the rows to it (DSP-001/002/003); a name with several
     * sources that is NOT such a schema is DSP-004; a name two imports declare is RES-002. An unknown input
     * row type is deferred (no diagnostic here); the emitted display still never NULL-fills a required column:
     * the `sql-text` and Postgres emitters refuse the build (TTRP-DSP-001, from the port's static columns) and a
     * Polars island, whose frames carry no static columns, stops before it writes the display file.
     */
    private fun checkDisplays(
        doc: TtrpDocument,
        world: ResolvedWorld?,
        imports: List<ImportScope>,
        programSchemas: Map<String, List<Column>>,
        diags: MutableList<TtrpDiagnostic>,
    ): Map<SourceLocation, DisplaySchema> {
        val containers = doc.statements.filterIsInstance<ContainerDecl>()
        val names = containers.map { it.name }.toSet()
        val feeds = feedsOf(doc, containers, withVariables = false)
        val ctx =
            Ctx(
                world,
                imports,
                programSchemas,
                mutableMapOf(),
                mutableMapOf(),
                mutableListOf(),
                mutableListOf(),
                shadow = true,
                containerNames = names,
                inPortFeeds = feeds,
                displaySites = mutableListOf(),
            )
        for (c in wiringOrder(containers, feeds)) resolveContainer(c, ctx)
        evaluateProgram(doc, ctx)
        val sites = ctx.displaySites!!.sortedWith(compareBy({ it.op.location.line }, { it.op.location.column }))

        val out = LinkedHashMap<SourceLocation, DisplaySchema>()
        for ((name, group) in sites.groupBy { displayName(it.op) }) {
            if (!isDisplayName(name)) {
                group.mapTo(diags) { site ->
                    val message =
                        if (name.isBlank()) {
                            "a display needs a name, for it becomes a file's name"
                        } else {
                            "the name of a display becomes a file's name, and `$name` cannot be one"
                        }
                    diag(TtrpDiagnosticId.DSP_006, message, site.op.location)
                }
                continue
            }
            val candidates = modelIndex?.findRowSchemas(name, imports) ?: emptyList()
            if (candidates.size > 1) {
                val all = candidates.joinToString(", ") { it.qualifiedName }
                diags +=
                    diag(
                        TtrpDiagnosticId.RES_002,
                        "display `$name` is ambiguous — schemas $all are all imported; import only one",
                        group.first().op.location,
                    )
                continue
            }
            val record = candidates.singleOrNull()
            if (record == null) {
                // An ordinary (evidence) display: unchanged — but one name, several sources, is ambiguous.
                group.drop(1).forEach { site ->
                    diags +=
                        diag(
                            TtrpDiagnosticId.DSP_004,
                            "display `$name` has ${group.size} sources but `$name` is not a declared row schema — " +
                                "an ordinary display takes one source (first at line ${group.first().op.location.line})",
                            site.op.location,
                        )
                }
                continue
            }
            val schema =
                DisplaySchema(
                    name = record.name,
                    qualifiedName = record.qualifiedName,
                    columns =
                        record.columns.map {
                            DisplaySchemaColumn(it.name, it.type, it.optional, it.length, it.precision)
                        },
                )
            // A column no engine can produce (object / list / an unknown type id) — every build of this display
            // would fail at emit, pointing at a cast the author never wrote. Reported once, at the first source.
            for (col in schema.columns.filter { it.columnType == null }) {
                diags +=
                    diag(
                        TtrpDiagnosticId.DSP_005,
                        "display `$name`: column `${col.name}` of schema `${schema.qualifiedName}` is " +
                            "`${col.spelling}`, not a scalar column type",
                        group.first().op.location,
                    )
            }
            for (site in group) {
                out[site.op.location] = schema
                checkDisplayRows(name, schema, site, diags)
            }
        }
        return out
    }

    private fun evaluateProgram(
        doc: TtrpDocument,
        ctx: Ctx,
    ) {
        for (stmt in doc.statements) {
            when (stmt) {
                is Assignment -> assign(stmt.target, stmt.chain.elements, ctx, scope = "")
                is ChainStmt -> evalChain(stmt.chain.elements, ctx, ctx.varSchema)
                else -> Unit
            }
        }
    }

    /**
     * Program-level wiring `a.p -> b.q`: (b, q) is fed by (a, p). [withVariables] has `v -> b.q` too, where the scope
     * of `v` is the program's, the empty name.
     */
    private fun feedsOf(
        doc: TtrpDocument,
        containers: List<ContainerDecl>,
        withVariables: Boolean,
    ): Map<Pair<String, String>, Pair<String, String>> {
        val names = containers.map { it.name }.toSet()
        val feeds = LinkedHashMap<Pair<String, String>, Pair<String, String>>()
        for (stmt in doc.statements) {
            val elems = (stmt as? ChainStmt)?.chain?.elements ?: continue
            for ((x, y) in elems.zipWithNext()) {
                val from = (x as? DottedRef)?.parts ?: continue
                val to = (y as? DottedRef)?.parts ?: continue
                if (to.size != 2 || to[0] !in names) continue
                if (from.size == 2 && from[0] in names) {
                    feeds.putIfAbsent(to[0] to to[1], from[0] to from[1])
                } else if (withVariables && from.size == 1) {
                    feeds.putIfAbsent(to[0] to to[1], "" to from[0])
                }
            }
        }
        return feeds
    }

    /** DSP-001/002/003 for one action-display site; an unknown input row type is deferred. */
    private fun checkDisplayRows(
        name: String,
        schema: DisplaySchema,
        site: DisplaySite,
        diags: MutableList<TtrpDiagnostic>,
    ) {
        val input = site.input ?: return
        val loc = site.op.location
        val byName = input.associateBy { it.name }
        for (col in schema.columns) {
            val src = byName[col.name]
            if (src == null) {
                if (!col.optional) {
                    diags +=
                        diag(
                            TtrpDiagnosticId.DSP_001,
                            "display `$name` is missing column `${col.name}` (${col.spelling}) required by schema " +
                                "`${schema.qualifiedName}`",
                            loc,
                        )
                }
                continue
            }
            val target = col.columnType ?: continue // DSP-005, reported once for the schema
            if (DisplaySchema.assignable(src.type, target) == false) {
                diags +=
                    diag(
                        TtrpDiagnosticId.DSP_002,
                        "display `$name` column `${col.name}` is `${src.type}`, not assignable to `${col.spelling}` " +
                            "declared by schema `${schema.qualifiedName}`",
                        loc,
                    )
            }
        }
        val declared = schema.columns.map { it.name }.toSet()
        val extra = input.map { it.name }.filter { it !in declared }.distinct()
        if (extra.isNotEmpty()) {
            diags +=
                TtrpDiagnostic(
                    TtrpDiagnosticId.DSP_003,
                    Severity.WARNING,
                    "display `$name`: ${extra.joinToString(", ") { "`$it`" }} " +
                        (if (extra.size == 1) "is" else "are") + " not in schema `${schema.qualifiedName}` — " +
                        "dropped from the display's output",
                    loc,
                )
        }
    }

    /** Containers ordered so a container comes after every container wired into it (cycles: source order). */
    private fun wiringOrder(
        containers: List<ContainerDecl>,
        feeds: Map<Pair<String, String>, Pair<String, String>>,
    ): List<ContainerDecl> {
        val deps =
            containers.associate { c ->
                c.name to
                    feeds
                        .filterKeys { it.first == c.name }
                        .values
                        .map { it.first }
                        .toSet()
            }
        val done = LinkedHashSet<String>()
        val byName = containers.associateBy { it.name }
        var progress = true
        while (progress && done.size < containers.size) {
            progress = false
            for (c in containers) {
                if (c.name in done) continue
                if (deps.getValue(c.name).all { it in done || it == c.name || it !in byName }) {
                    done += c.name
                    progress = true
                }
            }
        }
        containers.forEach { done += it.name } // a wiring cycle (TTRP-CTL-002 downstream): fall back to source order
        return done.mapNotNull { byName[it] }
    }

    // ----- helpers -----

    private fun merge(
        left: List<Column>?,
        right: List<Column>?,
    ): List<Column>? {
        // AG-P0 F-AG: an UNKNOWN side (an untyped container IN port, a deferred source) makes the join's
        // row type unknown — returning the known side alone made a partial schema look complete, so every
        // column of the unknown side was then reported "not in scope" (TTRP-EXP-001) downstream.
        if (left == null || right == null) return null
        val combined = left + right
        // One name, bound to an expression on one side: no row carries that one, so the other side's is the column.
        val carried = combined.filter { it.expression == null }.map { it.name }.toSet()
        return combined.filter { it.expression == null || it.name !in carried }.distinctBy { it.name }
    }

    /**
     * `calc { x = … }` — add-semantics: the input row type plus each assigned column (an assignment to an
     * existing name re-types it). Unknown input ⇒ unknown output. (AG-P0: previously the calc output was
     * the input alone, so a later reference to `x` was a false TTRP-EXP-001.)
     */
    private fun calcOutput(
        op: OpCall,
        input: List<Column>?,
        ctx: Ctx,
    ): List<Column>? {
        if (input == null) return null
        val config = op.config ?: return input
        val schemaMap = mapOf("" to input)
        val out = LinkedHashMap<String, Column>()
        input.forEach { out[it.name] = it }
        for (entry in config.entries) {
            if (entry is org.tatrman.ttrp.ast.AssignEntry) {
                val t = ctx.typechecker.check(entry.value, schemaMap).type ?: TtrpType.Named("calc")
                out[entry.name] = Column(entry.name, t)
            }
        }
        return out.values.toList()
    }

    private fun columnsOf(
        columns: List<SchemaColumn>,
        diags: MutableList<TtrpDiagnostic>,
    ): List<Column> =
        columns.map { c ->
            val spelling = c.type.substringBefore('(')
            val written = c.type.substringAfter('(', "").substringBefore(')')
            val length = written.substringBefore(',').trim().toIntOrNull()
            val scale = written.substringAfter(',', "").trim().toIntOrNull()
            val t = TtrpType.parse(spelling, length, scale)
            // A closed list's column is text (TTRP 0.8); the rule set checker reads which list it is.
            if (spelling.startsWith("closed_list.")) return@map Column(c.name, TtrpType.Str)
            if (t is TtrpType.Named) {
                diags +=
                    diag(
                        TtrpDiagnosticId.SCH_003,
                        "unknown schema type `${c.type}` for column `${c.name}`",
                        c.location,
                    )
            }
            Column(c.name, t)
        }

    private fun refParts(arg: Arg): List<String>? {
        val v = arg.value
        if (v !is ExprArg) return null
        val ref = v.expr as? ColumnRef ?: return null
        return (ref.port?.split('.') ?: emptyList()) + ref.column
    }

    private fun colName(arg: ExprArg): String? = (arg.expr as? ColumnRef)?.takeIf { it.port == null }?.column

    private fun diag(
        id: TtrpDiagnosticId,
        message: String,
        loc: SourceLocation,
        suggestion: String? = id.suggestedAlternative,
    ) = TtrpDiagnostic(id, Severity.ERROR, message, loc, suggestion)

    private companion object {
        const val ONE_FILE = "on many computers the files of both are one"

        /** What computes nothing of its rows. */
        val SOURCES_AND_SINKS = setOf("load", "store", "display")

        /** The names of the two tables of an operation. */
        val SIDES = setOf("left", "right")

        /** They put the rows of tables with the same columns together. */
        val OF_TABLES = setOf("union", "intersect", "except")

        /** They take rows away or put them in an order. */
        val KEEPS_COLUMNS =
            setOf(
                "filter",
                "branch",
                "switch",
                "sort",
                "distinct",
                "limit",
                "sample",
                "head",
                "tail",
                "latest",
                "within",
            )

        /** What a step gives beside its rows, `checked.rejects`. */
        val OTHER_ROWS = setOf("rejects", "err")

        /** The type of a column of which nothing is known. */
        val UNKNOWN = TtrpType.Named("")
    }
}

/** One `display(...)` op met by the display pass, with the row type flowing into it (null = unknown). */
internal data class DisplaySite(
    val op: OpCall,
    val input: List<Column>?,
)

/** The name of a display is a file's name and stands in the scripts of every engine, so it has only signs named here. */
private fun isDisplayName(name: String): Boolean =
    DISPLAY_NAME.matches(name) && name.isNotBlank() && !name.startsWith(".") && ".." !in name

/** Letters of any language with their marks, digits, a space and a few signs that no script reads as its own. */
private val DISPLAY_NAME = Regex("""[\p{L}\p{M}\p{Nd} _.,()-]+""")

/** The display name of a `display(<name>)` op — its first bare argument's text (`""` for `display()`). */
fun displayName(op: OpCall): String {
    val expr = (op.args.firstOrNull { it.name == null }?.value as? ExprArg)?.expr ?: return ""
    return when (expr) {
        is ColumnRef -> (expr.port?.let { "$it." } ?: "") + expr.column
        is org.tatrman.ttrp.expr.Literal ->
            when (val v = expr.value) {
                is org.tatrman.ttrp.expr.LiteralValue.Str -> v.value
                is org.tatrman.ttrp.expr.LiteralValue.Num -> v.raw
                is org.tatrman.ttrp.expr.LiteralValue.Bool -> v.value.toString()
                org.tatrman.ttrp.expr.LiteralValue.Null -> "null"
            }
        else -> ""
    }
}

/**
 * An action display's declared row schema (grammar 0.14 `def schema`, resolved through the program's imports):
 * the shape `display(<name>)` rows are held to — and the one shape every source of the display is written in: each
 * engine casts every column to the type [DisplaySchemaColumn.columnType] maps it to.
 */
data class DisplaySchema(
    val name: String,
    val qualifiedName: String,
    val columns: List<DisplaySchemaColumn>,
) {
    companion object {
        /**
         * Is a [source] column assignable to a [target] schema column? Judged on the column vocabulary
         * ([ColumnType.accepts]): the same type (decimal precision/scale ignored); an integer → any integer,
         * decimal or float; any scalar → text (the host renders action fields as text); `datetime` ⇄ `timestamp`.
         * An object / list source is never assignable. Null when the source's type is unknown (an untyped calc /
         * aggregate value, a custom type id) — not judged here.
         */
        fun assignable(
            source: TtrpType,
            target: ColumnType,
        ): Boolean? {
            if (source is TtrpType.Obj || source is TtrpType.Lst) return false
            val from = ColumnType.of(source) ?: return null
            return target.accepts(from)
        }
    }
}

/**
 * One column of a [DisplaySchema]: its TTR-M [type] name, [optional], and — from the structured form
 * `{ type: decimal, length: 19, precision: 2 }` — [length] / [precision] (for a decimal: precision and scale).
 */
data class DisplaySchemaColumn(
    val name: String,
    val type: String,
    val optional: Boolean,
    val length: Int? = null,
    val precision: Int? = null,
) {
    /** The schema's own spelling of the type: the name, with `(length[,precision])` when the schema declares them. */
    val spelling: String
        get() =
            when {
                length != null && precision != null -> "$type($length,$precision)"
                length != null -> "$type($length)"
                else -> type
            }

    /** The scalar type every engine casts this column to; null when it is not one (TTRP-DSP-005). */
    val columnType: ColumnType? get() = ColumnType.of(type, length, precision)
}

/**
 * Feeds the Stage 1.2 typechecker real column lists (T1.3.6): resolved SSA-variable
 * and container-port schemas computed by [TtrpChecker]'s dataflow pass — replacing
 * the hand-fed `DeclaredSchemaSource` seam. A ref with no resolved schema returns
 * null, which the typechecker treats as "deferred" (no false EXP-001).
 */
class ResolvedSchemaSource(
    private val varSchema: Map<String, List<Column>?>,
) : SchemaSource {
    override fun schemaFor(ref: DottedRef): List<Column>? = varSchema[ref.parts.joinToString(".")]
}

/** A column type as a model attribute spells it (`int`, `text`, …) — a load source's type (AU-core-P2). */
private fun spelling(t: TtrpType): String =
    when (t) {
        is TtrpType.Integer -> "int"
        is TtrpType.Str -> "text"
        else -> t.canonical
    }
