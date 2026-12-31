// SPDX-License-Identifier: Apache-2.0
/**
 * Grammar 0.16 — the automation model's semantic contract (AU-core-P0 S0.2 T4; AU ttr-core
 * contracts §2–§3). The TS twin of Kotlin `AutomationValidator.kt`: the same `ttr/automation-*` /
 * `ttr/states-*` codes on the same documents (a cross-target contract, pinned by the same fixtures).
 *
 * Project-scoped (references cross files) and standalone — the `validateWorldDocument` precedent:
 * not part of the lint rule set and excluded from the conformance dump. The automation stdlib
 * (`stock/automation-stdlib.ttrm`, see `loadAutomationStdlib` in `node-only`) joins the project when
 * the caller passes it and the project needs it (`automationStdlibNeeded`). Name matching is by
 * object name within the project (`role.ops` → the role `ops`).
 *
 * Grammar 0.23: operations, LLM calls, their lists and clients are checked by `automation-operations.ts`; a deployment
 * runs a workflow and a grant names a workflow or a recipe. `def service`, `def program` and what named a program are
 * refused the same way as the constructs below.
 *
 * Grammar 0.22 (D-142): the orchestration constructs the process engine took over still parse for one
 * release and are refused here, one `ttr/automation-removed` error each, naming its `CUT-nnn` and what
 * models it now (`removed-constructs.ts`, the twin of Kotlin `RemovedConstructs`).
 */
import type {
  AttributeDef,
  AutoBody,
  AutoValue,
  AutomationDef,
  Document,
  EntityDef,
  RoleDef,
  SourceLocation,
  WorldDef,
} from '@tatrman/parser';
import { AutomationOperations, schemaName, CLIENT_KEYS, LLM_CALL_KEYS, OPERATION_KEYS } from './automation-operations.js';
import {
  CUTS,
  REMOVED_CODE,
  cutMessage,
  isNativeTarget,
  isRemovedKey,
  isRemovedSink,
  removedInEntries,
  type Cut,
} from './removed-constructs.js';

export type AutomationSeverity = 'error' | 'warning' | 'info';

export interface AutomationDiagnostic {
  code: string;
  message: string;
  severity: AutomationSeverity;
  source: SourceLocation;
}

const PARAMETER_TYPES = new Set(['decimal', 'int', 'text', 'date', 'days', 'working_days', 'bool']);
// Keep aligned with Kotlin AutomationValidator.DURATION_UNITS and EngineAttributes.UNITS.
const DURATION_UNITS = new Set(['seconds', 'minutes', 'hours', 'days', 'working_days', 'weeks', 'months']);
const COLUMN_TYPES = new Set(['text', 'int', 'decimal', 'date', 'timestamp', 'bool', 'rows', 'role', 'action']);
const NATIVE_SINKS = new Set(['transition', 'writer', 'obligation']);
const APPROVAL_KINDS = new Set([
  'recipe', 'values', 'deployment', 'workflow', 'rule_set', 'context', 'llm_call', 'personal',
]);
const RUN_AS = new Set(['on_behalf_of', 'caller', 'author']);
const RUN_AS_SHAPE = '`identity.<n>`, `on_behalf_of`, `caller` or `author`';
/** What a deployment says of the writes of its workflow alone. */
const WRITES_ONLY = new Set(['user', 'dry_run']);
const GRANULARITIES = new Set(['recipe', 'parts', 'islands']);
const DEPLOYMENT_FLAGS = ['dry_run', 'enabled', 'ungoverned', 'allow_restricted_view', 'approval_override', 'obo_only'];
const WHO_SHAPE = '`role.<r>`, `identity.<i>`, `user.<u>`, `user "<u>"`, `*` or "*"';

/** The typed body properties each kind takes (description and tags are universal). */
const TYPED: Record<string, ReadonlySet<string>> = {
  parameter: new Set(['type', 'label']),
  action: new Set(['columns', 'transition', 'set', 'label']),
  approval: new Set(['label']),
  operation: new Set(['label']),
  llm_call: new Set(['label']),
  closed_list: new Set(['label']),
  template_list: new Set(['label']),
  client: new Set(),
  identity: new Set(),
  grant: new Set(),
  deployment: new Set(['target']),
};

/** Known free-form keys per kind (the typed alternatives are always allowed). */
const KNOWN: Record<string, ReadonlySet<string>> = {
  parameter: new Set(['value']),
  action: new Set(['sinks', 'approval', 'by', 'deliverable', 'due', 'dry_run']),
  approval: new Set(['by', 'quorum']),
  operation: OPERATION_KEYS,
  llm_call: LLM_CALL_KEYS,
  closed_list: new Set(['items']),
  template_list: new Set(['items']),
  role: new Set(['resolve', 'members']),
  identity: new Set(['principal', 'credential']),
  grant: new Set(['who', 'workflow', 'recipe', 'as']),
  deployment: new Set([
    'workflow', 'recipe', 'run_as', 'user', 'deadline', 'review', 'granularity', 'read_ceiling', ...DEPLOYMENT_FLAGS,
  ]),
  client: CLIENT_KEYS,
};

