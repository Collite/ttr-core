// SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import { createHash } from 'node:crypto';
import assert from 'node:assert/strict';
import { readFileSync, mkdtempSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { resolve, dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { deriveMetadata, readGrammar } from '../scripts/canonical-metadata.mjs';
import {
  generatedFiles,
  generateCanonicalSchemas,
} from '../scripts/generate-canonical-schemas.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const source = readFileSync(join(root, 'src/TTR.g4'), 'utf8');
const metadata = deriveMetadata(source);
const files = generatedFiles(source);
const hashes = (values) =>
  Object.fromEntries(
    Object.entries(values).map(([name, bytes]) => [
      name,
      createHash('sha256').update(bytes).digest('hex'),
    ])
  );

test('exact grammar vocabulary includes all 62 top-level kinds and 8 distinct nested-only kinds', () => {
  assert.equal(metadata.kinds.length, 62);
  assert.equal(new Set(metadata.kinds.map((k) => k.kind)).size, 62);
  for (const kind of [
    'domain',
    'map',
    'er2db_entity',
    'md2er_dimension',
    'md2er_cubelet',
    'subkind',
    'variant',
    'cn2db_concept',
    'term',
    'pattern',
    'example',
    'operation',
    'llm_call',
    'closed_list',
    'template_list',
  ])
    assert.ok(
      metadata.kinds.some((k) => k.kind === kind),
      kind
    );
  for (const kind of [
    'engine',
    'executor',
    'storage',
    'identity',
    'grant',
    'deployment',
    'process',
    'step',
  ]) {
    assert.ok(
      metadata.nestedKinds.some((k) => k.kind === kind),
      kind
    );
    assert.ok(!metadata.kinds.some((k) => k.kind === kind), kind);
  }
});

test('definition keyword alternatives and token literals retain every alias in both schemas', () => {
  const amended =
    source.replace(/SUBKIND\s*\|\s*VARIANT/, 'SUBKIND | VARIANT | FUTURE_ALIAS') +
    "\nFUTURE_ALIAS: 'future_alias' | 'other_alias';\n";
  assert.notEqual(amended, source);
  const next = deriveMetadata(amended);
  const outputs = generatedFiles(amended);
  const model = JSON.parse(outputs['model-yaml.schema.json']);
  const profile = JSON.parse(outputs['profile.schema.json']);
  for (const kind of ['subkind', 'variant', 'future_alias', 'other_alias']) {
    assert.deepEqual(
      next.kinds.find((entry) => entry.kind === kind),
      { kind, body: 'cnBody' }
    );
    assert.equal(model.$defs[`def_${kind}`].properties.kind.const, kind);
    assert.ok(JSON.stringify(profile).includes(`"const":"${kind}"`), kind);
  }
});

test('body metadata derives literal property keys, distinct contexts and grammar-only free-form entries', () => {
  const props = (body) => metadata.bodies[body].properties.map((p) => p.key);
  assert.ok(props('indexDef').includes('columns'));
  assert.ok(!props('indexDef').includes('columnNames'));
  assert.ok(props('mdDomainDef').includes('publish'));
  assert.ok(props('md2erDimensionDef').includes('dimension'));
  assert.deepEqual(props('parameterInline'), [
    'name',
    'type',
    'label',
    'direction',
    'defaultValue',
    'binds',
  ]);
  assert.equal(metadata.bodies.entityDef.freeForm.length, 0);
  assert.equal(metadata.bodies.autoBody.freeForm[0].value, 'autoValue');
  assert.equal(metadata.bodies.cnBody.freeForm[0].key, 'cnKey');
  assert.equal(metadata.bodies.engineDef.freeForm[0].value, 'value');
  assert.equal(metadata.bodies.worldDef.members.find((m) => m.kind === 'grant').named, false);
});

test('nested definition aliases cannot silently disappear', () => {
  const amended = source.replace(/(ENGINE\s*:\s*'engine')/, "$1 | 'engine_alias'");
  assert.notEqual(amended, source);
  assert.throws(() => generatedFiles(amended), /Unhandled nested definition alias/);
});

test('identifiers follow lexer keywords and cnKey compatibility rather than accepting arbitrary strings', () => {
  const id = new RegExp(metadata.identifiers.id);
  for (const value of ['Customer', 'er.entity.Customer.code', 'Číslo', 'skipSecurity'])
    assert.ok(id.test(value), value);
  for (const value of ['two words', 'text', 'x.text', 'x.true', 'x..y', 'a-b', '0.21'])
    assert.ok(!id.test(value), value);
  const cn = new RegExp(metadata.identifiers.cnKey);
  for (const value of [
    'custom',
    'hierarchy',
    'binds',
    'defaultValue',
    'skipSecurity',
    'indexSecurity',
  ])
    assert.ok(cn.test(value), value);
  for (const value of ['grounds', 'type', 'from', 'a.b']) assert.ok(!cn.test(value), value);
});

test('comments and quoted comment tokens do not change rule discovery', () => {
  const amended = source.replace(
    'queryProperty ',
    '/* inventedProperty : FAKE propSep? missing; */\nqueryProperty '
  );
  assert.deepEqual(hashes(generatedFiles(amended)), hashes(files));
  assert.ok(readGrammar(source).rules.LINE_COMMENT.includes("'//'"));
});

test('reached new unsupported kind/value shapes fail instead of emitting a catch-all', () => {
  const future =
    source.replace(
      '  : PROJECT        id  projectDef',
      '  : FUTURE_KIND id futureDef\n  | PROJECT        id  projectDef'
    ) +
    "\nFUTURE_KIND: 'future_kind';\nfutureDef : LBRACE (futureProperty COMMA?)* RBRACE;\nfutureProperty : FUTURE_KIND propSep? futureValue;\nfutureValue : id ARROW NUMBER_LITERAL;\n";
  assert.throws(() => generatedFiles(future), /Unhandled value shape in futureValue/);
});

test('changes inside structural adapters require deliberate coverage updates', () => {
  for (const [old, changed, name] of [
    [
      'matchMethodValue          : id ( LPAREN NUMBER_LITERAL RPAREN )?',
      'matchMethodValue          : id | object_',
      'matchMethodValue',
    ],
    ['id ( AS id )?', 'id ( AS id )? object_?', 'participant'],
    [
      '( id | DATA_TYPE | PRECISION ) propSep? cnValue',
      '( id | DATA_TYPE | PRECISION | BOOLEAN_LITERAL ) propSep? cnValue',
      'cnObjectEntry',
    ],
  ]) {
    assert.ok(source.includes(old), old);
    assert.throws(
      () => generatedFiles(source.replace(old, changed)),
      new RegExp(`Unhandled grammar shape in ${name}`)
    );
  }
});

test('a property using an already handled value shape is generated with its exact new literal', () => {
  const amended =
    source.replace('queryProperty            :', 'queryProperty            : futureProperty |') +
    "\nFUTURE_PROP: 'futureProp';\nfutureProperty : FUTURE_PROP propSep? listOfIds;\n";
  const next = JSON.parse(generatedFiles(amended)['model-yaml.schema.json']);
  assert.deepEqual(next.$defs.body_queryDef.properties.futureProp, {
    $ref: '#/$defs/value_listOfIds',
  });
});

test('all three generated outputs are deterministic UTF-8/LF JSON with the grammar version', () => {
  assert.deepEqual(hashes(generatedFiles(source)), hashes(files));
  for (const [name, bytes] of Object.entries(files)) {
    assert.ok(bytes.endsWith('\n'), name);
    assert.ok(!bytes.includes('\r'), name);
    const value = JSON.parse(bytes);
    assert.equal(
      name.endsWith('schema.json') ? value.$id.split('/schemas/')[1].split('/')[0] : value.version,
      '0.23'
    );
    if (name.endsWith('schema.json'))
      assert.equal(value.$schema, 'https://json-schema.org/draft/2020-12/schema');
  }
});

test('fallthrough keys are derived from each entry key token set', () => {
  assert.deepEqual(
    Object.fromEntries(
      Object.entries(metadata.bodies)
        .filter(([, body]) => body.fallthroughKeys.length)
        .map(([name, body]) => [name, body.fallthroughKeys])
    ),
    {
      engineDef: ['version'],
      executorDef: ['version'],
      storageDef: ['via'],
      autoBody: ['label', 'transition', 'set'],
      processBody: ['steps'],
    }
  );
});

test('storage members and ambiguous profile kinds cannot silently lose a body', () => {
  const storage = source.replace(
    '| DEF SCHEMA id worldSchemaDef',
    '| DEF ENGINE id engineDef | DEF SCHEMA id worldSchemaDef'
  );
  assert.notEqual(storage, source);
  assert.throws(() => generatedFiles(storage), /Unhandled storage member/);
  const ambiguous = source.replace(
    '  | worldProperty',
    '  | DEF ENGINE id autoBody\n  | worldProperty'
  );
  assert.notEqual(ambiguous, source);
  assert.throws(() => generatedFiles(ambiguous), /Ambiguous target kind engine/);
});

test('all emitted patterns use portable absolute end anchors', () => {
  for (const name of ['model-yaml.schema.json', 'profile.schema.json']) {
    const visit = (value) => {
      if (!value || typeof value !== 'object') return;
      if (value.pattern) assert.ok(!value.pattern.includes('$'), value.pattern);
      if (value.patternProperties)
        for (const pattern of Object.keys(value.patternProperties))
          assert.ok(!pattern.includes('$'), pattern);
      Object.values(value).forEach(visit);
    };
    visit(JSON.parse(files[name]));
  }
});

test('assumed structural rules reject changed productions', () => {
  for (const name of ['id', 'qualifiedName', 'list', 'definition', 'modelCode', 'roleProperty']) {
    const changed = source.replace(
      new RegExp(`(^${name}\\s*:)`, 'm'),
      name === 'roleProperty' ? '$1 typeProperty |' : '$1 id |'
    );
    assert.notEqual(changed, source, name);
    assert.throws(
      () => generatedFiles(changed),
      new RegExp(`Unhandled (grammar shape in ${name}|modelCode alternative)`)
    );
  }
});

test('schema roots use standard 2020-12 vocabulary only', () => {
  const vocabulary = new Set([
    '$schema',
    '$id',
    '$defs',
    'title',
    'type',
    'properties',
    'required',
    'additionalProperties',
    'dependentRequired',
    'allOf',
    'oneOf',
  ]);
  for (const name of ['model-yaml.schema.json', 'profile.schema.json'])
    for (const key of Object.keys(JSON.parse(files[name]))) assert.ok(vocabulary.has(key), key);
});

test('drift checker detects a stale or missing schema and never overwrites it', () => {
  const directory = mkdtempSync(join(tmpdir(), 'ttr-schema-drift-'));
  try {
    generateCanonicalSchemas({ outputDirectory: directory });
    generateCanonicalSchemas({ outputDirectory: directory, check: true });
    const path = join(directory, 'profile.schema.json');
    writeFileSync(path, '{}\n');
    assert.throws(
      () => generateCanonicalSchemas({ outputDirectory: directory, check: true }),
      /Stale generated schema/
    );
    assert.equal(readFileSync(path, 'utf8'), '{}\n');
    rmSync(path);
    assert.throws(
      () => generateCanonicalSchemas({ outputDirectory: directory, check: true }),
      /Stale generated schema/
    );
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
});

test('every top-level and nested definition body has an explicit schema handler', () => {
  const schema = JSON.parse(files['model-yaml.schema.json']);
  for (const { kind, body } of [...metadata.kinds, ...metadata.nestedKinds])
    assert.ok(schema.$defs[`body_${body}`], `${kind}/${body}`);
  assert.ok(!Object.values(schema.$defs).some((entry) => Object.keys(entry).length === 0));
  assert.ok(
    JSON.parse(files['canonical-metadata.json']).handledValueRules.includes('embeddedBlock')
  );
});

test('D-MW-64 record operands follow canonical kinds and operation scope', () => {
  const profile = JSON.parse(files['profile.schema.json']);
  const envelope = profile.oneOf[1].properties.operations.items;
  const ops = Object.fromEntries(envelope.allOf.map((b) => [b.if.properties.op.const, b.then]));
  // ✅D-MW-81 (S5.2a): a kinds mapping value is a canonical kind or null (the record skip).
  assert.deepEqual(ops.kinds.properties.mapping.additionalProperties, {
    anyOf: [envelope.properties.in, { type: 'null' }],
  });
  for (const name of ['rename', 'values', 'shape', 'nest', 'unnest', 'link', 'each']) {
    assert.ok(ops[name].required.includes('in'), name);
    assert.deepEqual(ops[name].properties.in, envelope.properties.in);
  }
  for (const name of ['kinds', 'ignore']) {
    assert.ok(!ops[name].required.includes('in'), name);
    assert.deepEqual(ops[name].properties.in, envelope.properties.in);
  }
  for (const name of ['package', 'codes']) assert.ok(!ops[name].properties.in, name);
  assert.deepEqual(ops.kinds.properties.kind, envelope.properties.at);
  assert.deepEqual(ops.kinds.properties.id, envelope.properties.at);
  assert.deepEqual(ops.kinds.if, { properties: { mapping: { minProperties: 2 } } });
  assert.deepEqual(ops.kinds.then, { required: ['kind'] });
  // ✅D-MW-81 (S5.2a): each needs its list, target and template; split replaces mapping/default on values.
  assert.deepEqual(ops.each.required, ['op', 'in', 'at', 'to', 'shape']);
  assert.ok(!ops.values.required.includes('mapping'));
  assert.deepEqual(ops.values.if, { required: ['split'] });
  assert.deepEqual(ops.values.else, { required: ['mapping'] });
});
