// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttrp.resolve

import org.tatrman.ttr.metadata.model.Attribute
import org.tatrman.ttr.metadata.model.AutomationLlmCall
import org.tatrman.ttr.metadata.model.AutomationParameter
import org.tatrman.ttr.metadata.model.AutomationTemplateList
import org.tatrman.ttr.metadata.model.DbColumn
import org.tatrman.ttr.metadata.model.DbTable
import org.tatrman.ttr.metadata.model.DbView
import org.tatrman.ttr.metadata.model.Entity
import org.tatrman.ttr.metadata.model.LlmFieldClass
import org.tatrman.ttr.metadata.model.ModelObject
import org.tatrman.ttr.metadata.model.PackageNames
import org.tatrman.ttr.metadata.model.QualifiedName
import org.tatrman.ttr.metadata.model.Query
import org.tatrman.ttr.metadata.model.Relation
import org.tatrman.ttr.metadata.model.RowSchemaRecord
import org.tatrman.ttr.metadata.model.SchemaCode
import org.tatrman.ttr.metadata.model.parseSchemaCode
import org.tatrman.ttr.metadata.query.ErBindingResult
import org.tatrman.ttr.metadata.query.MetadataQuery
import org.tatrman.ttr.metadata.registry.RegistrySnapshot
import org.tatrman.ttr.metadata.world.EntityBindings
import org.tatrman.ttr.metadata.world.ResolvedWorld
import org.tatrman.ttr.semantics.AutomationValidator
import org.tatrman.ttr.semantics.ParameterType
import org.tatrman.ttrp.ast.ImportDecl
import org.tatrman.ttrp.ast.TtrpDocument

/** A resolved `import <pkg>(.<tier>)?.*` scope entry (D-b). */
data class ImportScope(
    val pkg: String,
    val tier: SchemaCode?,
    val raw: String,
)

/**
 * A read-only façade over a ttr-metadata [RegistrySnapshot] for TTR-P resolution
 * (D-a sub-1: the qname path/package derives the tier — no kind sigils). Everything
 * goes THROUGH ttr-metadata; ttrp-frontend never parses `.ttrm` directly.
 */