/** A project needs the stdlib when a document declares `model automation` (an import path segment does not count). */
export function automationStdlibNeeded(docs: readonly Document[]): boolean {
  return docs.some((d) => d.modelDirective?.modelCode === 'automation');
}

/**
 * Validate every automation object of a project.
 *
 * @param docs    every parsed document of the project
 * @param stdlib  the parsed automation stdlib; joins the project when given and the project needs it
 * @param workflows  the names of the project's workflows, which no model file holds: a deployment or a grant of any
 *   other is an error. Absent when the caller cannot know them; then a name is an information
 * @param recipes  the names of the project's recipes, in the same way for a grant; a recipe that a model file defines is
 *   known besides
 */
export function validateAutomationProject(
  docs: readonly Document[],
  options: {
    stdlib?: Document;
    includeStdlib?: boolean;
    workflows?: ReadonlySet<string>;
    recipes?: ReadonlySet<string>;
  } = {},
): AutomationDiagnostic[] {
  const include = options.includeStdlib ?? automationStdlibNeeded(docs);
  // The stdlib goes in FIRST so a project's own `obligation` / `state_history` / `approvals` wins
  // (review-114 M7 — the metadata loader's precedence).
  const all = include && options.stdlib ? [options.stdlib, ...docs] : [...docs];
  const ctx = new Ctx(new Index(all), options.workflows, options.recipes);
  for (const doc of docs) {
    const automationFile = doc.modelDirective?.modelCode === 'automation';
    for (const def of doc.definitions) {
      switch (def.kind) {
        case 'parameter':
        case 'action':
        case 'service':
        case 'approval':
        case 'program':
        case 'recipe':
        case 'operation':
        case 'llm_call':
        case 'closed_list':
        case 'template_list':
          ctx.automation(def);
          break;
        case 'role':
          if (automationFile || (def.entries?.length ?? 0) > 0) ctx.role(def);
          break;
        case 'world':
          ctx.world(def);
          break;
        case 'entity':
          for (const a of def.attributes ?? []) ctx.lifecycle(def, a);
          break;
        default:
          break;
      }
    }
  }
  return ctx.out;
}

function entry(body: { entries: { key: string; value: AutoValue }[] }, key: string): AutoValue | undefined {
  for (let i = body.entries.length - 1; i >= 0; i--) if (body.entries[i].key === key) return body.entries[i].value;
  return undefined;
}

function idPath(v: AutoValue | undefined): string | undefined {
  return v?.kind === 'id' ? v.path : undefined;
}

function typeName(t: AutomationDef['type']): string | undefined {
  if (!t) return undefined;
  return t.kind === 'simple' ? t.name : t.typeName;
}

/** A value as written (for messages and the grant triple key) — mirrors Kotlin `render`. */
function render(v: AutoValue): string {
  switch (v.kind) {
    case 'string':
    case 'tripleString':
      return `"${v.value}"`;
    case 'number':
      return String(v.value);
    case 'bool':
      return String(v.value);
    case 'null':
      return 'null';
    case 'id':
      return v.path;
    case 'duration':
      return `${v.amount} ${v.unit}`;
    case 'tagged':
      return `${v.tag} "${v.value}"`;
    case 'call':
      return `${v.name} { … }`;
    case 'star':
      return '*';
    case 'autoObject':
      return `{ ${v.entries.map((e) => `${e.key}: ${render(e.value)}`).join(', ')} }`;
    case 'autoList':
      return `[${v.items.map(render).join(', ')}]`;
  }
}

/** `who / workflow x / as`: two grants with one key are one grant written twice. */
function grantKey(g: AutoBody): string {
  const objects = ['workflow', 'recipe', 'program'].flatMap((key) => {
    const v = entry(g, key);
    return v ? [`${key} ${render(v).replace(/^"+|"+$/g, '')}`] : [];
  });
  const who = entry(g, 'who');
  const as = entry(g, 'as');
  return [who ? render(who) : '?', objects.join(', ') || '?', as ? render(as) : '?'].join(' / ');
}

class Index {
  readonly entities = new Map<string, EntityDef>();
  /** Each `def schema` with its columns; those of every package when several share a name. */
  readonly schemas = new Map<string, Set<string>>();
  readonly autos = new Map<string, Map<string, AutomationDef>>();
  readonly roles = new Set<string>();
  readonly queries = new Set<string>();
  readonly clients = new Set<string>();
  /** Each `def parameter` with the packages of the files that define it, sorted, where a file says its package. */
  readonly parameterPackages = new Map<string, readonly string[]>();

