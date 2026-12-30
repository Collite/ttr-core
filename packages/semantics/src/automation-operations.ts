// SPDX-License-Identifier: Apache-2.0
/**
 * Grammar 0.23 — the property contract of `def operation`, `def llm_call`, `def closed_list`, `def template_list` and
 * a world's `def client`: what each kind and mode needs, what it takes, the closed values and the references. Part of
 * `validateAutomationProject`; the twin of Kotlin `AutomationOperations.kt`, message for message.
 */
import type { AutoBody, AutoEntry, AutoValue, AutomationDef, SourceLocation } from '@tatrman/parser';

type Id = Extract<AutoValue, { kind: 'id' }>;

/** What the project declares, by name. */
export interface OperationIndex {
  readonly queries: ReadonlySet<string>;
  readonly clients: ReadonlySet<string>;
  /** Each `def schema` with its columns. */
  readonly schemas: ReadonlyMap<string, ReadonlySet<string>>;
  readonly autos: ReadonlyMap<string, ReadonlyMap<string, AutomationDef>>;
  has(kind: string, name: string): boolean;
}

/** The validator's shared checks and its report. */
export interface OperationReport {
  report(code: string, message: string, source: SourceLocation, severity?: 'error' | 'warning' | 'info'): void;
  missing(what: string, key: string, source: SourceLocation): void;
  shape(what: string, key: string, expected: string, v: AutoValue): void;
  enumId(what: string, key: string, v: AutoValue, allowed: ReadonlySet<string>): void;
  bool(what: string, key: string, v: AutoValue): void;
  positiveDuration(what: string, key: string, v: AutoValue): void;
  schemaRef(what: string, key: string, v: Id): void;
  roleRef(what: string, key: string, v: AutoValue): void;
  unknownRef(what: string, key: string, kind: string, name: string, source: SourceLocation): void;
  unknownKey(what: string, key: string, source: SourceLocation): void;
}

const INVALID = 'ttr/automation-invalid-value';
const MISPLACED = 'ttr/automation-misplaced-property';
const UNKNOWN = 'ttr/automation-unknown-column';
const RETURNS_SHAPE = '`{ <code>: done, <code>: refused "<reason>" }`';
const ADDRESSES_SHAPE = 'a list of http(s) addresses without a user, a query or a fragment';

const POLL = ['status', 'poll_every'];
const CALLBACK = ['completion_token', 'completion_client'];
const ASYNC = ['mode', 'accepted', 'reference', 'completion', 'completion_timeout', ...POLL, ...CALLBACK];
const COMMON = ['kind', 'write', 'request', 'response', 'timeout', 'retry'];

/** What each kind takes beside COMMON. */
const KINDS = new Map<string, ReadonlySet<string>>([
  ['procedure', new Set(['connection', 'procedure', 'idempotency', 'returns', 'on_error', 'code', ...ASYNC])],
  ['query', new Set(['query'])],
  ['golem', new Set(['agent', 'question'])],
  ['llm', new Set(['llm_call'])],
  ['http', new Set(['method', 'url', 'headers', 'body', 'credential', 'idempotency', 'returns', ...ASYNC])],
]);
const KIND_NAMES = new Set(KINDS.keys());
export const OPERATION_KEYS: ReadonlySet<string> = new Set([...COMMON, ...[...KINDS.values()].flatMap((k) => [...k])]);
export const LLM_CALL_KEYS: ReadonlySet<string> = new Set(['model', 'prompt', 'params', 'returns', 'timeout', 'retry']);

const MESSAGE = ['callback_message', 'correlate_by'];
const CLIENT_CALLBACK = ['callback_format', 'callback_addresses', 'callback_credential', ...MESSAGE];
export const CLIENT_KEYS: ReadonlySet<string> = new Set([
  'keycloak_client', 'delivery', 'may_impersonate', 'user_roles', ...CLIENT_CALLBACK,
]);

