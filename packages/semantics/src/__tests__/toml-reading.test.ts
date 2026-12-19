// SPDX-License-Identifier: Apache-2.0
import { describe, it, expect } from 'vitest';
import { parseManifest, resolveManifest, resolvePackagesConfig } from '../manifest.js';
import { loadSqlConfig } from '../sql-config.js';

/** What the TOML library gives us from a `modeler.toml`. A library update must not change it unseen. */
describe('reading a modeler.toml', () => {
  const read = (toml: string) => parseManifest(toml) as unknown as Record<string, unknown>;
  const refusal = (toml: string) => {
    try {
      parseManifest(toml);
    } catch (e) {
      const { message, line, column } = e as { message: string; line?: number; column?: number };
      return { first: message.split('\n')[0], at: `${line}:${column}` };
    }
    throw new Error('read without an error');
  };

  it('keeps dates as dates and writes them back as they were', () => {
    const v = read('day = 2026-12-19\nat = 2026-12-19T20:15:00Z\nlocal = 2026-12-19T20:15:00\ntime = 20:15:00\n');
    expect(Object.values(v).every((d) => d instanceof Date)).toBe(true);
    expect(JSON.parse(JSON.stringify(v))).toEqual({
      day: '2026-12-19',
      at: '2026-12-19T20:15:00.000Z',
      local: '2026-12-19T20:15:00.000',
      time: '20:15:00.000',
    });
  });

  it('reads the largest safe integer and refuses the ones it would round', () => {
    expect(read('a = 9007199254740991\n').a).toBe(9007199254740991);
    expect(refusal('a = 9007199254740993\n')).toEqual({
      first: 'Invalid TOML document: integer value cannot be represented losslessly',
      at: '1:5',
    });
  });

  it('refuses a key and a table written twice, at the second one', () => {
    const twice = 'Invalid TOML document: trying to redefine an already defined table or value';
    expect(refusal('[project]\nname = "a"\nname = "b"\n')).toEqual({ first: twice, at: '3:1' });
    expect(refusal('[project]\nname = "a"\n[project]\nversion = "1"\n')).toEqual({ first: twice, at: '3:2' });
  });

  it.each([
    ['a word without quotes', '[lint]\nstrict = yes\n', '2:10'],
    ['the same with Windows line ends', '[lint]\r\nstrict = yes\r\n', '2:10'],
    ['no value', '[project]\nname =\n', '2:7'],
    ['a string that is never closed', '[project]\nname = "shop\nversion = "1"\n', '2:13'],
    ['an array that is never closed', '[schemas]\ndeclared = ["db", "er"\n[lint]\nstrict = true\n', '3:1'],
    ['text after a value', 'name = "a" "b"\n', '1:12'],
  ])('points at %s', (_what, toml, at) => {
    expect(refusal(toml)).toEqual({ first: expect.stringMatching(/^Invalid TOML document: \S/), at });
  });

  it('a table where a word belongs is reported, not thrown', () => {
    const m = parseManifest('[project]\nname = "shop"\n[packages.layout]\nx = 1\n');
    const { config, diagnostics } = resolvePackagesConfig(m.packages);
    expect(config.layout).toBe('flexible');
    expect(diagnostics.map((d) => d.field)).toEqual(['layout']);
    expect(resolveManifest(m, '/p')).toMatchObject({ name: 'shop', packages: { layout: 'flexible' } });
  });

  it('gives ordinary objects at every depth', () => {
    const v = read('[a.b]\nc = { d = 1 }\n[[rows]]\nx = 1\n') as {
      a: { b: { c: object } };
      rows: object[];
    };
    for (const o of [v, v.a, v.a.b, v.a.b.c, v.rows[0]]) expect(Object.getPrototypeOf(o)).toBe(Object.prototype);
  });

  it('a key named __proto__ stays a key', () => {
    const m = parseManifest('[schemas.__proto__]\ndatabase = "x"\n');
    expect(Object.keys(m.schemas ?? {})).toEqual(['__proto__']);
    expect(({} as Record<string, unknown>).database).toBeUndefined();
  });

  it('the [sql] block of a broken file falls back with one message', () => {
    expect(loadSqlConfig('[sql\n').diagnostics).toEqual([{ message: 'modeler.toml is not valid TOML' }]);
  });
});