  constructor(docs: readonly Document[]) {
    for (const doc of docs) {
      const automationFile = doc.modelDirective?.modelCode === 'automation';
      for (const def of doc.definitions) {
        switch (def.kind) {
          case 'entity':
            this.entities.set(def.name, def);
            break;
          case 'schema':
            this.schemas.set(
              def.name,
              new Set([...(this.schemas.get(def.name) ?? []), ...(def.columns ?? []).map((c) => c.name)]),
            );
            break;
          case 'query':
            this.queries.add(def.name);
            break;
          case 'world':
            for (const c of def.clients ?? []) this.clients.add(c.name);
            break;
          case 'parameter':
          case 'action':
          case 'service':
          case 'approval':
          case 'program':
          case 'recipe':
          case 'operation':
          case 'llm_call':
          case 'closed_list':
          case 'template_list': {
            let m = this.autos.get(def.kind);
            if (!m) this.autos.set(def.kind, (m = new Map()));
            m.set(def.name, def);
            const declared = doc.packageDecl?.name;
            if (def.kind === 'parameter' && declared !== undefined) {
              const packages = this.parameterPackages.get(def.name) ?? [];
              if (!packages.includes(declared)) this.parameterPackages.set(def.name, [...packages, declared].sort());
            }
            break;
          }
          case 'role':
            if (automationFile || (def.entries?.length ?? 0) > 0) this.roles.add(def.name);
            break;
          default:
            break;
        }
      }
    }
  }

  has(kind: string, name: string): boolean {
    return this.autos.get(kind)?.has(name) === true;
  }

  /** `entity.attribute` (the last two segments of a dotted ref) → the attribute. */
  attribute(path: string): { entity?: EntityDef; attr?: AttributeDef } {
    const parts = path.split('.');
    if (parts.length < 2) return {};
    const entity = this.entities.get(parts[parts.length - 2]);
    if (!entity) return {};
    return { entity, attr: (entity.attributes ?? []).find((a) => a.name === parts[parts.length - 1]) };
  }
}

class Ctx {
  readonly out: AutomationDiagnostic[] = [];
  /** The world being checked: identity and process references resolve within it (review-114). */
  private currentWorld: WorldDef | undefined;
  private readonly operations: AutomationOperations;

  constructor(
    private readonly ix: Index,
    private readonly workflows?: ReadonlySet<string>,
    private readonly recipes?: ReadonlySet<string>,
  ) {
    this.operations = new AutomationOperations(ix, this);
  }

  report(code: string, message: string, source: SourceLocation, severity: AutomationSeverity = 'error'): void {
    this.out.push({ code, message, severity, source });
  }

  /** The removed constructs among [entries] (D-142), one error each; the key is not reported as unknown. */
  private removed(kind: string, what: string, entries: readonly { key: string; value: AutoValue; source: SourceLocation }[]): void {
    for (const hit of removedInEntries(kind, entries)) this.cut(what, hit.cut, hit.at);
  }

  private cut(what: string, c: Cut, at: SourceLocation): void {
    this.report(REMOVED_CODE, `${what}: ${c.ref} ${cutMessage(c)}`, at);
  }

  // ----- the kinds of `model automation` -----

  automation(def: AutomationDef): void {
    if (def.kind === 'recipe') return; // generated by the compiler; its shape is the compiler's contract
    const what = `${def.kind} '${def.name}'`;
    if (def.kind === 'service' || def.kind === 'program') {
      // one refusal for the object, one for each construct in it that went earlier; no property checks
      this.cut(what, def.kind === 'service' ? CUTS.SERVICE : CUTS.PROGRAM, def.source);
      this.removed(def.kind, what, def.entries);
      return;
    }
    this.commonEntries(def.kind, what, def);
    this.misplaced(def.kind, what, def, def.source);
    this.removed(def.kind, what, def.entries);
    switch (def.kind) {
      case 'parameter':
        this.parameter(def, what);
        break;
      case 'action':
        this.action(def, what);
        break;
      case 'approval':
        this.approval(def, what);
        break;
      case 'operation':
        this.operations.operation(def, what);
        break;
      case 'llm_call':
        this.operations.llmCall(def, what);
        break;
      case 'closed_list':
      case 'template_list':
        this.operations.list(def, what);
        break;
    }
  }

  private parameter(def: AutomationDef, what: string): void {
    const type = typeName(def.type);
    if (type === undefined) this.missing(what, 'type', def.source);
    else if (!PARAMETER_TYPES.has(type)) this.invalid(what, 'type', type, PARAMETER_TYPES, def.source);
    const value = entry(def, 'value');
    if (!value) this.missing(what, 'value', def.source);
    else if (
      type !== undefined && PARAMETER_TYPES.has(type) &&
      (!valueFits(type, value) || (type !== 'decimal' && value.kind === 'number' && !Number.isInteger(value.value)))
    ) {
      this.report('ttr/automation-invalid-value', `${what}: value ${render(value)} does not fit its type '${type}'`, value.source);
    }
  }

