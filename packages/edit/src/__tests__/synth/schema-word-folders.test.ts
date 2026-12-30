// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { parseManifest, resolveManifest } from '@tatrman/semantics';
import { applyWorkspaceEditToText } from '../../lint-fixes.js';
import { synthesize, type EditOp, type SynthContext } from '../../synth/index.js';
import { ModelIndex } from '../../synth/model-index.js';

/**
 * `model/er/` gives the package `model.er`, and a declaration with a schema's name in a later part is refused. So the
 * operations write no `package` line there and the short path, and the files find each other.
 */
const ctx = (files: Record<string, string>, required = false): SynthContext => ({
  rootUri: 'file:///snapshot', files: Object.fromEntries(Object.entries(files).map(([k, v]) => [`file:///snapshot/${k}`, v])),
  manifest: resolveManifest(parseManifest(`[bindings]\nrequired = ${required}`), '/snapshot'),
});
function steps(start: SynthContext, ...ops: [EditOp, Record<string, unknown>][]): Record<string, string> {
  let files = start.files;
  for (const [op, args] of ops) {
    const result = synthesize(op, args as never, { ...start, files });
    expect(result.ok, JSON.stringify(result)).toBe(true);
    if (!result.ok) throw new Error(result.message);
    files = { ...files, ...Object.fromEntries(result.touched.map((uri) => [uri, applyWorkspaceEditToText(files[uri] ?? '', result.edit, uri)])) };
  }
  // every path that a file writes leads somewhere
  const index = new ModelIndex({ ...start, files });
  expect(index.broken).toEqual([]);
  for (const [uri, text] of Object.entries(files)) {
    expect(text, uri).not.toMatch(/^package /m);
    expect(text, uri).not.toMatch(/model\.(er|db)\./);
  }
  return Object.fromEntries(Object.entries(files).map(([k, v]) => [k.slice('file:///snapshot/'.length), v]));
}
const leadsTo = (files: Record<string, string>, path: string) => new ModelIndex(ctx(files)).lookup(path)?.symbol.qname;

const table = 'model db schema dbo\ndef table customer { columns: [def column id { type: int }, def column name { type: text }], primaryKey: [id] }\n';

describe('a folder with the name of a schema', () => {
  it('the first entity, its terms and a second term', () => {
    const out = steps(ctx({}), ['insert-entity', { name: 'first', terms: { en: 'first entity' } }],
      ['add-term', { lang: 'en', term: 'the first', target: 'er.entity.first' }], ['insert-entity', { name: 'second' }]);
    expect(Object.keys(out).sort()).toEqual(['model/er/first.ttrm', 'model/lexicon/en/first.ttrm']);
    expect(out['model/er/first.ttrm'].startsWith('model er\n')).toBe(true);
    expect(out['model/er/first.ttrm']).toContain('def entity second');
    expect(out['model/lexicon/en/first.ttrm'].match(/for: er\.entity\.first/g)).toHaveLength(2);
    expect(leadsTo(out, 'er.entity.first')).toBe('model.er.er.entity.first');
  });

  it('an entity from a table, and an attribute more', () => {
    const out = steps(ctx({ 'model/db/tables.ttrm': table }, true),
      ['insert-entity', { name: 'customer', from: 'db.dbo.customer' }],
      ['add-attribute', { entity: 'er.entity.customer', name: 'title', type: 'text', column: 'db.dbo.table.customer.name' }]);
    const binding = out['model/binding/er2db.ttrm'];
    expect(binding.startsWith('model binding\n')).toBe(true);
    expect(binding).toContain('entity: er.entity.customer');
    expect(binding).toContain('attribute: er.entity.customer.id');
    expect(binding).toContain('attribute: er.entity.customer.title');
    expect(binding).toContain('table: db.dbo.table.customer');
    expect(binding).toContain('column: db.dbo.table.customer.name');
    const index = new ModelIndex(ctx(out));
    expect(index.lookup('er.entity.customer.title')?.symbol.qname).toBe('model.er.er.entity.customer.title');
    expect(index.lookup('db.dbo.table.customer.name')?.symbol.qname).toBe('model.db.db.dbo.table.customer.name');
  });

  it('a relation', () => {
    const er = 'model er\ndef entity a { attributes: [def attribute id { type: int }] }\ndef entity b { attributes: [def attribute id { type: int }] }\n';
    const out = steps(ctx({ 'model/er/a.ttrm': er }), ['add-relation', { from: 'er.entity.a', to: 'er.entity.b', kind: 'many-to-one' }]);
    expect(out['model/er/relations.ttrm']).toMatch(/from: er\.entity\.a,?\s+to: er\.entity\.b/);
  });

  it('refuses where the short path would name two', () => {
    const er = 'model er\ndef entity a {}\n';
    const files = ctx({ 'model/er/a.ttrm': er, 'other/er/a.ttrm': er });
    expect(synthesize('add-term', { lang: 'en', term: 'x', target: 'model.er.er.entity.a' }, files)).toMatchObject({ ok: false, code: 'ambiguous-reference' });
  });

  it('a declared package stays as it was', () => {
    const start = ctx({ 'model/er/a.ttrm': 'package shop\nmodel er\ndef entity a {}\n' });
    const result = synthesize('add-term', { lang: 'en', term: 'x', target: 'er.entity.a' }, start);
    expect(result.ok).toBe(true);
    if (result.ok) expect(JSON.stringify(result.edit)).toMatch(/package shop\\n\\nmodel lexicon locale en.*for: shop\.er\.entity\.a/);
  });
});
