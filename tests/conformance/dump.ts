// SPDX-License-Identifier: Apache-2.0
/**
 * TS side of the conformance harness. Produces the normalised JSON dump
 * (contracts.md §5) that must be byte-identical to the Kotlin
 * `ConformanceDump.dump` output. See `packages/kotlin/ttr-parser/.../ConformanceDump.kt`
 * for the canonical spec; the two MUST be kept in lock-step (AST-NAMING.md).
 *
 * Normalisation: `kind` = TTR keyword, property names = TTR surface names, no
 * SourceLocation, object keys sorted alphabetically (recursively), present-only
 * properties (false booleans / empty lists & objects omitted), whole numbers as
 * integers.
 */
import type {
  ParseResult,
  Definition,
  PropertyValue,
  ObjectEntry,
  DataType,
  SearchBlock,
  SemanticsBlock,
  SecurityBlock,
  SecurityStatement,
  LocalizedString,
  LocalizedStringList,
  ValueLabels,
  ParameterDef,
  BindingProperty,
  BindingColumnEntry,
  Reference,
  ObjectValue,
  EngineDef,
  ExecutorDef,
  StorageDef,
  WorldSchemaDef,
  AutoBody,
  AutoEntry,
  AutoValue,
  ProcessDef,
  IdentityDef,
  GrantDef,
  DeploymentDef,
  ClientDef,
  StepDef,
  ConceptBody,
  ConceptSugar,
  EmbeddedBlock,
} from '@tatrman/parser';

type Json = string | number | boolean | null | Json[] | { [k: string]: Json };

const KIND_KEYWORD: Record<string, string> = {
  model: 'model',
  table: 'table',
  view: 'view',
  column: 'column',
  index: 'index',
  constraint: 'constraint',
  fk: 'fk',
  procedure: 'procedure',
  entity: 'entity',
  attribute: 'attribute',
  relation: 'relation',
  er2dbEntity: 'er2db_entity',
  er2dbAttribute: 'er2db_attribute',
  er2dbRelation: 'er2db_relation',
  query: 'query',
  role: 'role',
  er2cncRole: 'er2cnc_role',
  drillMap: 'drill_map',
  world: 'world',
  schema: 'schema',
  // The md kinds whose AST discriminator is not their keyword (0.17: fixture 77 is the first md def in
  // the corpus — the Kotlin dump already wrote the keyword).
  mdDomain: 'domain',
  mdMap: 'map',
  md2dbCubelet: 'md2db_cubelet',
  md2dbDomain: 'md2db_domain',
  md2dbMap: 'md2db_map',
  md2erCubelet: 'md2er_cubelet',
  md2erDimension: 'md2er_dimension',
};

export function dump(result: ParseResult): string {
  return print(dumpTree(result));
}

export function dumpTree(result: ParseResult): Json {
  const ast = result.ast;
  const sd = ast?.modelDirective;
  return {
    schemaDirective: sd
      ? { code: sd.modelCode, namespace: sd.schema ?? null, ...(sd.locale ? { locale: sd.locale } : {}) }
      : null,
    package: ast?.packageDecl?.name ?? null,
    imports: (ast?.imports ?? []).map((i) => ({ target: i.target, wildcard: i.wildcard })),
    definitions: (ast?.definitions ?? []).map(defTree),
    // PL-P4.S3 — only present when the document declares `security { … }` blocks
    // (the `locale` conditional-key precedent), so no existing baseline churns.
    ...((ast?.securityBlocks?.length ?? 0) > 0
      ? { securityBlocks: (ast!.securityBlocks ?? []).map(securityBlockTree) }
      : {}),
  };
}

function securityBlockTree(b: SecurityBlock): Json {
  return { statements: b.statements.map(securityStatementTree) };
}

function securityStatementTree(s: SecurityStatement): Json {
  switch (s.verb) {
    case 'own':
      return { verb: 'own', objectRef: s.objectRef, owner: s.owner };
    case 'classify':
      return { verb: 'classify', objectRef: s.objectRef, classification: s.classification };
    case 'grant':
      return { verb: 'grant', privilege: s.privilege, objectRef: s.objectRef, grantee: s.grantee };
    case 'mask':
      return { verb: 'mask', objectRef: s.objectRef };
  }
}

