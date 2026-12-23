// SPDX-License-Identifier: Apache-2.0
package org.tatrman.ttr.semantics

import org.tatrman.ttr.parser.model.AreaDef
import org.tatrman.ttr.parser.model.AttributeDef
import org.tatrman.ttr.parser.model.AutomationDef
import org.tatrman.ttr.parser.model.ColumnDef
import org.tatrman.ttr.parser.model.ConceptBindingDef
import org.tatrman.ttr.parser.model.ConceptDef
import org.tatrman.ttr.parser.model.CubeletDef
import org.tatrman.ttr.parser.model.Md2dbCubeletDef
import org.tatrman.ttr.parser.model.Md2dbDomainDef
import org.tatrman.ttr.parser.model.Md2dbMapDef
import org.tatrman.ttr.parser.model.Md2erCubeletDef
import org.tatrman.ttr.parser.model.Md2erDimensionDef
import org.tatrman.ttr.parser.model.DimensionDef
import org.tatrman.ttr.parser.model.HierarchyDef
import org.tatrman.ttr.parser.model.MdDomainDef
import org.tatrman.ttr.parser.model.MdMapDef
import org.tatrman.ttr.parser.model.MeasureDef
import org.tatrman.ttr.parser.model.ConstraintDef
import org.tatrman.ttr.parser.model.Definition
import org.tatrman.ttr.parser.model.DrillMapDef
import org.tatrman.ttr.parser.model.EntityDef
import org.tatrman.ttr.parser.model.Er2CncRoleDef
import org.tatrman.ttr.parser.model.Er2DbAttributeDef
import org.tatrman.ttr.parser.model.Er2DbEntityDef
import org.tatrman.ttr.parser.model.Er2DbRelationDef
import org.tatrman.ttr.parser.model.FkDef
import org.tatrman.ttr.parser.model.IndexDef
import org.tatrman.ttr.parser.model.LexiconEntryDef
import org.tatrman.ttr.parser.model.ProjectDef
import org.tatrman.ttr.parser.model.ProcedureDef
import org.tatrman.ttr.parser.model.QueryDef
import org.tatrman.ttr.parser.model.RelationDef
import org.tatrman.ttr.parser.model.RoleDef
import org.tatrman.ttr.parser.model.SchemaDef
import org.tatrman.ttr.parser.model.TableDef
import org.tatrman.ttr.parser.model.ViewDef
import org.tatrman.ttr.parser.model.WorldDef

/**
 * Maps a Kotlin [Definition] subtype to the canonical TS `def.kind` string
 * (camelCase: `er2dbEntity`, `drillMap`, …). The semantics layer keys symbol
 * entries and resolution on this string so the Kotlin and TS implementations
 * produce identical qnames.
 */
fun kindOf(def: Definition): String =
    when (def) {
        is ProjectDef -> "project"
        is TableDef -> "table"
        is ViewDef -> "view"
        is ColumnDef -> "column"
        is IndexDef -> "index"
        is ConstraintDef -> "constraint"
        is FkDef -> "fk"
        is ProcedureDef -> "procedure"
        is EntityDef -> "entity"
        is AttributeDef -> "attribute"
        is RelationDef -> "relation"
        is Er2DbEntityDef -> "er2dbEntity"
        is Er2DbAttributeDef -> "er2dbAttribute"
        is Er2DbRelationDef -> "er2dbRelation"
        is QueryDef -> "query"
        is RoleDef -> "role"
        is Er2CncRoleDef -> "er2cncRole"
        is DrillMapDef -> "drillMap"
        is AreaDef -> "area"
        // 0.14 — a named row schema (tier-neutral; `modelForKind` maps it to `db`, the `area` precedent).
        is SchemaDef -> "schema"
        // v3.1 MD logical defs — kind strings mirror the TS `def.kind` discriminator (AST-NAMING).
        is MdDomainDef -> "mdDomain"
        is DimensionDef -> "dimension"
        is MdMapDef -> "mdMap"
        is HierarchyDef -> "hierarchy"
        is MeasureDef -> "measure"
        is CubeletDef -> "cubelet"
        // v3.1 MD → physical binding defs (schema binding) — kind strings mirror the TS discriminator.
        is Md2dbCubeletDef -> "md2dbCubelet"
        is Md2dbDomainDef -> "md2dbDomain"
        is Md2dbMapDef -> "md2dbMap"
        is Md2erDimensionDef -> "md2erDimension"
        is Md2erCubeletDef -> "md2erCubelet"
        is WorldDef -> "world"
        // v4.4 — a canonical lexicon entry keys on its keyword (`term`/`pattern`/
        // `example`), matching the TS `def.kind` discriminator.
        is LexiconEntryDef -> def.entryKind
        // 0.16 — the automation kinds key on their def keyword (`parameter`, `action`, …).
        is AutomationDef -> def.kind
        // 0.17 — the conceptual model. Mirrors the TS `def.kind` discriminator: every concept stereotype is
        // one kind, `concept` (model `cn`); a cn binding keys by its binding keyword ([keyKindOf]).
        is ConceptDef -> "concept"
        is ConceptBindingDef -> "conceptBinding"
    }

/**
 * The kind a def's canonical key is built from. Usually [kindOf]; a cn binding keys by its binding keyword
 * (`<pkg>.binding.cn2er_event.<name>` — the `md2er_cubelet` precedent), not by the shared `conceptBinding`
 * def kind. Every key builder goes through here. Mirrors TS `keyKindOf` (`default-schema.ts`).
 */