  private action(def: AutomationDef, what: string): void {
    const columns = def.columns ?? [];
    if (columns.length === 0) this.missing(what, 'columns', def.source);
    for (const col of columns) {
      const t = col.type ? (col.type.kind === 'simple' ? col.type.name : col.type.typeName) : undefined;
      const cw = `${what} column '${col.name}'`;
      if (t === undefined) this.missing(cw, 'type', col.source);
      else if (!COLUMN_TYPES.has(t)) {
        if (t.includes('.')) this.attributeRef(cw, t, col.source);
        else this.invalid(cw, 'type', t, new Set([...COLUMN_TYPES, '<entity>.<attribute>']), col.source);
      }
    }
    const names = new Set(columns.map((c) => c.name));
    const sinks = entry(def, 'sinks');
    if (!sinks) this.missing(what, 'sinks', def.source);
    else if (sinks.kind === 'autoObject') {
      for (const e of sinks.entries) {
        if (e.key === 'native') {
          // a removed sink (`deliver`, `task`, `start`, `emit`) is refused by `removed`
          if (!isRemovedSink(e.value)) this.enumId(what, 'sinks.native', e.value, NATIVE_SINKS);
        }
        else if (!(e.value.kind === 'string' || e.value.kind === 'tripleString' || e.value.kind === 'id')) {
          // a target's sink is its own vocabulary (a node name, `door`, `message`, …)
          this.report('ttr/automation-invalid-value', `${what}: sink '${e.key}' must be a name or a string`, e.value.source);
        }
      }
    } else this.shape(what, 'sinks', 'an object `{ native: …, <target>: … }`', sinks);
    const approval = entry(def, 'approval');
    if (approval) this.enumId(what, 'approval', approval, new Set(['none', 'required']));
    const by = entry(def, 'by');
    if (by) this.roleRef(what, 'by', by);
    else if (approval?.kind === 'id' && approval.path === 'required') this.missing(what, 'by', def.source);
    const deliverable = entry(def, 'deliverable');
    if (deliverable) this.bool(what, 'deliverable', deliverable);
    const due = entry(def, 'due');
    if (due) this.duration(what, 'due', due);
    const dryRun = entry(def, 'dry_run');
    if (dryRun && dryRun.kind !== 'autoObject') this.shape(what, 'dry_run', 'a localized text `{ en: …, cs: … }`', dryRun);
    const t = def.transition;
    if (t) {
      const { entity, attr } = this.attributeRef(`${what} transition`, t.attribute, t.source);
      if (t.toColumn !== undefined && !names.has(t.toColumn)) {
        this.report('ttr/automation-unknown-column', `${what}: transition target \`{${t.toColumn}}\` is not a column`, t.source);
      }
      if (entity && attr && (attr.states?.length ?? 0) > 0) {
        const states = new Set(attr.states);
        const name = `${entity.name}.${attr.name}`;
        if (t.to !== undefined && !states.has(t.to)) {
          this.report('ttr/states-unknown-state', `${what}: '${t.to}' is not a state of ${name} (${[...states].join(', ')})`, t.source);
        }
        for (const from of t.from) {
          if (!states.has(from)) this.report('ttr/states-unknown-state', `${what}: from-state '${from}' is not a state of ${name}`, t.source);
        }
        const allowed = new Map((attr.transitions ?? []).map((x) => [x.from, new Set(x.to)]));
        if (t.to !== undefined && allowed.size > 0) {
          for (const from of t.from) {
            // D-85: a self-transition is implicit and silent.
            if (from !== t.to && states.has(from) && !(allowed.get(from)?.has(t.to) ?? false)) {
              this.report('ttr/states-transition-not-allowed', `${what}: ${name} does not allow ${from} -> ${t.to}`, t.source);
            }
          }
        }
      }
    }
    const s = def.set;
    if (s) {
      this.attributeRef(`${what} set`, s.attribute, s.source);
      if (!names.has(s.column)) this.report('ttr/automation-unknown-column', `${what}: set column '${s.column}' is not a column`, s.source);
    }
  }

  private approval(def: AutomationDef, what: string): void {
    if (def.name === 'program') this.cut(what, CUTS.APPROVAL_PROGRAM, def.source);
    else if (!APPROVAL_KINDS.has(def.name)) {
      this.report('ttr/automation-invalid-value', `${what}: an approval is named by its kind (${[...APPROVAL_KINDS].join(', ')})`, def.source);
    }
    const by = entry(def, 'by');
    if (!by) this.missing(what, 'by', def.source);
    else this.roleRef(what, 'by', by);
    const quorum = entry(def, 'quorum');
    if (quorum && !isPositiveInt(quorum)) this.shape(what, 'quorum', 'a positive integer', quorum);
  }

  // ----- the automation role -----