function defTree(d: Definition): Json {
  const out: { [k: string]: Json } = {
    // 0.17 — a concept def dumps its stereotype keyword, a cn binding its binding keyword.
    kind: d.kind === 'concept' ? d.stereotype : d.kind === 'conceptBinding' ? d.bindingKind : KIND_KEYWORD[d.kind] ?? d.kind,
    name: d.name,
    description: descOf((d as { description?: PropertyValue }).description),
    tags: (d as { tags?: string[] }).tags ?? [],
    properties: propsOf(d),
  };
  // 0.13 (NLS-P10): the localised form of the SAME property, present-only (a
  // plain-string model dumps byte-identically to what 0.12 produced).
  const dl = loc((d as { descriptionLocalized?: LocalizedString }).descriptionLocalized);
  if (dl !== undefined) out.descriptionLocalized = dl;
  // 0.21.x (CN-D32): a subkind written `variant` records the word, present-only (a `subkind` dumps as before).
  if (d.kind === 'concept' && d.spelling && d.spelling !== d.stereotype) out.spelling = d.spelling;
  return out;
}

function descOf(desc: PropertyValue | undefined): Json {
  if (!desc) return null;
  if (desc.kind === 'string' || desc.kind === 'tripleString') return desc.value;
  return null;
}

/**
 * Serialises a `sourceText` / `definitionSql` value (embedded-sql §6.1). A tagged
 * block becomes a `{ kind, tag, language, dialect, value }` object so the
 * tag/dialect resolution is conformance-checked; a plain string or triple-string
 * serialises to its bare value (matching the Kotlin dumper).
 */
function embeddedDump(v: PropertyValue): Json {
  if (v.kind === 'taggedBlock') {
    return { kind: 'taggedBlock', tag: v.tag, language: v.language, dialect: v.dialect, value: v.value };
  }
  if (v.kind === 'string' || v.kind === 'tripleString') return v.value;
  return null;
}

