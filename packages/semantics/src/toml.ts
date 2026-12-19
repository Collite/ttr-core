// SPDX-License-Identifier: Apache-2.0
import { parse } from 'smol-toml';

/**
 * Parse a TOML document into ordinary objects.
 *
 * The library returns tables without a prototype. Such a table cannot be put into a message or used
 * as a key: `${table}` throws. A table where a word belongs must be reported to the user, not thrown.
 */
export function parseToml(content: string): Record<string, unknown> {
  const document = parse(content) as Record<string, unknown>;
  const open: unknown[] = [document];
  while (open.length > 0) {
    const value = open.pop();
    if (typeof value !== 'object' || value === null) continue;
    if (Object.getPrototypeOf(value) === null) Object.setPrototypeOf(value, Object.prototype);
    open.push(...Object.values(value));
  }
  return document;
}