  role(def: RoleDef): void {
    const what = `role '${def.name}'`;
    const entries = def.entries ?? [];
    for (const e of entries) if (!KNOWN.role.has(e.key) && !isRemovedKey('role', e.key)) this.unknownKey(what, e.key, e.source);
    this.removed('role', what, entries);
    const keys = new Set(entries.map((e) => e.key));
    if (keys.has('resolve') === keys.has('members')) {
      this.report('ttr/automation-role-resolve', `${what}: declare exactly one of \`resolve:\` and \`members:\``, def.source);
    }
    const body = { entries };
    const resolve = entry(body, 'resolve');
    if (resolve && !(resolve.kind === 'tagged' && resolve.tag === 'keycloak_group')) {
      this.shape(what, 'resolve', '`keycloak_group "<group>"`', resolve);
    }
    const members = entry(body, 'members');
    if (members && !(members.kind === 'autoList' && members.items.every((i) => i.kind === 'string' || i.kind === 'tripleString'))) {
      this.shape(what, 'members', 'a list of strings', members);
    }
  }

  // ----- the world members -----

  world(world: WorldDef): void {
    this.currentWorld = world;
    const executors = new Set(world.executors.map((e) => e.name));
    // World members share one name space; a duplicate involving an automation member is an error (an
    // engine/executor/storage clash among themselves predates 0.16 and is left as it was).
    const seenNames = new Set([...world.engines, ...world.executors, ...world.storages].map((m) => m.name));
    for (const m of [...(world.identities ?? []), ...(world.deployments ?? []), ...(world.clients ?? [])]) {
      if (seenNames.has(m.name)) this.report('ttr/automation-duplicate-member', `world '${world.name}': '${m.name}' names two members`, m.source);
      seenNames.add(m.name);
    }
    for (const m of world.identities ?? []) {
      const what = `identity '${m.name}'`;
      this.commonEntries('identity', what, m);
      this.misplaced('identity', what, m, m.source);
      const principal = entry(m, 'principal');
      if (!principal || (principal.kind !== 'string' && principal.kind !== 'tripleString')) this.missingOr(what, 'principal', 'a string', principal, m.source);
      const credential = entry(m, 'credential');
      if (!credential || credential.kind !== 'id') this.missingOr(what, 'credential', 'a connection name', credential, m.source);
    }
    const realmClients = new Set<string>();
    for (const m of world.clients ?? []) {
      const what = `client '${m.name}'`;
      this.commonEntries('client', what, m);
      this.misplaced('client', what, m, m.source);
      this.operations.client(m);
      const realm = entry(m, 'keycloak_client');
      if (realm?.kind !== 'string' && realm?.kind !== 'tripleString') continue;
      if (realmClients.has(realm.value)) {
        this.report(
          'ttr/automation-duplicate-member',
          `world '${world.name}': keycloak client '${realm.value}' is named by two clients`,
          realm.source,
        );
      }
      realmClients.add(realm.value);
    }
    const seen = new Set<string>();
    for (const g of world.grants ?? []) {
      this.grant(g);
      const triple = grantKey(g);
      if (seen.has(triple)) this.report('ttr/automation-duplicate-grant', `world '${world.name}': grant (${triple}) is declared twice`, g.source);
      seen.add(triple);
    }
    for (const d of world.deployments ?? []) this.deployment(d, executors);
    // `def process` parses for one release (grammar 0.22) only to be refused here (D-142).
    for (const p of world.processes ?? []) this.cut(`process '${p.name}'`, CUTS.PROCESS, p.source);
    for (const storage of world.storages) {
      const writable = storage.manifest['writable'];
      if (!writable) continue;
      const items = writable.kind === 'list' ? writable.items : [writable];
      // `<entity>` or `<entity>.<attribute>` (a string is a glob — not checked).
      for (const item of items) {
        if (item.kind === 'string') continue;
        if (item.kind !== 'id') {
          this.report('ttr/automation-invalid-value', `storage '${storage.name}': a writable item is \`<entity>\`, \`<entity>.<attribute>\` or a "glob"`, item.source);
          continue;
        }
        const parts = item.parts;
        const owner = parts.length >= 2 ? this.ix.entities.get(parts[parts.length - 2]) : undefined;
        let problem: string | undefined;
        if (this.ix.entities.has(parts[parts.length - 1])) problem = undefined;
        else if (!owner) problem = 'names no entity of the project';
        else if (!(owner.attributes ?? []).some((a) => a.name === parts[parts.length - 1])) problem = `names no attribute of '${owner.name}'`;
        if (problem) {
          this.report('ttr/automation-writable-unknown-entity', `storage '${storage.name}': writable '${item.path}' ${problem}`, item.source);
        }
      }
    }
  }