function propsOf(d: Definition): { [k: string]: Json } {
  const p: { [k: string]: Json } = {};
  const set = (k: string, v: Json | undefined) => {
    if (v !== undefined) p[k] = v;
  };
  switch (d.kind) {
    case 'project':
      if (d.version != null) p.version = d.version;
      break;
    case 'table':
      if (d.primaryKey?.length) p.primaryKey = d.primaryKey;
      if (d.columns?.length) p.columns = d.columns.map(defTree);
      if (d.indices?.length) p.indices = d.indices.map(defTree);
      if (d.constraints?.length) p.constraints = d.constraints.map(defTree);
      set('search', search(d.search));
      set('semantics', semantics(d.semantics));
      set('lexicon', lexicon(d.lexicon));
      break;
    case 'view':
      if (d.columns?.length) p.columns = d.columns.map(defTree);
      if (d.definitionSql) p.definitionSql = embeddedDump(d.definitionSql);
      set('search', search(d.search));
      break;
    case 'column':
      if (d.type) p.type = dataType(d.type);
      if (d.optional) p.optional = true;
      if (d.isKey) p.isKey = true;
      if (d.indexed) p.indexed = true;
      set('search', search(d.search));
      set('semantics', semantics(d.semantics));
      set('lexicon', lexicon(d.lexicon));
      break;
    case 'index':
      if (d.indexType) p.indexType = d.indexType;
      if (d.columns?.length) p.columns = d.columns;
      break;
    case 'constraint':
      if (d.constraintType) p.constraintType = d.constraintType;
      if (d.columns?.length) p.columns = d.columns;
      break;
    case 'fk':
      if (d.from) p.from = pv(d.from);
      if (d.to) p.to = pv(d.to);
      break;
    case 'procedure':
      if (d.parameters?.length) p.parameters = d.parameters.map(param);
      if (d.resultColumns?.length) p.resultColumns = d.resultColumns.map(defTree);
      break;
    case 'entity':
      if (d.labelPlural != null) p.labelPlural = d.labelPlural;
      if (d.nameAttribute) p.nameAttribute = d.nameAttribute.path;
      if (d.codeAttribute) p.codeAttribute = d.codeAttribute.path;
      if (d.aliases?.length) p.aliases = d.aliases;
      if (d.attributes?.length) p.attributes = d.attributes.map(defTree);
      if (d.roles?.length) p.roles = d.roles;
      set('displayLabel', loc(d.displayLabel));
      set('search', search(d.search));
      set('semantics', semantics(d.semantics));
      set('lexicon', lexicon(d.lexicon));
      set('binding', d.binding ? binding(d.binding) : undefined);
      set('concept', conceptSugar(d.concept));
      break;
    case 'attribute':
      if (d.type) p.type = dataType(d.type);
      if (d.isKey) p.isKey = true;
      if (d.optional) p.optional = true;
      set('displayLabel', loc(d.displayLabel));
      set('valueLabels', valueLabels(d.valueLabels));
      set('search', search(d.search));
      set('semantics', semantics(d.semantics));
      set('lexicon', lexicon(d.lexicon));
      set('binding', d.binding ? binding(d.binding) : undefined);
      // 0.16 — lifecycle states (present-only).
      if (d.states?.length) p.states = d.states;
      if (d.transitions?.length) {
        const t: { [k: string]: Json } = {};
        for (const e of d.transitions) t[e.from] = e.to;
        p.transitions = t;
      }
      set('concept', conceptSugar(d.concept));
      break;
    case 'relation':
      if (d.from) p.from = pv(d.from);
      if (d.to) p.to = pv(d.to);
      if (d.cardinality) p.cardinality = pv(d.cardinality);
      if (d.join && d.join.items.length) p.join = d.join.items.map(pv);
      set('search', search(d.search));
      set('binding', d.binding ? binding(d.binding) : undefined);
      break;
    case 'er2dbEntity':
      if (d.entity) p.entity = d.entity.path;
      if (d.target) p.target = targetVal(d.target);
      if (d.whereFilter) p.whereFilter = pv(d.whereFilter);
      break;
    case 'er2dbAttribute':
      if (d.attribute) p.attribute = d.attribute.path;
      if (d.target) p.target = targetVal(d.target);
      break;
    case 'er2dbRelation':
      if (d.relation) p.relation = d.relation.path;
      if (d.fk) p.fk = d.fk.path;
      break;
    case 'query':
      if (d.skipSecurity !== undefined) p.skipSecurity = d.skipSecurity;
      if (d.language) p.language = d.language;
      if (d.parameters?.length) p.parameters = d.parameters.map(param);
      if (d.sourceText) p.sourceText = embeddedDump(d.sourceText);
      set('search', search(d.search));
      break;
    case 'role':
      set('label', loc(d.label));
      set('search', search(d.search));
      // 0.16 — an automation role's free-form entries (present-only).
      if (d.entries?.length) p.entries = autoEntries(d.entries);
      break;
    case 'er2cncRole':
      if (d.entity) p.entity = d.entity.path;
      if (d.role) p.role = d.role.path;
      break;
    case 'drillMap': {
      if (d.from) p.from = d.from.path;
      if (d.to) p.to = d.to.path;
      if (d.args.length) {
        const args: { [k: string]: Json } = {};
        for (const a of d.args) args[a.name] = a.value.value;
        p.args = args;
      }
      set('display', loc(d.display));
      if (d.overrideAuto) p.override = true;
      break;
    }
    case 'area':
      if (d.packages.length) p.packages = d.packages;
      if (d.entities.length) p.entities = d.entities;
      break;
    // 0.14 — a named row schema: its column list, dumped exactly like a view's.
    case 'schema':
      if (d.columns?.length) p.columns = d.columns.map(defTree);
      break;
    case 'world':
      if (d.extends) p.extends = d.extends;
      if (d.engines.length) p.engines = d.engines.map(enginePartTree);
      if (d.executors.length) p.executors = d.executors.map(enginePartTree);
      if (d.storages.length) p.storages = d.storages.map(storageTree);
      // 0.16 — the automation world members (present-only).
      if (d.identities?.length) p.identities = d.identities.map(autoMemberTree);
      if (d.grants?.length) p.grants = d.grants.map(autoMemberTree);
      if (d.deployments?.length) p.deployments = d.deployments.map(autoMemberTree);
      if (d.processes?.length) p.processes = d.processes.map(processTree);
      if (d.clients?.length) p.clients = d.clients.map(autoMemberTree);
      break;
    // 0.16 — the automation kinds share one body.
    case 'parameter':
    case 'action':
    case 'service':
    case 'approval':
    case 'program':
    case 'recipe':
    // 0.23
    case 'operation':
    case 'llm_call':
    case 'closed_list':
    case 'template_list':
      Object.assign(p, autoBodyProps(d));
      break;
    case 'term':
    case 'pattern':
    case 'example':
      if (d.target) p.for = d.target.path;
      if (d.forms?.length) p.forms = d.forms;
      if (d.match !== undefined) p.match = d.match;
      if (d.text !== undefined) p.text = d.text;
      // 0.17 — the cn default sense (present-only: `default: false` dumps like no `default:`).
      if (d.default) p.default = true;
      if (d.sensePriority !== undefined) p.sense_priority = d.sensePriority;
      if (d.indexSecurity !== undefined) p.indexSecurity = d.indexSecurity;
      break;
    // 0.17 — the md hosts of the `concept { }` sugar. The md kinds dump no other property (they never
    // did); `concept` is present-only, so every pre-0.17 md fixture dumps unchanged.
    case 'md2erDimension':
      if (d.dimensionRef) set('dimension', d.dimensionRef);
      if (d.entity) set('entity', d.entity);
      if (Object.keys(d.attributes).length) set('attributes', d.attributes);
      break;
    case 'md2erCubelet':
      if (d.cubeletRef) set('cubelet', d.cubeletRef);
      if (d.entity) set('target', d.entity);
      if (Object.keys(d.attributes).length) set('attributes', d.attributes);
      if (d.measures && Object.keys(d.measures).length) set('measures', d.measures);
      set('physicalProps', d.physicalProps);
      break;
    case 'cubelet':
    case 'dimension':
    case 'mdDomain':
    case 'measure':
      set('concept', conceptSugar(d.concept));
      break;
    // 0.17 — the concept defs and the cn bindings share one body.
    case 'concept':
    case 'conceptBinding':
      Object.assign(p, conceptProps(d, false));
      break;
  }
  return p;
}