const ON_ERROR = new Set(['not_confirmed', 'refused']);
const CALL_MODES = new Set(['sync', 'async']);
const COMPLETIONS = new Set(['callback', 'poll']);
const METHODS = new Set(['get', 'post', 'put', 'patch', 'delete']);
const DELIVERIES = new Set(['poll', 'callback']);
const FORMATS = new Set(['webhook', 'camunda7_message']);
const CORRELATIONS = new Set(['process_instance', 'business_key']);
const VALUE_TYPES = new Set(['text', 'int', 'decimal', 'date', 'timestamp', 'bool']);
// A template's parameter is a plain value, never free text and no item of a closed list.
const TEMPLATE_PARAMETER_TYPES = new Set(['int', 'decimal', 'date', 'timestamp', 'bool']);
const QUALIFIED = /^[^\s.]+\.[^\s.]+$/;
const STATUS = /^[1-5][0-9][0-9]$/;
const IDENTIFIER = /^[\p{L}_][\p{L}\p{N}_]*$/u;
const PLACEHOLDER = /\{([\p{L}_][\p{L}\p{N}_]*)\}/gu;
const ADDRESS = /^https?:\/\/[^\s/?#@]+(\/[^\s?#]*)?$/;

function entry(body: { entries: AutoEntry[] }, key: string): AutoValue | undefined {
  for (let i = body.entries.length - 1; i >= 0; i--) if (body.entries[i]!.key === key) return body.entries[i]!.value;
  return undefined;
}

/** `block_in`, also written `schema.block_in`. */
export function schemaName(v: Id): string {
  return v.parts.length === 2 && v.parts[0] === 'schema' ? v.parts[1]! : v.path;
}

function idOf(v: AutoValue | undefined): string | undefined {
  return v?.kind === 'id' ? v.path : undefined;
}

function textOf(v: AutoValue): string | undefined {
  return v.kind === 'string' || v.kind === 'tripleString' ? v.value : undefined;
}

function isText(v: AutoValue): boolean {
  return (textOf(v) ?? '').trim() !== '';
}

function isTrue(v: AutoValue | undefined): boolean {
  return v?.kind === 'bool' && v.value;
}

function codeOf(v: AutoValue): string | undefined {
  return v.kind === 'number' ? String(v.value) : textOf(v);
}

function without(name: string, prefix: string): string {
  return name.startsWith(prefix) ? name.slice(prefix.length) : name;
}

export class AutomationOperations {
  constructor(
    private readonly ix: OperationIndex,
    private readonly ctx: OperationReport,
  ) {}

  operation(def: AutomationDef, what: string): void {
    const kind = this.closed(what, def, 'kind', KIND_NAMES, def.source);
    for (const key of ['request', 'response']) {
      const v = entry(def, key);
      if (v) this.schema(what, key, v);
      // Without `response` an agent answers its words.
      else if (key !== 'response' || kind !== 'golem') this.ctx.missing(what, key, def.source);
    }
    this.callDefaults(what, def);
    const write = entry(def, 'write');
    if (write) this.ctx.bool(what, 'write', write);
    if (kind === undefined) return;
    const takes = KINDS.get(kind)!;
    for (const e of def.entries) {
      if (OPERATION_KEYS.has(e.key) && !COMMON.includes(e.key) && !takes.has(e.key)) {
        this.ctx.report(MISPLACED, `${what}: a \`${kind}\` operation takes no \`${e.key}:\``, e.source);
      }
    }
    if (kind === 'query') {
      this.reference(what, def, 'query', def.source, (n) => (this.ix.queries.has(n.split('.').pop()!) ? undefined : 'query'));
    } else if (kind === 'llm') {
      this.reference(what, def, 'llm_call', def.source, (n) =>
        this.ix.has('llm_call', without(n, 'llm_call.')) ? undefined : 'llm_call',
      );
      this.parameters(what, def);
    } else if (kind === 'golem') this.golem(def, what);
    else if (kind === 'procedure') this.procedure(def, what);
    else if (kind === 'http') this.http(def, what);
    if (kind === 'procedure' || kind === 'http') {
      if (!write) this.ctx.missing(what, 'write', def.source);
      this.outcome(def, what, kind);
      this.named(what, kind, 'idempotency', def, 'request', 'none');
      this.named(what, kind, 'code', def, 'response', 'return');
    } else if (write && isTrue(write)) {
      this.ctx.report(INVALID, `${what}: a \`${kind}\` operation is a read, \`write:\` cannot be true`, write.source);
    }
  }

  /** Which agent is asked, and what; each `{slot}` of the question is a column of the request. */
  private golem(def: AutomationDef, what: string): void {
    for (const key of ['agent', 'question']) {
      const v = entry(def, key);
      if (!v) {
        const message = `${what}: without \`${key}:\` the service refuses a workflow that calls it`;
        this.ctx.report('ttr/automation-golem-incomplete', message, def.source, 'warning');
      } else if (!isText(v)) this.ctx.shape(what, key, 'a text', v);
    }
    const question = entry(def, 'question');
    const text = question && textOf(question);
    const asked = this.columns(def, 'request');
    if (!question || text === undefined || !asked) return;
    for (const slot of new Set([...text.matchAll(PLACEHOLDER)].map((m) => m[1]!))) {
      if (asked.has(slot)) continue;
      const message = `${what}: the question has a slot '{${slot}}', which is no column of its request schema`;
      this.ctx.report(UNKNOWN, message, question.source);
    }
  }

  private procedure(def: AutomationDef, what: string): void {
    this.name(what, def, 'connection', 'a connection name', def.source);
    const v = entry(def, 'procedure');
    const text = v && textOf(v);
    if (!v) this.ctx.missing(what, 'procedure', def.source);
    else if (text === undefined) this.ctx.shape(what, 'procedure', 'a name of two parts in quotes, `"<schema>.<name>"`', v);
    else if (!QUALIFIED.test(text)) this.ctx.shape(what, 'procedure', 'a name of two parts, `<schema>.<name>`', v);
    const onError = entry(def, 'on_error');
    if (onError) this.ctx.enumId(what, 'on_error', onError, ON_ERROR);
    const code = entry(def, 'code');
    if (code) this.word(what, 'code', '`return` or the name of an output parameter', code);
    if (entry(def, 'returns') && !code) this.ctx.missing(what, 'code', def.source);
  }

  private http(def: AutomationDef, what: string): void {
    this.closed(what, def, 'method', METHODS, def.source);
    this.text(what, def, 'url', def.source);
    const headers = entry(def, 'headers');
    if (headers?.kind === 'autoObject') {
      this.once(what, 'headers', headers.entries);
      for (const e of headers.entries) {
        if (textOf(e.value) === undefined) this.ctx.shape(what, `headers.${e.key}`, 'a text', e.value);
      }
    } else if (headers) this.ctx.shape(what, 'headers', 'an object of texts', headers);
    const body = entry(def, 'body');
    if (body) this.schema(what, 'body', body);
    const credential = entry(def, 'credential');
    if (credential && credential.kind !== 'id') this.ctx.shape(what, 'credential', 'a connection name', credential);
  }

  /** The columns of the operation's [schema]; undefined when it names none, which is reported already. */
  private columns(def: AutomationDef, schema: 'request' | 'response'): ReadonlySet<string> | undefined {
    const v = entry(def, schema);
    return v?.kind === 'id' ? this.ix.schemas.get(schemaName(v)) : undefined;
  }

  /**
   * `<key>: <name>` names a column of the operation's [schema], or is [word]. Of an `http` operation a name in quotes is
   * a header, which no schema knows.
   */
  private named(
    what: string, kind: string, key: string, def: AutomationDef, schema: 'request' | 'response', word?: string,
  ): void {
    const v = entry(def, key);
    if (!v) return;
    const columns = this.columns(def, schema);
    const name = idOf(v) ?? textOf(v);
    if (!name?.trim() || !columns || name === word || columns.has(name)) return;
    if (kind === 'http' && v.kind !== 'id' && schema === 'request') return;
    this.ctx.report(UNKNOWN, `${what}: \`${key}:\` names '${name}', which is no column of its ${schema} schema`, v.source);
  }

  /** Every parameter of the LLM call is a column of the operation's request. */
  private parameters(what: string, def: AutomationDef): void {
    const v = entry(def, 'llm_call');
    const asked = this.columns(def, 'request');
    const name = idOf(v);
    if (!v || !asked || name === undefined) return;
    const call = this.ix.autos.get('llm_call')?.get(without(name, 'llm_call.'));
    const params = call && entry(call, 'params');
    if (params?.kind !== 'autoObject') return;
    for (const p of params.entries) {
      if (asked.has(p.key)) continue;
      this.ctx.report(
        UNKNOWN,
        `${what}: llm_call '${call!.name}' takes '${p.key}', which is no column of its request schema`,
        v.source,
      );
    }
  }

  /** What a write answers: the idempotency key, the codes and, for `mode: async`, how the outcome comes. */
  private outcome(def: AutomationDef, what: string, kind: string): void {
    const idempotency = entry(def, 'idempotency');
    if (idempotency) this.word(what, 'idempotency', '`none` or the parameter that takes the key', idempotency);
    const final = this.returns(what, def, kind);
    if (!entry(def, 'returns') && isTrue(entry(def, 'write'))) this.ctx.missing(what, 'returns', def.source);
    const mode = entry(def, 'mode') ? this.closed(what, def, 'mode', CALL_MODES, def.source) : 'sync';
    if (mode === 'sync') this.belongs(what, def, ASYNC.filter((k) => k !== 'mode'), 'mode: async');
    if (mode !== 'async') return;
    const accepted = entry(def, 'accepted');
    if (!accepted) this.ctx.missing(what, 'accepted', def.source);
    else if (accepted.kind === 'autoList') {
      if (accepted.items.length === 0) this.ctx.shape(what, 'accepted', 'a list of codes', accepted);
      for (const item of accepted.items) {
        const code = codeOf(item);
        if (code === undefined) this.ctx.shape(what, 'accepted', 'a list of codes', item);
        else if (final.has(code)) {
          this.ctx.report(INVALID, `${what}: '${code}' is in \`accepted:\` and in \`returns:\``, item.source);
        }
      }
    } else this.ctx.shape(what, 'accepted', 'a list of codes', accepted);
    this.name(what, def, 'reference', 'a field of the first answer', def.source);
    this.named(what, kind, 'reference', def, 'response');
    this.interval(what, def, 'completion_timeout', def.source);
    const completion = this.closed(what, def, 'completion', COMPLETIONS, def.source);
    if (completion === 'callback') {
      this.belongs(what, def, POLL, 'completion: poll');
      this.name(what, def, 'completion_token', 'the parameter that takes the address to report to', def.source);
      this.named(what, kind, 'completion_token', def, 'request');
      if (entry(def, 'completion_client')) {
        this.reference(what, def, 'completion_client', def.source, (n) =>
          this.ix.clients.has(without(n, 'client.')) ? undefined : 'client',
        );
      }
    } else if (completion === 'poll') {
      this.belongs(what, def, CALLBACK, 'completion: callback');
      this.status(what, def);
      this.interval(what, def, 'poll_every', def.source);
    }
  }

  /** `status:` names a read that answers at once. */
  private status(what: string, def: AutomationDef): void {
    this.reference(what, def, 'status', def.source, (n) => {
      const target = this.ix.autos.get('operation')?.get(without(n, 'operation.'));
      if (!target) return 'operation';
      if (isTrue(entry(target, 'write')) || idOf(entry(target, 'mode')) === 'async') {
        this.ctx.report(INVALID, `${what}: status '${target.name}' is no synchronous read`, entry(def, 'status')!.source);
      }
      return undefined;
    });
  }

  /** `returns: { 0: done, 1: refused "why" }`; the codes it maps. */
  private returns(what: string, body: AutoBody, kind: string): Set<string> {
    const v = entry(body, 'returns');
    if (!v) return new Set();
    if (v.kind !== 'autoObject' || v.entries.length === 0) {
      this.ctx.shape(what, 'returns', RETURNS_SHAPE, v);
      return new Set();
    }
    this.once(what, 'returns', v.entries);
    for (const e of v.entries) {
      const ok =
        idOf(e.value) === 'done' ||
        (e.value.kind === 'tagged' && e.value.tag === 'refused' && e.value.value.trim() !== '');
      if (!ok) this.ctx.shape(what, `returns.${e.key}`, '`done` or `refused "<reason>"`', e.value);
      if (kind === 'http' && !STATUS.test(e.key)) {
        this.ctx.report(INVALID, `${what}: returns.${e.key} is no HTTP status`, e.source);
      }
    }
    return new Set(v.entries.map((e) => e.key));
  }

  llmCall(def: AutomationDef, what: string): void {
    this.text(what, def, 'model', def.source);
    this.text(what, def, 'prompt', def.source);
    const params = entry(def, 'params');
    if (params) this.params(what, params, VALUE_TYPES);
    this.placeholders(what, def);
    const returns = entry(def, 'returns');
    if (!returns) this.ctx.missing(what, 'returns', def.source);
    else {
      const rows = returns.kind === 'call' && returns.name === 'rows';
      const fields = returns.kind === 'autoObject' || rows ? (returns as { entries: AutoEntry[] }).entries : [];
      if (fields.length === 0) {
        this.ctx.shape(what, 'returns', '`{ <field>: <class> }` or `rows { <field>: <class> }`', returns);
      } else {
        this.once(what, 'returns', fields);
        for (const f of fields) this.returnField(what, f);
      }
    }
    this.callDefaults(what, def);
  }

  /** Every `{name}` of the prompt is one of `params:`. */
  private placeholders(what: string, def: AutomationDef): void {
    const prompt = entry(def, 'prompt');
    const params = entry(def, 'params');
    const text = prompt && textOf(prompt);
    if (!text || (params && params.kind !== 'autoObject')) return;
    const known = new Set(params?.kind === 'autoObject' ? params.entries.map((e) => e.key) : []);
    for (const name of new Set([...text.matchAll(PLACEHOLDER)].map((m) => m[1]!))) {
      if (!known.has(name)) {
        this.ctx.report(UNKNOWN, `${what}: the prompt reads '{${name}}', which is no parameter`, prompt!.source);
      }
    }
  }

  private returnField(what: string, f: AutoEntry): void {
    const key = `returns.${f.key}`;
    const v = f.value;
    if (idOf(v) === 'free_text') return;
    if (v.kind === 'id' && v.parts.length === 2 && (v.parts[0] === 'closed_list' || v.parts[0] === 'template_list')) {
      if (!this.ix.has(v.parts[0], v.parts[1]!)) this.ctx.unknownRef(what, key, v.parts[0], v.parts[1]!, v.source);
    } else this.ctx.shape(what, key, '`closed_list.<name>`, `template_list.<name>` or `free_text`', v);
  }

  /** A closed or a template list: every item written out, each an identifier with a description. */
  list(def: AutomationDef, what: string): void {
    const items = entry(def, 'items');
    if (!items) {
      this.ctx.missing(what, 'items', def.source);
      return;
    }
    if (items.kind !== 'autoObject' || items.entries.length === 0) {
      this.ctx.shape(what, 'items', '`{ <item>: { description: "…" } }` with at least one item', items);
      return;
    }
    this.once(what, 'items', items.entries);
    for (const item of items.entries) {
      if (item.key === 'unknown') {
        this.ctx.report(INVALID, `${what}: \`unknown\` is always a member and never written`, item.source);
      } else if (!IDENTIFIER.test(item.key)) {
        this.ctx.report(INVALID, `${what}: \`items.${item.key}:\` must be named by an identifier`, item.source);
      }
      const value = item.value;
      if (value.kind !== 'autoObject') {
        this.ctx.shape(what, `items.${item.key}`, '`{ description: "…" }`', value);
        continue;
      }
      const at = `${what} item '${item.key}'`;
      this.once(at, undefined, value.entries);
      this.text(at, value, 'description', item.source);
      for (const e of value.entries) {
        if (e.key === 'description') continue;
        if (e.key !== 'params') this.ctx.unknownKey(at, e.key, e.source);
        else if (def.kind === 'template_list') this.params(at, e.value, TEMPLATE_PARAMETER_TYPES);
        else this.ctx.report(MISPLACED, `${at}: an item of a closed list takes no \`params:\``, e.source);
      }
    }
  }

  client(m: AutoBody & { name: string; source: SourceLocation }): void {
    const what = `client '${m.name}'`;
    this.text(what, m, 'keycloak_client', m.source);
    const delivery = this.closed(what, m, 'delivery', DELIVERIES, m.source);
    if (delivery === 'poll') this.belongs(what, m, CLIENT_CALLBACK, 'delivery: callback');
    else if (delivery === 'callback') this.clientCallback(what, m, m.source);
    const impersonate = entry(m, 'may_impersonate');
    if (impersonate) this.ctx.bool(what, 'may_impersonate', impersonate);
    const roles = entry(m, 'user_roles');
    if (roles?.kind === 'autoList' && roles.items.length > 0) {
      for (const role of roles.items) this.ctx.roleRef(what, 'user_roles', role);
    } else if (roles) this.ctx.shape(what, 'user_roles', 'a list of roles', roles);
    if (isTrue(impersonate) && !roles) {
      const message = `${what}: \`may_impersonate: true\` without \`user_roles:\` admits no user`;
      this.ctx.report('ttr/automation-no-user-admitted', message, m.source, 'warning');
    }
  }

  private clientCallback(what: string, body: AutoBody, at: SourceLocation): void {
    const format = this.closed(what, body, 'callback_format', FORMATS, at);
    if (format === 'webhook') this.belongs(what, body, MESSAGE, 'callback_format: camunda7_message');
    else if (format === 'camunda7_message') {
      this.text(what, body, 'callback_message', at);
      this.closed(what, body, 'correlate_by', CORRELATIONS, at);
    }
    const addresses = entry(body, 'callback_addresses');
    if (!addresses) this.ctx.missing(what, 'callback_addresses', at);
    else if (addresses.kind === 'autoList' && addresses.items.length > 0) {
      for (const item of addresses.items) {
        if (!ADDRESS.test(textOf(item) ?? '')) this.ctx.shape(what, 'callback_addresses', ADDRESSES_SHAPE, item);
      }
    } else this.ctx.shape(what, 'callback_addresses', ADDRESSES_SHAPE, addresses);
    const credential = entry(body, 'callback_credential');
    if (credential && credential.kind !== 'id') {
      this.ctx.shape(what, 'callback_credential', 'a connection name', credential);
    }
  }

  // ----- shared -----

  private callDefaults(what: string, body: AutoBody): void {
    const timeout = entry(body, 'timeout');
    if (timeout) this.ctx.positiveDuration(what, 'timeout', timeout);
    const retry = entry(body, 'retry');
    if (retry && idOf(retry) !== 'none' && !(retry.kind === 'number' && retry.value >= 1 && Number.isInteger(retry.value))) {
      this.ctx.shape(what, 'retry', '`none` or a number of sends', retry);
    }
  }

  /** A required value of a closed set; undefined when it is absent or outside (reported). */
  private closed(what: string, body: AutoBody, key: string, allowed: ReadonlySet<string>, at: SourceLocation): string | undefined {
    const v = entry(body, key);
    if (!v) {
      this.ctx.missing(what, key, at);
      return undefined;
    }
    this.ctx.enumId(what, key, v, allowed);
    const id = idOf(v);
    return id !== undefined && allowed.has(id) ? id : undefined;
  }

  /** A required reference: [unresolved] answers what kind the name is none of, or undefined when it resolves. */
  private reference(
    what: string,
    body: AutoBody,
    key: string,
    at: SourceLocation,
    unresolved: (name: string) => string | undefined,
  ): void {
    const v = entry(body, key);
    if (!v) this.ctx.missing(what, key, at);
    else if (v.kind === 'id') {
      const kind = unresolved(v.path);
      if (kind !== undefined) this.ctx.unknownRef(what, key, kind, v.path, v.source);
    } else this.ctx.shape(what, key, 'a name', v);
  }

  private schema(what: string, key: string, v: AutoValue): void {
    if (v.kind === 'id') this.ctx.schemaRef(what, key, v);
    else this.ctx.shape(what, key, 'a `def schema` name', v);
  }

  /** A required text that is not blank. */
  private text(what: string, body: { entries: AutoEntry[] }, key: string, at: SourceLocation): void {
    const v = entry(body, key);
    if (!v) this.ctx.missing(what, key, at);
    else if (!isText(v)) this.ctx.shape(what, key, 'a text', v);
  }

  /** A required name, bare or in quotes. */
  private name(what: string, body: AutoBody, key: string, expected: string, at: SourceLocation): void {
    const v = entry(body, key);
    if (!v) this.ctx.missing(what, key, at);
    else this.word(what, key, expected, v);
  }

  private word(what: string, key: string, expected: string, v: AutoValue): void {
    if (v.kind !== 'id' && !isText(v)) this.ctx.shape(what, key, expected, v);
  }

  private interval(what: string, body: AutoBody, key: string, at: SourceLocation): void {
    const v = entry(body, key);
    if (!v) this.ctx.missing(what, key, at);
    else this.ctx.positiveDuration(what, key, v);
  }

  private params(what: string, v: AutoValue, types: ReadonlySet<string>): void {
    if (v.kind !== 'autoObject') {
      this.ctx.shape(what, 'params', '`{ <name>: <type> }`', v);
      return;
    }
    this.once(what, 'params', v.entries);
    for (const e of v.entries) this.ctx.enumId(what, `params.${e.key}`, e.value, types);
  }

  private belongs(what: string, body: AutoBody, keys: readonly string[], owner: string): void {
    for (const e of body.entries) {
      if (keys.includes(e.key)) {
        this.ctx.report(MISPLACED, `${what}: \`${e.key}:\` belongs to \`${owner}\``, e.source);
      }
    }
  }

  /** One error per key of a map that is written again: the last would win silently. */
  once(what: string, path: string | undefined, entries: readonly AutoEntry[]): void {
    const seen = new Set<string>();
    for (const e of entries) {
      const key = path === undefined ? e.key : `${path}.${e.key}`;
      if (seen.has(e.key)) this.ctx.report('ttr/automation-duplicate-property', `${what}: \`${key}:\` is written twice`, e.source);
      seen.add(e.key);
    }
  }
}