  private grant(g: AutoBody & { source: SourceLocation }): void {
    const what = 'grant';
    this.commonEntries('grant', what, g);
    this.misplaced('grant', what, g, g.source);
    const who = entry(g, 'who');
    if (!who) this.missing(what, 'who', g.source);
    else if (who.kind === 'star') {
      // anyone
    } else if (who.kind === 'tagged') {
      // `user "<name>"` — a username an id cannot spell (`-`, `@`).
      if (who.tag !== 'user') this.shape(what, 'who', WHO_SHAPE, who);
    } else if (who.kind === 'string' || who.kind === 'tripleString') {
      if (who.value !== '*') this.shape(what, 'who', WHO_SHAPE, who);
    } else if (who.kind === 'id') {
      const head = who.parts[0];
      if (head === 'role') this.roleRef(what, 'who', who);
      else if (head === 'identity') this.identityRef(what, 'who', who);
      else if (head === 'user') {
        if (who.parts.length < 2) this.shape(what, 'who', WHO_SHAPE, who);
      } else this.shape(what, 'who', WHO_SHAPE, who);
    } else this.shape(what, 'who', WHO_SHAPE, who);
    this.removed('grant', what, g.entries);
    const objects = ['workflow', 'recipe'].filter((key) => entry(g, key) !== undefined);
    if (objects.length === 0 && !entry(g, 'program')) {
      this.report('ttr/automation-missing-property', `${what}: \`workflow:\` or \`recipe:\` is required`, g.source);
    }
    if (objects.length > 1) {
      this.report('ttr/automation-invalid-value', `${what}: a grant names one of \`workflow:\`, \`recipe:\`, not both`, g.source);
    }
    for (const key of objects) {
      const v = entry(g, key)!;
      if (v.kind === 'star' || ((v.kind === 'string' || v.kind === 'tripleString') && v.value === '*')) continue;
      if (v.kind !== 'id') this.shape(what, key, `a ${key} name, \`*\` or "*"`, v);
      else if (key === 'recipe') this.recipeRef(what, v);
      else this.workflowRef(what, v);
    }
    const asV = entry(g, 'as');
    if (!asV) this.missing(what, 'as', g.source);
    else if (asV.kind === 'id' && asV.parts[0] === 'identity') this.identityRef(what, 'as', asV);
    else if (asV.kind !== 'id' || !RUN_AS.has(asV.path)) this.shape(what, 'as', RUN_AS_SHAPE, asV);
  }

  private deployment(d: AutoBody & { name: string; source: SourceLocation }, executors: Set<string>): void {
    const what = `deployment '${d.name}'`;
    this.commonEntries('deployment', what, d);
    this.misplaced('deployment', what, d, d.source);
    this.removed('deployment', what, d.entries);
    const workflow = entry(d, 'workflow');
    const recipe = entry(d, 'recipe');
    // a deployment refused for its `program:` or `process:` is not also told it lacks a workflow
    if (!workflow && !recipe && !entry(d, 'program') && !entry(d, 'process')) {
      this.report('ttr/automation-missing-property', `${what}: \`workflow:\` or \`recipe:\` is required`, d.source);
    }
    if (workflow && recipe) {
      const message = `${what}: a deployment names one of \`workflow:\`, \`recipe:\`, not both`;
      this.report('ttr/automation-invalid-value', message, d.source);
    }
    if (workflow?.kind === 'id') this.workflowRef(what, workflow);
    else if (workflow) this.shape(what, 'workflow', 'a workflow name', workflow);
    if (recipe?.kind === 'id') this.recipeRef(what, recipe);
    else if (recipe) this.shape(what, 'recipe', 'a recipe name', recipe);
    if (recipe && !workflow) {
      for (const e of d.entries.filter((x) => WRITES_ONLY.has(x.key))) {
        const message = `${what}: \`${e.key}:\` does nothing beside \`recipe:\`, for a recipe writes nothing`;
        this.report('ttr/automation-misplaced-property', message, e.source, 'warning');
      }
    }
    const target = d.target;
    if (target && 'path' in target) {
      if (isNativeTarget(target.path, executors)) this.cut(what, CUTS.NATIVE_TARGET, target.source);
      else if (!executors.has(target.path)) this.unknownRef(what, 'target', 'executor', target.path, target.source);
    } else if (target) this.report('ttr/automation-invalid-value', `${what}: target is an executor name`, target.source);
    const runAs = entry(d, 'run_as');
    const named = runAs?.kind === 'id' && runAs.parts[0] === 'identity';
    if (!runAs) this.missing(what, 'run_as', d.source);
    else if (runAs.kind === 'id' && named) this.identityRef(what, 'run_as', runAs);
    else if (!RUN_AS.has(idPath(runAs) ?? '')) {
      this.shape(what, 'run_as', RUN_AS_SHAPE, runAs);
    }
    const user = d.entries.filter((e) => e.key === 'user').pop();
    if (user && runAs && !named) {
      this.report('ttr/automation-misplaced-property', `${what}: \`user:\` belongs to \`run_as: identity.<n>\``, user.source);
    } else if (user) this.enumId(what, 'user', user.value, new Set(['gates_writes']));
    const deadline = entry(d, 'deadline');
    if (deadline) this.positiveDuration(what, 'deadline', deadline);
    const review = entry(d, 'review');
    if (review) this.review(what, review);
    const granularity = entry(d, 'granularity');
    if (granularity) this.enumId(what, 'granularity', granularity, GRANULARITIES);
    for (const flag of DEPLOYMENT_FLAGS) {
      const v = entry(d, flag);
      if (v) this.bool(what, flag, v);
    }
    const ceiling = entry(d, 'read_ceiling');
    if (ceiling && !isPositiveInt(ceiling)) this.shape(what, 'read_ceiling', 'a positive integer', ceiling);
  }