// ----- 0.17 cn serialisers (present-only; shared shape with ConformanceDump.kt / dump.py) -----

/**
 * A cn body as a key-sorted object keyed by the property as written (`value_space`, `is_a`, `event`).
 * The first of a repeated key wins (the walker reports the rest). `withCommon` adds `description` /
 * `descriptionLocalized` / `tags`, which a def dumps at its top level and the sugar has nowhere else.
 */
function conceptProps(b: ConceptBody, withCommon: boolean): { [k: string]: Json } {
  const p: { [k: string]: Json } = {};
  const seen = new Set<string>();
  for (const prop of b.properties) {
    if (seen.has(prop.key)) continue;
    seen.add(prop.key);
    switch (prop.kind) {
      case 'description':
        if (withCommon) {
          if (prop.value.kind === 'localizedString') p.descriptionLocalized = { ...prop.value.entries };
          else p.description = prop.value.value;
        }
        break;
      case 'tags':
        if (withCommon && prop.value.length) p.tags = prop.value;
        break;
      case 'label': {
        const l = loc(prop.value);
        if (l !== undefined) p.label = l;
        break;
      }
      case 'ref':
      case 'from':
      case 'until':
      case 'per':
      case 'grounds':
      case 'valueSpace':
        p[prop.key] = prop.ref.path;
        break;
      case 'involves':
        p.involves = prop.participants.map((pt) => (pt.label ? { label: pt.label, ref: pt.ref.path } : { ref: pt.ref.path }));
        break;
      case 'period':
        p.period = pv(prop.value);
        break;
      case 'extent':
      case 'basis':
        p[prop.key] = prop.value;
        break;
      case 'definition':
      case 'members':
      case 'filter':
        p[prop.key] = expressionBlock(prop.block);
        break;
      case 'lexicon': {
        const l = lexicon(prop.block);
        if (l !== undefined) p.lexicon = l;
        break;
      }
      case 'target':
        p.target = targetVal(prop.value);
        break;
      case 'entry':
        p[prop.key] = pv(prop.value);
        break;
    }
  }
  return p;
}