class ModelIndex(
    val snapshot: RegistrySnapshot,
    /** The query names that are written more than once, each with the package of every writing; the model holds one of them. */
    val sharedQueryNames: Map<String, List<String>>,
    private val packageOf: (ModelObject) -> String,
) {
    constructor(snapshot: RegistrySnapshot, packageOf: (ModelObject) -> String) : this(snapshot, emptyMap(), packageOf)

    private val query = MetadataQuery(snapshot)
    val objectsByQname = snapshot.model.objectByQname()
    private val objects: List<ModelObject> = objectsByQname.values.toList()
    private val objectsByDotted = objects.associateBy { it.qname.dotted() }

    fun objectNamed(qname: String): ModelObject? = objectsByDotted[qname]

    /** Loader-owned package identity, never inferred from the checkout's absolute path. */
    fun packageOf(obj: ModelObject): String = packageOf.invoke(obj)

    private val bindings = EntityBindings(snapshot.model)

    /**
     * Query bindings use db.query while query objects use their schema code. A target that is written with a package is
     * the object of that package.
     */
    fun bindingTarget(obj: ModelObject): ModelObject? {
        val target = erToDb(obj.qname).dbQname ?: return null
        return objectsByQname[target] ?: objects.firstOrNull {
            (it is Query || it is DbView) &&
                it.qname.name == target.name &&
                bindings.inPackage(target, it)
        }
    }

    /** Why nobody can read [entity] by its binding, to be said after its name; null if it leads to something. */
    fun unreachable(
        entity: Entity,
        world: ResolvedWorld?,
    ): String? {
        val target = bindingTarget(entity)
        if (target is DbTable || target is DbView || target is Query) return null
        val written = erToDb(entity.qname).dbQname
        return if (written == null) {
            "has no er2db binding reachable" +
                (world?.let { " in world `${it.qname.`package`}.${it.qname.name}`" } ?: "")
        } else {
            "is bound to `${whole(written)}`, no table, view or query of the model"
        }
    }

    /**
     * The attributes of [entity] whose column its table or view does not have, each with the name of that column. A
     * statement takes the last part of it, letter by letter. None where the model has no columns, as of every query and
     * of a table that is declared without.
     */
    fun strayColumns(entity: Entity): List<Pair<Attribute, String>> {
        val columns =
            when (val target = bindingTarget(entity)) {
                is DbTable -> target.columns
                is DbView -> target.columns
                else -> emptyList()
            }.map { it.qname.name.substringAfterLast('.') }.toSet()
        if (columns.isEmpty()) return emptyList()
        return entity.attributes.mapNotNull { a ->
            erToDb(a.qname).dbQname?.takeIf { it.name.substringAfterLast('.') !in columns }?.let { a to whole(it) }
        }
    }

    private fun whole(q: QualifiedName) = if (q.`package`.isEmpty()) q.dotted() else "${q.`package`}.${q.dotted()}"

    /** What is wrong with the bindings that mean [entity], or null: one leads to nothing, or two lead to two things. */
    fun bindingError(entity: Entity): String? =
        try {
            bindings.check(entity)
            null
        } catch (e: IllegalArgumentException) {
            e.message
        }

    /** Whether [attribute] is bound to an expression, which nobody carries out yet, so there is nothing to read. */
    fun isExpression(attribute: Attribute): Boolean = bindings.isExpression(attribute)

    /** Every entity of the model that is bound to [query]. */
    fun entitiesOver(query: Query): List<Entity> =
        objects.filterIsInstance<Entity>().filter { bindingTarget(it) === query }

    /** What is wrong with the binding of an entity that names [query] and leads nowhere, or null if there is none. */
    fun bindingErrorOver(query: Query): String? =
        objects
            .filterIsInstance<Entity>()
            .filter { erToDb(it.qname).dbQname?.name == query.qname.name && bindingTarget(it) == null }
            .firstNotNullOfOrNull(::bindingError)

    /** A package import reaches that package and its descendants, on segment boundaries. */
    fun packageExists(pkg: String): Boolean =
        objects.any { inPackage(it, pkg) } || rowSchemas.any { PackageNames.covers(pkg, it.pkg) }

    // The loader already resolves declaredPackage ?: computedPackage, including legacy files.
    // Neither an enclosing checkout directory nor an ER object's empty qname.package is identity.
    private fun inPackage(
        obj: ModelObject,
        pkg: String,
    ): Boolean = PackageNames.covers(pkg, packageOf(obj))

    /** Grammar 0.14 `def schema` row schemas (not model objects — carried on the model beside them). */
    private val rowSchemas: List<RowSchemaRecord> =
        snapshot.model.rowSchemas.values
            .toList()

    /**
     * Row schemas named [name] that an import brings into scope (action displays, grammar 0.14). Scoped the
     * way loadable objects are — loader package identity with segment-boundary descendants — and tier-neutral:
     * a bare `import <pkg>.*` or a
     * `db`-tier one reaches them. More than one hit is an ambiguity the caller reports (no first-wins).
     */
    fun findRowSchemas(
        name: String,
        imports: List<ImportScope>,
    ): List<RowSchemaRecord> = rowSchemasInScope(imports).filter { it.name == name }

    /** Every row schema named [name], imported or not: what an operation names, its own package says. */
    fun rowSchemasNamed(name: String): List<RowSchemaRecord> = rowSchemas.filter { it.name == name }

    /** Every row schema an import brings into scope (the [findRowSchemas] rule, any name), by qualified name. */
    fun rowSchemasInScope(imports: List<ImportScope>): List<RowSchemaRecord> =
        rowSchemas
            .filter { rs ->
                imports.any { imp ->
                    (imp.tier == null || imp.tier == SchemaCode.DB) &&
                        PackageNames.covers(imp.pkg, rs.pkg)
                }
            }.sortedBy { it.qualifiedName }

    private fun inScope(
        obj: ModelObject,
        imports: List<ImportScope>,
    ): Boolean =
        imports.any { imp ->
            inPackage(obj, imp.pkg) &&
                (imp.tier == null || obj.qname.schemaCode == imp.tier)
        }

    /** Presentation uses the same package/tier scope as resolution, including automation package imports. */
    fun objectsInScope(imports: List<ImportScope>): List<ModelObject> =
        (objects.filter { inScope(it, imports) } + automationInScope(imports)).distinctBy { it.qname }

    /** Loadable model objects (db table / er entity) with the given simple name in import scope (D-b-iii). */
    fun findLoadable(
        name: String,
        imports: List<ImportScope>,
    ): List<ModelObject> =
        objects.filter {
            (it is DbTable || it is Entity) && it.qname.name == name && inScope(it, imports)
        }

    /**
     * Loadable objects matching [name] case-INSENSITIVELY in scope — used to DETECT a
     * same-name clash (C2-d/D-b no-first-wins), e.g. er entity `sales_txn` vs db table
     * `SALES_TXN` both reachable under an all-tier import → the caller must qualify.
     */
    fun findLoadableCi(
        name: String,
        imports: List<ImportScope>,
    ): List<ModelObject> =
        objects.filter {
            (it is DbTable || it is Entity) && it.qname.name.equals(name, ignoreCase = true) && inScope(it, imports)
        }

    /** A full-qname load like `erp.accounts` → the object named [name] in package [pkg] (imports not required). */
    fun findByPackage(
        pkg: String,
        name: String,
    ): List<ModelObject> =
        objects.filter {
            (it is DbTable || it is Entity) && it.qname.name == name && inPackage(it, pkg)
        }

    /** Entities in import scope by simple name (used to resolve a load's underlying entity). */
    fun findEntity(
        name: String,
        imports: List<ImportScope>,
    ): Entity? = objects.filterIsInstance<Entity>().firstOrNull { it.qname.name == name && inScope(it, imports) }

    /** Every er entity named [name], whatever its package (the recipe key's entity — `key:` names no import). */
    fun entitiesNamed(name: String): List<Entity> = objects.filterIsInstance<Entity>().filter { it.qname.name == name }

    /** Every er entity named [name] the imports bring into scope (an `er.entity.<name>` load). */
    fun findEntities(
        name: String,
        imports: List<ImportScope>,
    ): List<Entity> = objects.filterIsInstance<Entity>().filter { it.qname.name == name && inScope(it, imports) }

    /**
     * The automation stdlib's entity named [name] (`obligation`, `state_history`, `approvals` — ttr-metadata adds
     * them, package `automation`, to a project that declares `model automation`). Recipes read them without an
     * import, as a prelude; a project's own entity of the name, when imported, is found first.
     */
    fun findStdlibEntities(name: String): List<Entity> =
        objects.filterIsInstance<Entity>().filter { it.qname.name == name && isAutomationStdlib(it) }

    /** True for an object of the automation stdlib (its synthetic source root, ttr-metadata `stdlibSnapshot`). */
    fun isAutomationStdlib(obj: ModelObject): Boolean = obj.sourceFile.startsWith(STDLIB_ROOT)

    /**
     * The automation objects (`def parameter · action · service · role · approval · program`) the imports bring into
     * scope — a recipe's `import <pkg>.automation.*` (AU-core-P1). Loader package identity, as for loadable objects.
     */
    fun automationInScope(imports: List<ImportScope>): List<org.tatrman.ttr.metadata.model.AutomationObject> =
        objects
            .filterIsInstance<org.tatrman.ttr.metadata.model.AutomationObject>()
            .filter { o -> imports.any { imp -> inPackage(o, imp.pkg) } }

    /**
     * The parameters [name] that the imports bring into scope. A recipe takes a parameter by this name alone, so those
     * of two packages are an error where it lists the name. Who needs the type or the value asks [parameterInScope].
     */
    fun parametersInScope(
        name: String,
        imports: List<ImportScope>,
    ): List<AutomationParameter> =
        automationInScope(imports).filterIsInstance<AutomationParameter>().filter { it.qname.name == name }

    /** The one parameter [name] of the imports; null when they have none, or several. */
    fun parameterInScope(
        name: String,
        imports: List<ImportScope>,
    ): AutomationParameter? = parametersInScope(name, imports).singleOrNull()

    /**
     * Why nobody can be asked for an answer of [call]: a template it may answer with has a parameter of a type that no
     * template takes. The checks of the model say it too, and a build of one text does not read what they say.
     */
    fun templateError(call: AutomationLlmCall): String? =
        call.returns
            ?.fields
            ?.values
            .orEmpty()
            .filterIsInstance<LlmFieldClass.TemplateList>()
            .firstNotNullOfOrNull { c ->
                val all = automationAll().filterIsInstance<AutomationTemplateList>().filter { it.qname.name == c.name }
                val list = all.firstOrNull { packageOf(it) == packageOf(call) } ?: all.firstOrNull()
                list?.wrongParameter()?.let { (parameter, type) ->
                    "`$parameter` of the template list `${c.name}` is `$type`, and the parameter of a template is " +
                        "one of ${AutomationValidator.TEMPLATE_PARAMETER_TYPES.joinToString(", ") { "`$it`" }}"
                }
            }

    /**
     * Why no recipe can take [parameter]: its type or its value is missing, the type is none that a parameter has, or
     * the value does not fit it. The checks of the model say it too, as with [templateError].
     */
    fun parameterError(parameter: AutomationParameter): String? {
        val what = "the parameter `${parameter.qname.name}`"
        val type = parameter.type
        return when {
            type == null -> "$what has no type"
            ParameterType.of(type) == null ->
                "$what is `$type`, and the type of a parameter is one of " +
                    ParameterType.entries.joinToString(", ") { "`${it.word}`" }
            else ->
                when (val value = parameter.value) {
                    null -> "$what has no value"
                    else -> AutomationValidator.parameterValueError(type, value)?.let { "$what: $it" }
                }
        }
    }

    /** Every automation object of the model, imported or not — a `def program` names its recipe, not the reverse. */
    fun automationAll(): List<org.tatrman.ttr.metadata.model.AutomationObject> =
        objects.filterIsInstance<org.tatrman.ttr.metadata.model.AutomationObject>()

    /**
     * The er entity named [name] as a recipe sees it (AU-core-P1): the imports' first, then the automation stdlib's
     * (a prelude). Never another package's entity of the same name.
     */
    fun entityInScope(
        name: String,
        imports: List<ImportScope>,
    ): Entity? = findEntities(name, imports).firstOrNull() ?: findStdlibEntities(name).firstOrNull()

    fun automationScope(imports: List<ImportScope>): AutomationScope =
        AutomationScope(
            imports,
            objects.filterIsInstance<org.tatrman.ttr.metadata.model.AutomationAction>().filter { obj ->
                imports.any { inPackage(obj, it.pkg) }
            },
            objects.filterIsInstance<Entity>().filter { obj ->
                imports.any {
                    inPackage(obj, it.pkg) &&
                        (it.tier == null || it.tier == obj.qname.schemaCode)
                }
            },
            objects.filterIsInstance<Entity>().filter(::isAutomationStdlib),
        ) { entity, prefix ->
            inPackage(entity, prefix)
        }

    /** The calendars of the model — entities with an attribute whose `semantics { role: event_date }` (D-82). */
    fun calendars(): List<Entity> = objects.filterIsInstance<Entity>().filter { isCalendar(it) }

    /** Every db foreign key (`def fk`): an sk's road to the calendar when a relation carries no `join:` pairs. */
    fun foreignKeys(): List<org.tatrman.ttr.metadata.model.DbForeignKey> =
        objects.filterIsInstance<org.tatrman.ttr.metadata.model.DbForeignKey>()

    /** Every relation of the model. */
    fun allRelations(): List<Relation> = objects.filterIsInstance<Relation>()

    /** Every relation with [entity] at either end (AU-core-P1: an sk's road to the calendar). */
    fun relationsOf(entity: Entity): List<Relation> =
        objects.filterIsInstance<Relation>().filter {
            it.fromEntity.name == entity.qname.name || it.toEntity.name == entity.qname.name
        }

    /** True for the calendar — an entity with an attribute whose `semantics { role: event_date }` (D-82). */
    fun isCalendar(entity: Entity): Boolean = entity.attributes.any { it.semantics?.role == "event_date" }

    /** Relations in import scope by simple name. */
    fun findRelations(
        name: String,
        imports: List<ImportScope>,
    ): List<Relation> = objects.filterIsInstance<Relation>().filter { it.qname.name == name && inScope(it, imports) }

    fun tableColumns(table: DbTable): List<Pair<String, String>> =
        table.columns.map { it.qname.name.substringAfterLast('.') to it.dataType }

    fun entityAttributes(entity: Entity): List<Pair<String, String>> =
        entity.attributes.map { it.qname.name.substringAfterLast('.') to it.type }

    fun erToDb(qname: QualifiedName): ErBindingResult = query.erToDb(qname)

    /** All db columns of a table (for join-condition / column typing). */
    fun columnsOf(table: DbTable): List<DbColumn> = table.columns

    fun attributesOf(entity: Entity): List<Attribute> = entity.attributes

    companion object {
        fun importsOf(document: TtrpDocument): List<ImportScope> =
            document.statements.filterIsInstance<ImportDecl>().map { importScope(it.qname.parts, it.qname.text) }

        /** Where ttr-metadata roots the automation stdlib's one source file. */
        private const val STDLIB_ROOT = "/automation-stdlib/"

        /**
         * Parse `import erp.er.*` → ImportScope(pkg="erp", tier=ER). Last segment as a tier when it is a schema code —
         * except `automation`: a recipe's `import hartland.automation.*` names the PACKAGE that holds the actions and
         * parameters (and an `x.automation` package's ER objects and row schemas must stay in scope); the automation
         * tier is never imported by its code (AU-core-P0 review-114 B1).
         */
        fun importScope(
            qnameParts: List<String>,
            raw: String,
        ): ImportScope {
            if (qnameParts.size >= 2) {
                val last = qnameParts.last()
                // Nor `cn` (grammar 0.17): the conceptual tier is not a TTR-P import scope; `x.cn` stays a package.
                val tier = parseSchemaCode(last)?.takeUnless { it == SchemaCode.AUTOMATION || it == SchemaCode.CN }
                if (tier != null) {
                    return ImportScope(qnameParts.dropLast(1).joinToString("."), tier, raw)
                }
            }
            return ImportScope(qnameParts.joinToString("."), null, raw)
        }
    }
}