  private workflowRef(what: string, v: Extract<AutoValue, { kind: 'id' }>): void {
    if (!this.workflows) {
      this.report('ttr/automation-workflow-by-name', `${what}: workflow '${v.path}' is accepted by name`, v.source, 'info');
    } else if (!this.workflows.has(v.path)) this.unknownRef(what, 'workflow', 'workflow', v.path, v.source);
  }

  private recipeRef(what: string, v: Extract<AutoValue, { kind: 'id' }>): void {
    if (this.ix.has('recipe', v.path)) return;
    if (!this.recipes) {
      this.report('ttr/automation-recipe-precatalog', `${what}: recipe '${v.path}' is not in the catalog yet (accepted by name)`, v.source, 'info');
    } else if (!this.recipes.has(v.path)) this.unknownRef(what, 'recipe', 'recipe', v.path, v.source);
  }

  /**
   * `review: { <route>: <parameter> }`: each names a decimal parameter whose value is a rate 0…1. It is named without a
   * package, so one that several packages define is an error.
   */
  private review(what: string, v: AutoValue): void {
    if (v.kind !== 'autoObject' || v.entries.length === 0) {
      this.shape(what, 'review', '`{ <route>: <parameter> }`', v);
      return;
    }
    this.operations.once(what, 'review', v.entries);
    for (const e of v.entries) {
      const key = `review.${e.key}`;
      const path = idPath(e.value);
      if (path === undefined) {
        this.shape(what, key, 'a parameter name', e.value);
        continue;
      }
      const name = path.startsWith('parameter.') ? path.slice('parameter.'.length) : path;
      const parameter = this.ix.autos.get('parameter')?.get(name);
      if (!parameter) {
        this.unknownRef(what, key, 'parameter', name, e.value.source);
        continue;
      }
      const packages = this.ix.parameterPackages.get(name) ?? [];
      if (packages.length > 1) {
        this.report(
          'ttr/automation-invalid-value',
          `${what}: \`${key}:\` names parameter '${name}', which several packages define: ${packages.join(', ')}`,
          e.value.source,
        );
        continue;
      }
      const rate = entry(parameter, 'value');
      if (typeName(parameter.type) !== 'decimal' || rate?.kind !== 'number' || rate.value < 0 || rate.value > 1) {
        this.report(
          'ttr/automation-invalid-value',
          `${what}: \`${key}:\` names parameter '${name}', which is no decimal between 0 and 1`,
          e.value.source,
        );
      }
    }
  }

  // ----- attribute lifecycle (D-67) -----

  lifecycle(entity: EntityDef, attr: AttributeDef): void {
    const transitions = attr.transitions ?? [];
    if (transitions.length === 0) return;
    const name = `${entity.name}.${attr.name}`;
    if ((attr.states?.length ?? 0) === 0) {
      this.report('ttr/states-transitions-without-states', `${name} declares \`transitions:\` without \`states:\``, attr.source, 'warning');
      return;
    }
    const states = new Set(attr.states);
    const froms = new Set<string>();
    for (const t of transitions) {
      if (froms.has(t.from)) this.report('ttr/states-duplicate-transition', `${name}: \`transitions:\` names '${t.from}' twice`, t.source);
      froms.add(t.from);
      for (const s of [t.from, ...t.to]) {
        if (!states.has(s)) this.report('ttr/states-unknown-state', `${name}: transition names '${s}', which is not in its states`, t.source);
      }
    }
  }

  // ----- shared checks -----

  /** Unknown free-form keys, and a typed property that fell through to a free-form entry. */
  private commonEntries(kind: string, what: string, body: { entries: { key: string; source: SourceLocation }[] }): void {
    const known = KNOWN[kind] ?? new Set<string>();
    const seen = new Set<string>();
    for (const e of body.entries) {
      if (seen.has(e.key)) this.report('ttr/automation-duplicate-property', `${what}: \`${e.key}:\` is written twice`, e.source);
      seen.add(e.key);
      if (e.key === 'transition' || e.key === 'set') {
        const form = e.key === 'set' ? '<entity>.<attribute> = <column>' : '<entity>.<attribute> -> <state>';
        this.report('ttr/automation-malformed-property', `${what}: \`${e.key}:\` is \`${form}\``, e.source);
      } else if (!known.has(e.key) && !isRemovedKey(kind, e.key)) this.unknownKey(what, e.key, e.source);
    }
  }

  private attributeRef(what: string, path: string, source: SourceLocation): { entity?: EntityDef; attr?: AttributeDef } {
    const found = this.ix.attribute(path);
    if (!found.entity) this.report('ttr/automation-unknown-attribute', `${what}: '${path}' names no entity of the project`, source, 'warning');
    else if (!found.attr) {
      this.report('ttr/automation-unknown-attribute', `${what}: '${found.entity.name}' has no attribute '${path.split('.').pop()}'`, source);
    }
    return found;
  }