function conceptSugar(s: ConceptSugar | undefined): Json | undefined {
  return s ? conceptProps(s, true) : undefined;
}

/** An expression block: how it was written and its text (positions are impl-specific, never dumped). */
function expressionBlock(b: EmbeddedBlock): Json {
  return { form: b.form, language: b.language, text: b.text };
}

// ----- 0.16 automation serialisers (present-only; shared shape with ConformanceDump.kt / dump.py) -----

function autoBodyProps(b: AutoBody): { [k: string]: Json } {
  const p: { [k: string]: Json } = {};
  const l = loc(b.label);
  if (l !== undefined) p.label = l;
  if (b.type) p.type = dataType(b.type);
  if (b.columns?.length) p.columns = b.columns.map(defTree);
  if (b.target) p.target = targetVal(b.target);
  if (b.transition) {
    const t: { [k: string]: Json } = { attribute: b.transition.attribute };
    if (b.transition.to !== undefined) t.to = b.transition.to;
    if (b.transition.toColumn !== undefined) t.toColumn = b.transition.toColumn;
    if (b.transition.from.length) t.from = b.transition.from;
    p.transition = t;
  }
  if (b.set) p.set = { attribute: b.set.attribute, column: b.set.column };
  if (b.entries.length) p.entries = autoEntries(b.entries);
  return p;
}

function autoMemberTree(m: IdentityDef | GrantDef | DeploymentDef | ClientDef | StepDef): Json {
  const o: { [k: string]: Json } = { kind: m.kind };
  if ('name' in m && m.name !== undefined) o.name = m.name;
  const desc = descOf(m.description);
  if (desc !== null) o.description = desc;
  if (m.tags?.length) o.tags = m.tags;
  return { ...o, ...autoBodyProps(m) };
}

function processTree(pr: ProcessDef): Json {
  const o: { [k: string]: Json } = { kind: 'process', name: pr.name };
  const desc = descOf(pr.description);
  if (desc !== null) o.description = desc;
  if (pr.tags?.length) o.tags = pr.tags;
  if (pr.steps.length) o.steps = pr.steps.map(autoMemberTree);
  if (pr.entries.length) o.entries = autoEntries(pr.entries);
  return o;
}

/** An entry list dumps as a key-sorted object; a later duplicate key wins. */
function autoEntries(entries: AutoEntry[]): { [k: string]: Json } {
  const o: { [k: string]: Json } = {};
  for (const e of entries) o[e.key] = av(e.value);
  return o;
}

function av(v: AutoValue): Json {
  switch (v.kind) {
    case 'string':
      return { kind: 'string', value: v.value };
    case 'tripleString':
      return { kind: 'tripleString', value: v.value };
    case 'number':
      return { kind: 'number', value: v.value };
    case 'bool':
      return { kind: 'bool', value: v.value };
    case 'null':
      return { kind: 'null' };
    case 'id':
      return { kind: 'id', parts: v.parts, path: v.path };
    case 'duration':
      return { kind: 'duration', amount: v.amount, unit: v.unit };
    case 'tagged':
      return { kind: 'tagged', tag: v.tag, value: v.value };
    case 'call':
      return { kind: 'call', name: v.name, entries: autoEntries(v.entries) };
    case 'star':
      return { kind: 'star' };
    case 'autoObject':
      return { kind: 'object', entries: autoEntries(v.entries) };
    case 'autoList':
      return { kind: 'list', items: v.items.map(av) };
  }
}

// ----- world member serialisers (present-only flat objects; TTR-surface shape) -----

function manifestDump(m: Record<string, PropertyValue>): Json {
  const o: { [k: string]: Json } = {};
  for (const k of Object.keys(m)) o[k] = pv(m[k]);
  return o;
}

