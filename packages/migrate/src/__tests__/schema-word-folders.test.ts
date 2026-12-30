// SPDX-License-Identifier: Apache-2.0
import { describe, it, expect } from 'vitest';
import { mkdtempSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { runMigration } from '../index.js';

/** The files after `migrate-to-packages`, and its report. */
async function migrated(files: Record<string, string>) {
  const root = mkdtempSync(join(tmpdir(), 'migrate-schema-word-'));
  for (const [path, text] of Object.entries(files)) {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), text);
  }
  const { report } = await runMigration({ projectRoot: root, dryRun: false, commitTtrlRemoval: false, verbose: false, wildcardThreshold: 3 });
  const after = Object.fromEntries(Object.keys(files).map((path) => [path, readFileSync(join(root, path), 'utf-8')]));
  return { after, report };
}

const entity = (name: string, more = '') => `model er\ndef entity ${name} { attributes: [def attribute id { type: int }] }\n${more}`;

describe('migrate-to-packages and a folder with the name of a schema', () => {
  it('leaves the files of `model/er/` as they are, writes no import of it and says so', async () => {
    const files = {
      'model/er/customer.ttrm': entity('customer'),
      'sales/orders.ttrm': entity('order', 'def relation r { from: er.entity.order, to: er.entity.customer }\n'),
    };
    const { after, report } = await migrated(files);
    expect(after['model/er/customer.ttrm']).toBe(files['model/er/customer.ttrm']);
    expect(after['sales/orders.ttrm']).toBe(`package sales\n${files['sales/orders.ttrm']}`);
    expect(report.packagesCreated).toEqual(['sales']);
    expect(report.packagesSkipped).toEqual(['model.er']);
    expect(report.importsInserted).toEqual([]);
  });

  it('still imports from a folder whose name is a package', async () => {
    const { after, report } = await migrated({
      'parties/customer.ttrm': entity('customer'),
      'sales/orders.ttrm': entity('order', 'def relation r { from: er.entity.order, to: er.entity.customer }\n'),
    });
    expect(after['sales/orders.ttrm']).toContain('import parties.er.entity.customer\n');
    expect(report.packagesSkipped).toEqual([]);
  });
});
