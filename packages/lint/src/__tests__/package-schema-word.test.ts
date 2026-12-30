// SPDX-License-Identifier: Apache-2.0
import { describe, it, expect } from 'vitest';
import { DiagnosticCode } from '@tatrman/parser';
import { applyWorkspaceEditToText } from '@tatrman/edit';
import { parseString } from '@tatrman/parser';
import { collectAllReferences } from '@tatrman/semantics';
import { collectSafeFixes } from '../fix.js';
import { ruleForCode } from '../registry.js';
import type { DocumentRuleContext } from '../rule.js';
import { buildProject, lintOne } from './helpers.js';

const ROOT = '/proj';
const ENTITY = 'def entity X { attributes: [def attribute id { type: int }] }';

function found(pkg: string) {
  const uri = `/proj/${pkg.split('.').join('/')}/x.ttrm`;
  const src = `package ${pkg}\nmodel er\n${ENTITY}`;
  return lintOne(uri, src, { projectRoot: ROOT, packages: { layout: 'flexible' } }).filter(
    (d) => d.code === DiagnosticCode.PackageSchemaWord,
  );
}

describe('package-schema-word', () => {
  it.each([
    ['shop.db', 'db'],
    ['shop.er.model', 'er'],
    ['shop.sales.world', 'world'],
    ['shop.DB', 'DB'],
  ])('%s: a later part is the name of a schema', (pkg, word) => {
    const d = found(pkg);
    expect(d).toHaveLength(1);
    expect(d[0].severity).toBe('error');
    expect(d[0].source.line).toBe(1);
    expect(d[0].message).toBe(
      `The part '${word}' of the package '${pkg}' is the name of a schema, so a path with this package in front is read as another name; give that part another name`,
    );
  });

  it.each(['shop', 'db.shop', 'shop.database', 'shop.automation', 'shop.cn'])('%s is a package like any other', (pkg) => {
    expect(found(pkg)).toEqual([]);
  });

});

/** What the fix of the rule for `code` writes over `src` in the folder `dir`; `src` itself when it offers nothing. */
function fixed(dir: string, src: string, code: DiagnosticCode): string {
  const uri = `${ROOT}/${dir}/x.ttrm`;
  const { deps } = buildProject([{ uri, src }], ROOT, { packages: { layout: 'flexible' } });
  const ast = parseString(src, uri).ast!;
  const ctx: DocumentRuleContext = { scope: 'document', uri, ast, text: src, refs: collectAllReferences(ast), ...deps, report: () => {} };
  const found = lintOne(uri, src, { projectRoot: ROOT, packages: { layout: 'flexible' } }).filter((d) => d.code === code);
  expect(found).toHaveLength(1);
  const edit = ruleForCode(code)!.fix!.build(ctx, found[0]);
  const safe = collectSafeFixes(found, ctx);
  if (!edit.documentChanges?.length) expect(safe.applied).toEqual([]);
  return applyWorkspaceEditToText(src, edit, uri);
}

describe('the fixes never write a package that this rule refuses', () => {
  const src = `model er\n${ENTITY}`;

  it('a file without a declaration gets the name of its folder, and in a folder with a schema\'s name none is missing', () => {
    expect(fixed('shop/sales', src, DiagnosticCode.MissingPackageDeclaration)).toBe(`package shop.sales\n\n${src}`);
    for (const dir of ['model/er', 'model/db', 'shop/er/model']) {
      const said = lintOne(`${ROOT}/${dir}/x.ttrm`, src, { projectRoot: ROOT, packages: { layout: 'flexible' } });
      expect(said.map((d) => d.code)).not.toContain(DiagnosticCode.MissingPackageDeclaration);
    }
  });

  it('a right declaration in such a folder is not rewritten to it', () => {
    const leaf = `package model.sales\n${src}`, prefix = `package hartland\n${src}`;
    expect(fixed('model/orders', leaf, DiagnosticCode.PackageDeclarationMismatch)).toBe(`package model.orders\n${src}`);
    expect(fixed('model/er', leaf, DiagnosticCode.PackageDeclarationMismatch)).toBe(leaf);
    expect(fixed('shop/orders', prefix, DiagnosticCode.PackagePrefixDivergence)).toBe(`package shop.orders\n${src}`);
    expect(fixed('model/er', prefix, DiagnosticCode.PackagePrefixDivergence)).toBe(prefix);
  });
});