function enginePartTree(e: EngineDef | ExecutorDef): Json {
  const m: { [k: string]: Json } = { kind: e.kind, name: e.name };
  const desc = descOf(e.description);
  if (desc !== null) m.description = desc;
  if (e.tags?.length) m.tags = e.tags;
  if (e.type) m.type = e.type;
  if (e.version) m.version = e.version;
  if (e.extends) m.extends = e.extends;
  if (Object.keys(e.manifest).length) m.manifest = manifestDump(e.manifest);
  return m;
}

function storageTree(s: StorageDef): Json {
  const m: { [k: string]: Json } = { kind: s.kind, name: s.name };
  const desc = descOf(s.description);
  if (desc !== null) m.description = desc;
  if (s.tags?.length) m.tags = s.tags;
  if (s.type) m.type = s.type;
  if (s.via) m.via = s.via;
  if (s.hosts.length) m.hosts = s.hosts;
  if (s.staging) m.staging = true;
  if (s.extends) m.extends = s.extends;
  if (s.schemas.length) m.schemas = s.schemas.map(worldSchemaTree);
  if (Object.keys(s.manifest).length) m.manifest = manifestDump(s.manifest);
  return m;
}

function worldSchemaTree(w: WorldSchemaDef): Json {
  const fields: { [k: string]: Json } = {};
  for (const f of w.fields) fields[f.name] = f.type;
  return { kind: 'schema', name: w.name, fields };
}

function pv(v: PropertyValue): Json {
  switch (v.kind) {
    case 'string':
      return { kind: 'string', value: v.value };
    case 'tripleString':
      return { kind: 'tripleString', value: v.value };
    case 'taggedBlock':
      return embeddedDump(v);
    case 'number':
      return { kind: 'number', value: v.value };
    case 'bool':
      return { kind: 'bool', value: v.value };
    case 'null':
      return { kind: 'null' };
    case 'id':
      return { kind: 'id', parts: v.parts, path: v.path };
    case 'list':
      return { kind: 'list', items: v.items.map(pv) };
    case 'object':
      return { kind: 'object', entries: objEntries(v.entries) };
    case 'functionCall':
      return { kind: 'functionCall', name: v.name, args: v.args.map(pv) };
  }
}

function objEntries(entries: ObjectEntry[]): { [k: string]: Json } {
  const o: { [k: string]: Json } = {};
  for (const e of entries) o[e.key] = pv(e.value);
  return o;
}

function dataType(dt: DataType): Json {
  if (dt.kind === 'simple') return { name: dt.name };
  const o: { [k: string]: Json } = { name: dt.typeName };
  if (dt.length != null) o.length = dt.length;
  if (dt.precision != null) o.precision = dt.precision;
  return o;
}

/**
 * MS (vocabulary v3) — a semantics value may now be a list or a nested object.
 *
 * LIST order is preserved: it is contract (the first `measures:` item is the default
 * measure). OBJECT keys are sorted at every depth, the same rule the block's own entries
 * follow, so the two runtimes compare regardless of authored key order. The Kotlin
 * `semValue` sorts through its `obj()` helper to match.
 */
function semValue(v: Json): Json {
  if (Array.isArray(v)) return v.map(semValue);
  if (v !== null && typeof v === 'object') {
    const out: { [k: string]: Json } = {};
    for (const k of Object.keys(v).sort()) out[k] = semValue((v as { [k: string]: Json })[k]);
    return out;
  }
  return v;
}

function semantics(s: SemanticsBlock | undefined): Json | undefined {
  if (!s) return undefined;
  const m: { [k: string]: Json } = {};
  // Entries are emitted in sorted key order so TS and Kotlin dumps compare
  // regardless of source ordering (the block is an unordered map).
  for (const k of Object.keys(s.entries).sort()) m[k] = semValue(s.entries[k] as Json);
  const out: { [k: string]: Json } = { entries: m };
  if (s.duplicateProperties?.length) out.duplicateProperties = [...s.duplicateProperties].sort();
  return out;
}