fun keyKindOf(def: Definition): String = if (def is ConceptBindingDef) def.bindingKind else kindOf(def)

/**
 * @deprecated Alias of [modelForKind] — the single kind→model source of truth
 * (D4/D14/D15). Applied only when a file has no explicit `schema` directive (an
 * explicit directive always wins for the whole file). `query`/`drillMap` → `db`
 * (D14, not the retired `query` value). Kept identical to the TS twin
 * (`defaultSchemaForKind` in `default-schema.ts`, also an alias of `modelForKind`).
 */
internal fun defaultSchemaForKind(
    kind: String,
    declaringModel: String = "",
): String = modelForKind(kind, declaringModel)

/**
 * The model codes a reference may lead with (D14: no `query`; D15: `cnc` schema-less; `world` v4.1; `cn` 0.17).
 * `automation` (0.16) keys symbols but is not a reference prefix — the automation stdlib's package is
 * named `automation` (review-114 B1). Mirrors TS `MODEL_CODES`.
 */
val MODEL_CODES = setOf("db", "er", "md", "binding", "cnc", "world", "cn")

/**
 * Kind → model layer (D14/D15). Mirrors TS `modelForKind` (`qname.ts`).
 * `query`/`drillMap` → `db` (D14); `role`/`er2cncRole` → `cnc` (D15); er2db / md2
 * binding kinds → `binding`; MD logical kinds → `md`; everything else → `db`.
 * A `query` declared in a `model er` file ([declaringModel] = the file's `model`
 * directive code) is a logical query → `er` (LQ L-1); [declaringModel] moves no
 * other kind (D12).
 */
@JvmOverloads
fun modelForKind(
    kind: String,
    declaringModel: String = "",
): String =
    if (kind == "query" && declaringModel == "er") {
        "er"
    } else if (kind == "role" && declaringModel == "automation") {
        // 0.16 — a `def role` in a `model automation` file is an automation role, not a cnc role.
        "automation"
    } else {
        modelForKindOnly(kind)
    }

private fun modelForKindOnly(kind: String): String =
    when (kind) {
        "entity", "attribute", "relation" -> "er"
        "er2dbEntity", "er2dbAttribute", "er2dbRelation",
        "md2dbCubelet", "md2dbDomain", "md2dbMap", "md2erCubelet", "md2erDimension",
        // 0.17 — the cn bindings: `conceptBinding` is the def kind, the ten binding keywords key it.
        "conceptBinding", "cn2md_kind", "cn2md_role", "cn2md_quality", "cn2md_event",
        "cn2er_kind", "cn2er_role", "cn2er_event", "cn2er_quality", "cn2er_phase", "cn2db_concept",
        -> "binding"
        // 0.17 — every concept stereotype is one kind, `concept`, in the schema-less model `cn` (CN-P2 S2.1).
        "concept" -> "cn"
        "role", "er2cncRole" -> "cnc"
        "mdDomain", "dimension", "mdMap", "hierarchy", "measure", "cubelet" -> "md"
        "world", "engine", "executor", "storage", "worldSchema" -> "world"
        // 0.16 — the automation world members nest in a world; the automation kinds are `automation`.
        "identity", "deployment", "process", "client" -> "world"
        "parameter", "action", "service", "approval", "program", "recipe",
        "operation", "llm_call", "closed_list", "template_list",
        -> "automation"
        else -> "db"
    }

/**
 * The symbol-table kind segment for a def kind, where the namespace alias
 * differs from the camelCase kind (MD logical/binding kinds). Mirrors TS
 * `namespaceForKind` (`default-schema.ts`). Returns "" for every other kind so
 * the caller keeps the raw kind.
 */
fun namespaceForKind(kind: String): String =
    when (kind) {
        "mdDomain" -> "domain"
        "mdMap" -> "map"
        "dimension" -> "dimension"
        "hierarchy" -> "hierarchy"
        "measure" -> "measure"
        "cubelet" -> "cubelet"
        "md2dbCubelet" -> "md2db_cubelet"
        "md2dbDomain" -> "md2db_domain"
        "md2dbMap" -> "md2db_map"
        "md2erDimension" -> "md2er_dimension"
        "md2erCubelet" -> "md2er_cubelet"
        else -> ""
    }

/**
 * The single source of the v4.0 uniform canonical-key shape
 * `<package>.<model>.<schema?>.<kind>.<parts>`. Mirrors TS `buildCanonicalKey`
 * (`qname.ts`): model derived from [kind] (and, for a `query`, [declaringModel] —
 * LQ L-1); schema present only for `db` (default `dbo`); kind segment uses the
 * namespace alias where one exists, else [kind].
 */
@JvmOverloads
fun buildCanonicalKey(
    packageName: String,
    schemaId: String,
    kind: String,
    parts: List<String>,
    declaringModel: String = "",
): String {
    val model = modelForKind(kind, declaringModel)
    val segments = mutableListOf<String>()
    if (packageName.isNotEmpty()) segments += packageName
    segments += model
    if (model == "db") segments += schemaId.ifEmpty { "dbo" }
    segments += namespaceForKind(kind).ifEmpty { kind }
    segments += parts
    return segments.joinToString(".")
}