  schemaRef(what: string, key: string, v: Extract<AutoValue, { kind: 'id' }>): void {
    if (!this.ix.schemas.has(schemaName(v))) this.report('ttr/automation-event-not-schema', `${what}: ${key} '${v.path}' is no \`def schema\``, v.source);
  }

  roleRef(what: string, key: string, v: AutoValue): void {
    if (v.kind !== 'id' || v.parts.length !== 2 || v.parts[0] !== 'role') {
      this.shape(what, key, '`role.<name>`', v);
      return;
    }
    if (!this.ix.roles.has(v.parts[1])) this.unknownRef(what, key, 'role', v.parts[1], v.source);
  }

  private identityRef(what: string, key: string, v: Extract<AutoValue, { kind: 'id' }>): void {
    if (v.parts.length !== 2 || !(this.currentWorld?.identities ?? []).some((i) => i.name === v.parts[1])) {
      this.unknownRef(what, key, 'identity', v.parts.slice(1).join('.'), v.source);
    }
  }

  private duration(what: string, key: string, v: AutoValue): void {
    if (v.kind !== 'duration') this.shape(what, key, 'a duration (`2 working_days`)', v);
    else if (!DURATION_UNITS.has(v.unit)) this.invalid(what, `${key} unit`, v.unit, DURATION_UNITS, v.source);
    else if (v.amount < 0 || !Number.isInteger(v.amount)) {
      this.report('ttr/automation-invalid-value', `${what}: \`${key}:\` must be a whole, non-negative amount`, v.source);
    }
  }

  /** A `duration` of more than nothing (a timeout, a deadline, an interval). */
  positiveDuration(what: string, key: string, v: AutoValue): void {
    if (v.kind === 'duration' && v.amount === 0) {
      this.report('ttr/automation-invalid-value', `${what}: \`${key}:\` must be more than nothing`, v.source);
    } else this.duration(what, key, v);
  }

  /** A typed property the kind does not take (`transition:` on a program, `target:` on an action, …). */
  private misplaced(kind: string, what: string, body: AutoBody, source: SourceLocation): void {
    const allowed = TYPED[kind] ?? new Set<string>();
    const present: Array<[string, SourceLocation | undefined]> = [];
    if (body.label) present.push(['label', undefined]);
    if (body.type) present.push(['type', undefined]);
    if (body.columns?.length) present.push(['columns', body.columns[0].source]);
    if (body.target) present.push(['target', body.target.source]);
    if (body.transition) present.push(['transition', body.transition.source]);
    if (body.set) present.push(['set', body.set.source]);
    for (const [key, at] of present) {
      if (!allowed.has(key)) this.report('ttr/automation-misplaced-property', `${what}: ${/^[aeio]/.test(kind) ? 'an' : 'a'} ${kind} takes no \`${key}:\``, at ?? source);
    }
  }

  bool(what: string, key: string, v: AutoValue): void {
    if (v.kind !== 'bool') this.shape(what, key, '`true` or `false`', v);
  }

  enumId(what: string, key: string, v: AutoValue, allowed: ReadonlySet<string>): void {
    const id = idPath(v);
    if (id === undefined || !allowed.has(id)) this.invalid(what, key, render(v), allowed, v.source);
  }

  missing(what: string, key: string, source: SourceLocation): void {
    this.report('ttr/automation-missing-property', `${what}: \`${key}:\` is required`, source);
  }

  private missingOr(what: string, key: string, expected: string, v: AutoValue | undefined, source: SourceLocation): void {
    if (!v) this.missing(what, key, source);
    else this.shape(what, key, expected, v);
  }

  shape(what: string, key: string, expected: string, v: AutoValue): void {
    this.report('ttr/automation-invalid-value', `${what}: \`${key}:\` must be ${expected}, not ${render(v)}`, v.source);
  }

  private invalid(what: string, key: string, value: string, allowed: ReadonlySet<string>, source: SourceLocation): void {
    this.report('ttr/automation-invalid-value', `${what}: ${key} '${value}' is not one of ${[...allowed].join(', ')}`, source);
  }

  unknownKey(what: string, key: string, source: SourceLocation): void {
    this.report('ttr/automation-unknown-property', `${what}: unknown property \`${key}:\``, source, 'warning');
  }

  unknownRef(what: string, key: string, kind: string, name: string, source: SourceLocation): void {
    this.report('ttr/automation-unknown-reference', `${what}: ${key} names no ${kind} '${name}'`, source);
  }
}

function valueFits(type: string, v: AutoValue): boolean {
  switch (type) {
    case 'decimal':
    case 'int':
    case 'days':
    case 'working_days':
      return v.kind === 'number';
    case 'bool':
      return v.kind === 'bool';
    default:
      return v.kind === 'string' || v.kind === 'tripleString';
  }
}

function isPositiveInt(v: AutoValue): boolean {
  return v.kind === 'number' && v.value >= 1 && Number.isInteger(v.value);
}