function search(s: SearchBlock | undefined): Json | undefined {
  if (!s) return undefined;
  const m: { [k: string]: Json } = {};
  if (s.searchable) m.searchable = true;
  if (s.fuzzy) m.fuzzy = true;
  // 0.12 (RV-32): the method is dumped as its authored surface text (`TYPOS(2)`),
  // which keeps the three targets byte-identical without committing to a numeric
  // encoding.
  if (s.method) {
    const a = s.method.argument;
    m.method = `${s.method.name}${a === undefined ? '' : `(${a})`}`;
  }
  const kw = locList(s.keywords);
  if (kw) m.keywords = kw;
  if (s.patterns?.length) m.patterns = s.patterns;
  const desc = locList(s.descriptions);
  if (desc) m.descriptions = desc;
  if (s.examples?.length) m.examples = s.examples;
  if (s.aliases?.length) m.aliases = s.aliases;
  return Object.keys(m).length ? m : undefined;
}

// v4.4 — inline `lexicon { … }` block. Canonical shorthand keys only (the parser
// extracts terms/patterns/examples from the free-form object); present-only.
function lexicon(l: { terms?: string[]; patterns?: string[]; examples?: string[] } | undefined): Json | undefined {
  if (!l) return undefined;
  const m: { [k: string]: Json } = {};
  if (l.terms?.length) m.terms = l.terms;
  if (l.patterns?.length) m.patterns = l.patterns;
  if (l.examples?.length) m.examples = l.examples;
  return Object.keys(m).length ? m : undefined;
}

function loc(v: LocalizedString | undefined): Json | undefined {
  if (!v || !v.entries || Object.keys(v.entries).length === 0) return undefined;
  return { ...v.entries };
}

function locList(v: LocalizedStringList | undefined): Json | undefined {
  if (!v || !v.entries || Object.keys(v.entries).length === 0) return undefined;
  return { ...v.entries };
}

function valueLabels(v: ValueLabels | undefined): Json | undefined {
  if (!v || v.entries.length === 0) return undefined;
  const o: { [k: string]: Json } = {};
  for (const e of v.entries) {
    // A4-β (v4.4 S2): an entry with `aliases` dumps the widened `{ label, aliases }`
    // shape; a legacy entry keeps the flat localized-label shape (present-only, so
    // existing fixtures are byte-unchanged).
    o[e.key] = e.aliases && e.aliases.length ? { aliases: e.aliases, label: loc(e.label) ?? {} } : loc(e.label) ?? {};
  }
  return o;
}

function param(p: ParameterDef): Json {
  const m: { [k: string]: Json } = { name: p.name };
  if (p.type) m.type = dataType(p.type);
  if (p.label != null) m.label = p.label;
  if (p.direction != null) m.direction = p.direction;
  if (p.defaultValue !== undefined) m.defaultValue = p.defaultValue;
  if (p.binds !== undefined) m.binds = p.binds.map((r) => r.path);
  return m;
}

function binding(m: BindingProperty): Json {
  if (m.kind === 'bareId') return { kind: 'bareId', id: m.id.path };
  const o: { [k: string]: Json } = { kind: 'block' };
  if (m.target) o.target = targetVal(m.target);
  if (m.columns?.length) o.columns = m.columns.map(bindingColumn);
  if (m.fk) o.fk = m.fk.path;
  return o;
}

function bindingColumn(e: BindingColumnEntry): Json {
  const v = e.value;
  const value: Json =
    v.kind === 'bareId' ? { kind: 'bareId', id: v.id.path } : { kind: 'object', object: pv(v.object) };
  return { name: e.name, value };
}

function targetVal(t: ObjectValue | Reference): Json {
  if ('kind' in t && t.kind === 'object') return pv(t);
  return (t as Reference).path;
}

// ----- canonical printer: matches Kotlin's printCanonical / JSON.stringify(_, null, 4) -----

function print(value: Json): string {
  return JSON.stringify(sortDeep(value), null, 4);
}

function sortDeep(value: Json): Json {
  if (Array.isArray(value)) return value.map(sortDeep);
  if (value !== null && typeof value === 'object') {
    const out: { [k: string]: Json } = {};
    for (const k of Object.keys(value).sort()) out[k] = sortDeep(value[k]);
    return out;
  }
  return value;
}
