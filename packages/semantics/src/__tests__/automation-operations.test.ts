// SPDX-License-Identifier: Apache-2.0
import { describe, it, expect } from 'vitest';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { parseString } from '@tatrman/parser';
import { validateAutomationProject } from '../automation-validate.js';

// The TypeScript twin of Kotlin `AutomationOperationsSpec`, on the same project and the same cases.
const DIR = join(__dirname, '../../../kotlin/ttr-semantics/src/test/resources/automation/operations');
const text = (name: string): string => readFileSync(join(DIR, name), 'utf-8');

interface Case {
  name: string;
  file: string;
  replace: string;
  by: string;
  /** One more text of the model. */
  beside?: string;
  /** Code, message, and the severity where it is no error. */
  expect: [string, string, string?][];
}

const base: Record<string, string> = Object.fromEntries(['model', 'query', 'world'].map((n) => [n, text(`${n}.ttrm`)]));

function findings(files: Record<string, string>): { code: string; message: string; severity: string }[] {
  const docs = Object.entries(files).map(([name, source]) => {
    const r = parseString(source, `${name}.ttrm`);
    expect(r.errors).toEqual([]);
    return r.ast!;
  });
  const workflows = new Set(['release_order', 'my_orders', 'release_blocked_order']);
  const recipes = new Set(['release_stock_block']);
  return validateAutomationProject(docs, { workflows, recipes }).filter((d) => d.severity !== 'info');
}

describe('operations, LLM calls, lists, clients, deployments and grants', () => {
  it('has no finding on the project as written', () => {
    expect(findings(base)).toEqual([]);
  });
  it('has no finding on the release of a blocked order', () => {
    const hero = join(__dirname, '../../../kotlin/ttrp-graph/src/test/resources/fixtures/recipes/hero/hartland');
    const files = ['automation/operations', 'queries/order_block', 'worlds/hero'];
    expect(findings(Object.fromEntries(files.map((n) => [n, readFileSync(join(hero, `${n}.ttrm`), 'utf-8')])))).toEqual([]);
  });
  it('accepts a recipe by name, and says so, when the names of the recipes are not given', () => {
    const world = base.world!.replace('recipe: *', 'recipe: release_stock_block');
    const docs = Object.entries({ ...base, world }).map(([name, source]) => parseString(source, `${name}.ttrm`).ast!);
    const said = validateAutomationProject(docs).filter((d) => d.code === 'ttr/automation-recipe-precatalog');
    expect(said.map((d) => [d.severity, d.message])).toEqual([
      ['info', "grant: recipe 'release_stock_block' is not in the catalog yet (accepted by name)"],
    ]);
  });
  for (const c of JSON.parse(text('cases.json')) as Case[]) {
    it(c.name, () => {
      const parts = base[c.file]!.split(c.replace);
      expect(parts).toHaveLength(2);
      const got = findings({ ...base, [c.file]: parts.join(c.by), ...(c.beside ? { beside: c.beside } : {}) });
      expect(got.map((d) => [d.code, d.message])).toEqual(c.expect.map((e) => e.slice(0, 2)));
      c.expect.forEach((e, i) => { if (e[2]) expect(got[i]!.severity).toBe(e[2]); });
    });
  }
});
