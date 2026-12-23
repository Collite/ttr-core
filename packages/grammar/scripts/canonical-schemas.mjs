// SPDX-License-Identifier: Apache-2.0
// Schema adapters for retained AST value forms. Vocabulary/body membership is
// supplied by canonical-metadata; no parallel table of kinds or property names.
import {
  expression,
  symbols,
  sequence,
  alternatives,
  regexEscape,
  patternEnd,
  anchoredPattern,
} from './canonical-metadata.mjs';

const string = { type: 'string' };
const number = { type: 'number' };
const boolean = { type: 'boolean' };
const ref = (name) => ({ $ref: `#/$defs/${name}` });
const array = (items, minItems = 0) => ({
  type: 'array',
  items,
  ...(minItems ? { minItems } : {}),
});
const object = (properties, required = [], extra = false) => ({
  type: 'object',
  properties,
  ...(required.length ? { required } : {}),
  additionalProperties: extra,
});
const any = (...schemas) => {
  const unique = [...new Map(schemas.flat().map((s) => [JSON.stringify(s), s])).values()];
  if (!unique.length) throw new Error('Empty schema union');
  return unique.length === 1 ? unique[0] : { anyOf: unique };
};
const patternMap = (pattern, value) => ({
  type: 'object',
  patternProperties: { [pattern]: value },
  additionalProperties: false,
});
const groupBy = (items, key) => {
  const groups = Object.create(null);
  for (const item of items) (groups[key(item)] ??= []).push(item);
  return groups;
};
// TtrWalker.visitRole:1464–1478 rejects the CN alternatives outside model cn.
// The concept visitor's else branch (~1946) rejects the non-CN alternatives.
const ROLE_ALTERNATIVES = {
  cn: [
    'cnRefProperty',
    'groundsProperty',
    'involvesProperty',
    'periodProperty',
    'lexiconBlockProperty',
    'cnEntry',
  ],
  non_cn: ['searchBlockProperty', 'resolveProperty', 'deliveryProperty', 'membersProperty'],
  shared: ['descriptionProperty', 'tagsProperty', 'labelProperty'],
};

export function createSchemas(metadata) {
  const { rules, literals, bodies, identifiers } = metadata;
  const defs = Object.create(null);
  const handled = new Set();
  defs.identifier = { type: 'string', pattern: identifiers.id };
  const identifier = ref('identifier');
  const data = { type: ['string', 'number', 'boolean', 'null', 'array', 'object'] };
  // These adapters are structural transformations rather than literal EBNF
  // evaluation. Check their grammar signatures, including helper rules, so an
  // edit inside an existing rule cannot silently retain an obsolete schema.
  const signatures = {
    id: 'idPart ( DOT idPart )*',
    qualifiedName: 'id',
    list: 'LBRACK ( value ( COMMA value )* )? COMMA? RBRACK',
    definition: 'DEF objectDefinition',
    modelCode: 'DB | ER | BINDING | QUERY | CNC | MD | WORLD | LEXICON | AUTOMATION | CN',
    roleProperty: [
      ...ROLE_ALTERNATIVES.shared,
      ...ROLE_ALTERNATIVES.non_cn,
      ...ROLE_ALTERNATIVES.cn,
    ].join(' | '),
    document:
      'packageDecl ? importDecl * ( modelDirective | graphBlock ) ? ( definition | securityBlock ) * EOF',
    securityBlock:
      'SECURITY LBRACE ( securityStatement ( COMMA ? securityStatement ) * COMMA ? ) ? RBRACE',
    modelDirective: 'MODEL modelCode ( SCHEMA id ) ? ( LOCALE id ) ?',
    packageDecl: 'PACKAGE qualifiedName',
    importDecl: 'IMPORT qualifiedName ( DOT STAR ) ?',
    graphBlock: 'GRAPH id LBRACE ( graphProperty ( COMMA ? graphProperty ) * COMMA ? ) ? RBRACE',
    localizedString: 'LBRACE ( localizedEntry ( COMMA ? localizedEntry ) * COMMA ? ) ? RBRACE',
    localizedEntry: 'id propSep ? stringLiteralForm',
    localizedStringList:
      'LBRACE ( localizedStringListEntry ( COMMA ? localizedStringListEntry ) * COMMA ? ) ? RBRACE',
    localizedStringListEntry: 'id propSep ? listOfStrings',
    valueLabelsBody: 'LBRACE ( valueLabelEntry ( COMMA ? valueLabelEntry ) * COMMA ? ) ? RBRACE',
    valueLabelEntry: 'stringLiteralForm propSep ? valueLabelValue',
    valueLabelValue: 'LBRACE ( valueLabelField ( COMMA ? valueLabelField ) * COMMA ? ) ? RBRACE',
    valueLabelField: 'id propSep ? ( localizedString | listOfStrings | stringLiteralForm )',
    drillArgsMap: 'LBRACE ( drillArgEntry ( COMMA ? drillArgEntry ) * COMMA ? ) ? RBRACE',
    drillArgEntry: 'id propSep ? stringLiteralForm',
    bindingColumnMap:
      'LBRACE ( bindingColumnEntry ( COMMA ? bindingColumnEntry ) * COMMA ? ) ? RBRACE',
    bindingColumnEntry: 'id propSep ? bindingColumnValue',
    restrictBlock: 'LBRACE ( restrictClause ( COMMA ? restrictClause ) * COMMA ? ) ? RBRACE',
    restrictClause: 'key propSep ? restrictValue',
    membersBlock: 'LBRACE ( memberEntry ( COMMA ? memberEntry ) * COMMA ? ) ? RBRACE',
    memberEntry: 'stringLiteralForm propSep ? localizedString',
    restrictValue: 'rangeLiteral | membersBlock | value',
    parameterDefList: 'LBRACK ( parameterInline COMMA ? ) * RBRACK | parameterInline',
    columnDefList: 'LBRACK ( columnInline COMMA ? ) * RBRACK | columnInline',
    columnInline: 'DEF COLUMN id columnDef',
    attributeDefList: 'LBRACK ( attributeInline COMMA ? ) * RBRACK | attributeInline',
    attributeInline: 'DEF ATTRIBUTE id attributeDef',
    indexDefList: 'LBRACK ( indexInline COMMA ? ) * RBRACK | indexInline',
    indexInline: 'DEF INDEX id indexDef',
    constraintDefList: 'LBRACK ( constraintInline COMMA ? ) * RBRACK | constraintInline',
    constraintInline: 'DEF CONSTRAINT id constraintDef',
    measureInlineList: 'LBRACK ( DEF MEASURE id measureDef COMMA ? ) * RBRACK',
    transitionsProperty:
      'TRANSITIONS propSep ? LBRACE ( transitionEntry ( COMMA ? transitionEntry ) * COMMA ? ) ? RBRACE',
    transitionEntry: 'id propSep ? listOfIds',
    dataType: 'typeValue | LBRACE dataTypeProperty (COMMA? dataTypeProperty)* COMMA? RBRACE',
    dataTypeProperty:
      'DATA_TYPE propSep? typeValue | LENGTH propSep? NUMBER_LITERAL | PRECISION propSep? NUMBER_LITERAL',
    embeddedBlock: 'TAGGED_BLOCK_LITERAL | TRIPLE_STRING_LITERAL | STRING_LITERAL',
    value: 'literal | id | list | object_ | functionCall',
    literal: 'NUMBER_LITERAL | stringLiteralForm | BOOLEAN_LITERAL | NULL_LITERAL',
    stringLiteralForm: 'STRING_LITERAL | TRIPLE_STRING_LITERAL | TAGGED_BLOCK_LITERAL',
    object_: 'LBRACE propertyList? RBRACE',
    propertyList: 'propertyEntry (COMMA? propertyEntry)* COMMA?',
    propertyEntry: 'key propSep? value',
    key: 'id',
    functionCall: 'id LPAREN ( value (COMMA value)* )? RPAREN',
    autoValue:
      'durationLiteral | taggedValue | callValue | STAR | autoObject | autoList | literal | typeWord | id',
    autoObject: 'LBRACE (autoObjectEntry (COMMA? autoObjectEntry)* COMMA?)? RBRACE',
    autoObjectEntry: 'autoObjectKey propSep? autoValue',
    autoObjectKey: 'id | typeWord | DESCRIPTION | DATA_TYPE | NUMBER_LITERAL | STRING_LITERAL',
    autoEntry: 'autoKey propSep? autoValue',
    autoKey: 'id | TEXT',
    autoList: 'LBRACK (autoValue (COMMA autoValue)*)? COMMA? RBRACK',
    durationLiteral: 'NUMBER_LITERAL id',
    taggedValue: 'id stringLiteralForm',
    callValue: 'id autoObject',
    transitionProperty: 'TRANSITION propSep? id ARROW transitionTarget transitionGuard?',
    transitionTarget: 'id | LBRACE id RBRACE',
    transitionGuard: 'LBRACE FROM propSep? (listOfIds | id) RBRACE',
    setProperty: 'SET propSep? id EQUALS id',
    cnValue: 'cnObject | cnList | literal | id',
    cnObject: 'LBRACE (cnObjectEntry (COMMA? cnObjectEntry)* COMMA?)? RBRACE',
    cnObjectEntry: '( id | DATA_TYPE | PRECISION ) propSep? cnValue',
    cnList: 'LBRACK (cnValue (COMMA cnValue)*)? COMMA? RBRACK',
    cnEntry: 'cnKey propSep? cnValue',
    participant: 'id ( AS id )?',
    rangeLiteral: 'NUMBER_LITERAL DOTDOT NUMBER_LITERAL',
    calcRef: 'id ( LPAREN ( calcArg (COMMA calcArg)* )? RPAREN )?',
    calcArg: 'id propSep? value',
    levelEntry: 'id (VIA id)?',
    changeSemanticsProperty: 'CHANGE_SEMANTICS propSep? id changeRoleMap?',
    changeRoleMap: 'LBRACE ( changeRoleEntry ( COMMA? changeRoleEntry )* COMMA? )? RBRACE',
    changeRoleEntry: 'id propSep? id',
    searchableProperty: 'SEARCHABLE ( propSep? BOOLEAN_LITERAL )? matchMethodAttr?',
    matchMethodAttr: 'METHOD propSep? matchMethodValue',
    matchMethodValue: 'id ( LPAREN NUMBER_LITERAL RPAREN )?',
    bindingColumnValue: 'id | LBRACE TARGET propSep? bindingTargetValue RBRACE | object_',
    stepsProperty: 'STEPS propSep? LBRACK (stepInline COMMA?)* RBRACK',
    stepInline: 'DEF STEP id autoBody',
    worldSchemaField: 'id propSep? dataType',
  };
  const normalize = (s) => s.replace(/\s/g, '');
  function guard(name) {
    if (signatures[name] && normalize(rules[name]) !== normalize(signatures[name])) {
      throw new Error(`Unhandled grammar shape in ${name}; update its canonical adapter and specs`);
    }
  }
  function checkReachable(name, seen = new Set()) {
    if (seen.has(name) || /^[A-Z]/.test(name) || ['idPart', 'propSep'].includes(name)) return;
    seen.add(name);
    if (!rules[name]) throw new Error(`Unhandled value rule: ${name}`);
    guard(name);
    for (const child of symbols(expression(rules[name]))) checkReachable(child, seen);
  }
  for (const name of [
    'document',
    'securityBlock',
    'modelDirective',
    'packageDecl',
    'importDecl',
    'graphBlock',
  ])
    checkReachable(name);
  // 0.23 — inside an automation object a key is any text: the text form quotes what is no name.
  const anyKey = '^';
  const entrySequence = (value, key = anyKey) =>
    array({ ...patternMap(key, value), minProperties: 1, maxProperties: 1 });

  defs.genericRef = object({ ref: identifier }, ['ref']);
  defs.genericTriple = object({ triple: string }, ['triple']);
  defs.embeddedBlock = {
    ...object(
      {
        block: string,
        tag: { type: 'string', pattern: anchoredPattern('[A-Za-z][A-Za-z0-9-]*') },
        form: { enum: ['string', 'tripleString'] },
      },
      ['block']
    ),
    not: { required: ['tag', 'form'] },
  };
  // Reserved wrappers have exclusive shapes. An ordinary object with a reserved
  // key must use the explicit object escape, including recursively nested data.
  const reservedKeys = ['ref', 'triple', 'call', 'object'];
  const ordinaryObject = (value, key = identifiers.id) => ({
    ...patternMap(key, value),
    not: { anyOf: reservedKeys.map((name) => ({ required: [name] })) },
  });
  const genericObject = (value, key = identifiers.id) =>
    any(ordinaryObject(value, key), object({ object: patternMap(key, value) }, ['object']));
  defs.functionCall = object({ call: identifier, args: array(ref('genericValue')) }, [
    'call',
    'args',
  ]);
  defs.autoRef = object({ ref: { type: 'string', pattern: identifiers.typeRef } }, ['ref']);
  defs.autoObject = object({ object: entrySequence(ref('autoValue')) }, ['object']);
  defs.durationLiteral = object({ amount: number, unit: identifier }, ['amount', 'unit']);
  defs.taggedValue = object({ tag: identifier, value: string }, ['tag', 'value']);
  defs.callValue = object({ call: identifier, entries: entrySequence(ref('autoValue')) }, [
    'call',
    'entries',
  ]);
  defs.genericValue = any(
    string,
    number,
    boolean,
    { type: 'null' },
    ref('genericRef'),
    ref('genericTriple'),
    array(ref('genericValue')),
    genericObject(ref('genericValue')),
    ref('functionCall')
  );
  defs.cnValue = any(
    string,
    number,
    boolean,
    { type: 'null' },
    ref('genericRef'),
    ref('genericTriple'),
    array(ref('cnValue')),
    genericObject(ref('cnValue'), identifiers.cnObjectKey)
  );
  defs.autoValue = any(
    string,
    number,
    boolean,
    { type: 'null' },
    ref('autoRef'),
    ref('genericTriple'),
    array(ref('autoValue')),
    ref('autoObject'),
    ref('durationLiteral'),
    ref('taggedValue'),
    ref('callValue'),
    object({ star: { const: true } }, ['star'])
  );

  function nameSchema(name) {
    handled.add(name);
    if (bodies[name]) return bodySchema(name);
    if (
      [
        'id',
        'qualifiedName',
        'key',
        'STRING_LITERAL',
        'TRIPLE_STRING_LITERAL',
        'TAGGED_BLOCK_LITERAL',
        'NUMBER_LITERAL',
        'BOOLEAN_LITERAL',
        'NULL_LITERAL',
      ].includes(name) ||
      literals[name]
    )
      return rawNameSchema(name);
    const key = `value_${name}`;
    if (!defs[key]) {
      defs[key] = {};
      defs[key] = rawNameSchema(name);
    }
    return ref(key);
  }
  function rawNameSchema(name) {
    if (['id', 'qualifiedName', 'key'].includes(name)) return identifier;
    if (
      [
        'STRING_LITERAL',
        'TRIPLE_STRING_LITERAL',
        'TAGGED_BLOCK_LITERAL',
        'stringLiteralForm',
      ].includes(name)
    )
      return string;
    if (name === 'NUMBER_LITERAL') return number;
    if (name === 'BOOLEAN_LITERAL') return boolean;
    if (name === 'NULL_LITERAL') return { type: 'null' };
    if (literals[name]) return { enum: literals[name] };
    if (bodies[name]) return bodySchema(name);
    checkReachable(name);
    switch (name) {
      case 'value':
        return ref('genericValue');
      case 'literal':
        return any(string, number, boolean, { type: 'null' });
      case 'autoValue':
        return ref('autoValue');
      case 'cnValue':
        return ref('cnValue');
      case 'object_':
        return genericObject(ref('genericValue'));
      case 'cnObject':
        return genericObject(ref('cnValue'), identifiers.cnObjectKey);
      case 'autoObject':
        return ref('autoObject');
      case 'embeddedBlock':
        return ref('embeddedBlock');
      case 'dataType':
        return any(nameSchema('typeValue'), {
          ...object({ type: nameSchema('typeValue'), length: number, precision: number }),
          minProperties: 1,
        });
      case 'functionCall':
        return ref('functionCall');
      case 'participant':
        return object({ ref: identifier, as: identifier }, ['ref']);
      case 'rangeLiteral':
        return object({ range: object({ from: number, to: number }, ['from', 'to']) }, ['range']);
      case 'calcRef':
        return object({ name: identifier, args: patternMap(identifiers.id, string) }, [
          'name',
          'args',
        ]);
      case 'levelEntry':
        return object({ attribute: identifier, via: identifier }, ['attribute']);
      case 'durationLiteral':
        return ref('durationLiteral');
      case 'taggedValue':
        return ref('taggedValue');
      case 'callValue':
        return ref('callValue');
      case 'restrictValue':
        // §7 A: objects here require the escape; plain maps are members blocks.
        return any(
          nameSchema('rangeLiteral'),
          { allOf: [nameSchema('membersBlock'), { not: { required: ['range'] } }] },
          string,
          number,
          boolean,
          { type: 'null' },
          ref('genericRef'),
          ref('genericTriple'),
          array(ref('genericValue')),
          ref('functionCall'),
          object({ object: patternMap(identifiers.id, ref('genericValue')) }, ['object'])
        );
      case 'matchMethodValue':
        return object({ name: identifier, argument: number }, ['name']);
      case 'parameterDefList':
        return array(bodySchema('parameterInline'));
      case 'columnDefList':
        return array(nested('columnDef'));
      case 'attributeDefList':
        return array(nested('attributeDef'));
      case 'indexDefList':
        return array(nested('indexDef'));
      case 'constraintDefList':
        return array(nested('constraintDef'));
      case 'measureInlineList':
        return array(nested('measureDef'));
      case 'bindingColumnValue':
        return any(
          identifier,
          object({ target: nameSchema('bindingTargetValue') }, ['target']),
          nameSchema('object_')
        );
    }
    const mapEntries = {
      localizedString: ['localizedEntry', nameSchemaString],
      localizedStringList: ['localizedStringListEntry', () => array(string)],
      valueLabelsBody: ['valueLabelEntry', () => nameSchema('valueLabelValue'), true],
      valueLabelValue: [
        'valueLabelField',
        () => any(string, nameSchema('localizedString'), array(string)),
      ],
      drillArgsMap: ['drillArgEntry', nameSchemaString],
      bindingColumnMap: ['bindingColumnEntry', () => nameSchema('bindingColumnValue')],
      restrictBlock: ['restrictClause', () => nameSchema('restrictValue')],
      membersBlock: ['memberEntry', () => nameSchema('localizedString'), true],
    };
    if (Object.hasOwn(mapEntries, name)) {
      const [entry, value, arbitraryKey] = mapEntries[name];
      const lower = symbols(expression(rules[name])).filter((s) => /^[a-z]/.test(s));
      if (!lower.includes(entry)) throw new Error(`Unhandled map shape ${name}`);
      if (arbitraryKey) return { type: 'object', additionalProperties: value() };
      return patternMap(identifiers.id, value());
    }
    if (!rules[name]) throw new Error(`Unhandled value rule: ${name}`);
    const expr = expression(rules[name]);
    // Token/id unions and homogeneous grammar lists can be derived exactly.
    return expressionSchema(expr, name);
  }
  function nameSchemaString() {
    return string;
  }
  function expressionSchema(expr, owner) {
    if (expr.symbol) return nameSchema(expr.symbol);
    if (expr.alt) return any(expr.alt.map((n) => expressionSchema(n, owner)));
    if (expr.repeat) return expressionSchema(expr.node, owner);
    const seq = sequence(expr);
    if (seq.length === 1) return expressionSchema(seq[0], owner);
    if (seq[0]?.symbol === 'LBRACK' && seq.at(-1)?.symbol === 'RBRACK') {
      const values = [
        ...new Set(
          seq
            .slice(1, -1)
            .flatMap(symbols)
            .filter((s) => s !== 'COMMA')
        ),
      ];
      if (values.length !== 1) throw new Error(`Unhandled list shape in ${owner}`);
      return array(nameSchema(values[0]), seq[1]?.repeat === '?' || seq[1]?.repeat === '*' ? 0 : 1);
    }
    throw new Error(`Unhandled value shape in ${owner}: ${JSON.stringify(expr)}`);
  }
  function nested(name) {
    return object({ id: identifier, properties: bodySchema(name) }, ['id', 'properties']);
  }
  const building = new Set();
  const valueRecords = new Set();
  const valueRecord = (schema) => {
    valueRecords.add(schema);
    return schema;
  };
  function propertySchema(property) {
    const { rule } = property;
    checkReachable(rule);
    switch (rule) {
      case 'searchableProperty':
        return boolean;
      case 'changeSemanticsProperty':
        return valueRecord(
          object({ mode: identifier, roles: patternMap(identifiers.id, identifier) }, [
            'mode',
            'roles',
          ])
        );
      case 'transitionProperty':
        return valueRecord({
          ...object(
            {
              attribute: identifier,
              to: identifier,
              toColumn: identifier,
              from: array(identifier),
            },
            ['attribute']
          ),
          oneOf: [
            { required: ['to'], not: { required: ['toColumn'] } },
            { required: ['toColumn'], not: { required: ['to'] } },
          ],
        });
      case 'setProperty':
        return valueRecord(
          object({ attribute: identifier, column: identifier }, ['attribute', 'column'])
        );
      case 'transitionsProperty':
        return patternMap(identifiers.id, array(identifier));
      case 'stepsProperty':
        return array(nested('autoBody'));
    }
    return expressionSchema(property.value, rule);
  }
  function bodySchema(name, roleMode = 'union') {
    const key = `body_${name}${name === 'roleDef' ? `_${roleMode}` : ''}`;
    if (defs[key] || building.has(key)) return ref(key);
    building.add(key);
    const body = bodies[name];
    if (!body) throw new Error(`Unhandled body ${name}`);
    if (
      name === 'storageDef' &&
      JSON.stringify(body.members) !==
        JSON.stringify([{ kind: 'schema', body: 'worldSchemaDef', named: true }])
    )
      throw new Error(`Unhandled storage member ${JSON.stringify(body.members)}`);
    if (name === 'roleDef' && roleMode === 'union') {
      defs[key] = any(bodySchema(name, 'cn'), bodySchema(name, 'non_cn'));
      // Retain the public body key used by inventory/consumer checks.
      defs.body_roleDef = ref(key);
      building.delete(key);
      return ref(key);
    }
    let mapping;
    if (body.fields) {
      mapping = patternMap(identifiers.id, nameSchema(body.fields.value));
    } else {
      const allowed =
        name === 'roleDef' ? [...ROLE_ALTERNATIVES.shared, ...ROLE_ALTERNATIVES[roleMode]] : null;
      const free = name === 'roleDef' && roleMode === 'non_cn' ? [] : body.freeForm;
      const properties = Object.fromEntries(
        body.properties
          .filter((p) => !allowed || allowed.includes(p.rule))
          .map((p) => {
            const typed = propertySchema(p);
            return [
              p.key,
              body.fallthroughKeys.includes(p.key) && free.length
                ? any(
                    typed,
                    free.map((f) => nameSchema(f.value))
                  )
                : typed,
            ];
          })
      );
      if (body.properties.some((p) => p.rule === 'searchableProperty'))
        properties.method = nameSchema('matchMethodValue');
      if (body.members.length) {
        if (name === 'storageDef') {
          const [member] = body.members;
          properties.schemas = array(
            object({ id: identifier, fields: bodySchema(member.body) }, ['id', 'fields'])
          );
        } else {
          properties.members = array(
            any(
              body.members.map((m) =>
                object(
                  {
                    kind: { const: m.kind },
                    ...(m.named ? { id: identifier } : {}),
                    properties: bodySchema(m.body),
                  },
                  ['kind', ...(m.named ? ['id'] : []), 'properties']
                )
              )
            )
          );
        }
      }
      mapping = object(properties);
      if (properties.method) mapping.dependentRequired = { method: ['searchable'] };
      if (free.length) {
        const known = Object.keys(properties);
        const exclude = known.length
          ? `(?!(?:${known.map(regexEscape).join('|')})${patternEnd})`
          : '';
        mapping.patternProperties = Object.fromEntries(
          free.map((f) => {
            const pattern =
              f.key === 'cnKey'
                ? identifiers.cnKey
                : f.key === 'autoKey'
                  ? identifiers.autoKey
                  : identifiers.id;
            return [`^${exclude}${pattern.slice(1)}`, nameSchema(f.value)];
          })
        );
      }
    }
    defs[key] =
      !(name === 'roleDef' && roleMode === 'non_cn') && body.ordered
        ? any(mapping, array({ ...mapping, minProperties: 1, maxProperties: 1 }))
        : mapping;
    building.delete(key);
    return ref(key);
  }
  for (const name of Object.keys(bodies)) bodySchema(name);
  bodySchema('roleDef', 'non_cn');
  for (const kind of metadata.kinds) {
    defs[`def_${kind.kind}`] = object(
      { kind: { const: kind.kind }, id: identifier, properties: bodySchema(kind.body, 'cn') },
      ['kind', 'id', 'properties']
    );
  }
  defs.def_role_closed = object(
    { kind: { const: 'role' }, id: identifier, properties: bodySchema('roleDef', 'non_cn') },
    ['kind', 'id', 'properties']
  );
  const definitions = (cn) => ({
    ...object(
      {
        kind: { enum: metadata.kinds.map((k) => k.kind) },
        id: identifier,
        properties: { type: ['object', 'array'] },
      },
      ['kind', 'id', 'properties']
    ),
    allOf: metadata.kinds.map((k) => ({
      if: { properties: { kind: { const: k.kind } }, required: ['kind'] },
      then: ref(k.kind === 'role' && !cn ? 'def_role_closed' : `def_${k.kind}`),
    })),
  });
  const graphProperties = {};
  const graphRefs = symbols(expression(rules.graphProperty));
  for (const rule of graphRefs) {
    const seq = sequence(expression(rules[rule]));
    const key = literals[seq[0].symbol]?.[0];
    if (!key) throw new Error(`Unhandled graph property ${rule}`);
    graphProperties[key] = propertySchema({ rule, value: { seq: seq.slice(2) } });
  }
  // Graph properties use the same extraction as definitions, with their own identity.
  const security = alternatives(expression(rules.securityStatement)).map((option) => {
    const tokens = sequence(option).map((n) => n.symbol);
    const verb = literals[tokens[0]]?.[0];
    const forms = {
      own: ['OWN id COLON id', { object: identifier, owner: identifier }],
      classify: ['CLASSIFY id COLON id', { object: identifier, classification: identifier }],
      grant: [
        'GRANT id ON id TO id',
        { privilege: identifier, object: identifier, to: identifier },
      ],
      mask: ['MASK id', { object: identifier }],
    };
    if (!forms[verb] || tokens.join(' ') !== forms[verb][0])
      throw new Error(`Unhandled security statement ${verb}`);
    return object({ verb: { const: verb }, ...forms[verb][1] }, [
      'verb',
      ...Object.keys(forms[verb][1]),
    ]);
  });
  const model = {
    $schema: 'https://json-schema.org/draft/2020-12/schema',
    $id: `https://tatrman.org/schemas/${metadata.version}/model-yaml.schema.json`,
    title: 'Canonical TTR YAML document',
    ...object(
      {
        ttr: { const: metadata.version },
        package: identifier,
        imports: array({
          type: 'string',
          pattern: anchoredPattern(`${identifiers.id.slice(1, -patternEnd.length)}(?:\\.\\*)?`),
        }),
        model: { enum: metadata.models },
        schema: identifier,
        locale: identifier,
        graph: object({ id: identifier, properties: object(graphProperties) }, [
          'id',
          'properties',
        ]),
        security: array(array(any(security))),
        defs: { type: 'array' },
      },
      ['ttr']
    ),
    dependentRequired: { schema: ['model'], locale: ['model'] },
    allOf: [
      { not: { required: ['model', 'graph'] } },
      {
        if: { properties: { model: { const: 'cn' } }, required: ['model'] },
        then: { properties: { defs: array(definitions(true)) } },
        else: { properties: { defs: array(definitions(false)) } },
      },
    ],
    $defs: { ...defs },
  };
  // Follow the generated value schemas, not a second property vocabulary.
  // Named nested definitions expose their properties; arrays select elements.
  // Only recursive generic objects can admit an arbitrary property tail.
  const recursiveValues = {
    genericValue: identifiers.id,
    cnValue: identifiers.cnObjectKey,
    autoValue: anyKey,
  };
  function objectVariants(schema, seen = new Set()) {
    if (schema.$ref) {
      const key = schema.$ref.split('/').at(-1);
      if (seen.has(key)) return [];
      return objectVariants(defs[key], new Set(seen).add(key));
    }
    if (schema.anyOf || schema.oneOf)
      return (schema.anyOf ?? schema.oneOf).flatMap((v) => objectVariants(v, seen));
    return schema.type === 'object' ? [schema] : [];
  }
  const keySchemas = new Map();
  function keySchema(pattern) {
    if (!keySchemas.has(pattern)) {
      const name = `targetKey_${keySchemas.size}`;
      keySchemas.set(pattern, name);
      defs[name] = { type: 'string', pattern };
    }
    return ref(keySchemas.get(pattern));
  }
  function targetPaths(bodyName) {
    const paths = [];
    function endpoint(prefix, value, tail) {
      if (!prefix.length) return;
      paths.push({
        schema: {
          type: 'array',
          prefixItems: prefix,
          minItems: prefix.length + (tail ? 1 : 0),
          ...(tail ? { items: tail } : { maxItems: prefix.length }),
        },
        value,
      });
    }
    function walk(schema, prefix = [], seen = new Set()) {
      // These fields encode a single TTR value, not addressable grammar properties.
      if (valueRecords.has(schema)) return;
      if (schema.$ref) {
        const key = schema.$ref.split('/').at(-1);
        if (
          [
            'genericRef',
            'autoRef',
            'genericTriple',
            'embeddedBlock',
            'functionCall',
            'autoObject',
            'durationLiteral',
            'taggedValue',
            'callValue',
            'value_participant',
            'value_rangeLiteral',
            'value_calcRef',
            'value_levelEntry',
            'value_matchMethodValue',
          ].includes(key)
        )
          return;
        if (recursiveValues[key]) {
          endpoint(prefix, schema, keySchema(recursiveValues[key]));
          return;
        }
        if (seen.has(key)) return;
        return walk(defs[key], prefix, new Set(seen).add(key));
      }
      if (schema.anyOf || schema.oneOf) {
        (schema.anyOf ?? schema.oneOf).forEach((v) => walk(v, prefix, seen));
      } else if (schema.type === 'array') {
        if (schema.items) walk(schema.items, prefix, seen);
      } else if (schema.type === 'object') {
        if (schema.properties?.properties && schema.required?.includes('properties')) {
          walk(schema.properties.properties, prefix, seen);
          return;
        }
        for (const [key, value] of Object.entries(schema.properties ?? {})) {
          const next = prefix.concat({ const: key });
          endpoint(next, value);
          walk(value, next, seen);
        }
        for (const [pattern, value] of Object.entries(schema.patternProperties ?? {})) {
          const next = prefix.concat(keySchema(pattern));
          endpoint(next, value);
          walk(value, next, seen);
        }
        if (schema.additionalProperties && typeof schema.additionalProperties === 'object') {
          const next = prefix.concat(string);
          endpoint(next, schema.additionalProperties);
          walk(schema.additionalProperties, next, seen);
        }
      }
    }
    walk(bodySchema(bodyName));
    return [...new Map(paths.map((p) => [JSON.stringify(p), p])).values()];
  }
  // Top-level schema has columns; storage schemas remain reachable via storage.schemas.fields.
  const targetBodyOverrides = { schema: 'schemaDef' };
  const targetKinds = Object.entries(
    groupBy([...metadata.kinds, ...metadata.nestedKinds], (k) => k.kind)
  ).map(([kind, entries]) => {
    const names = [...new Set(entries.map((k) => k.body))];
    if (names.length > 1 && !targetBodyOverrides[kind])
      throw new Error(`Ambiguous target kind ${kind}: ${names.join(', ')}`);
    const body = targetBodyOverrides[kind] ?? names[0];
    if (!names.includes(body)) throw new Error(`Unhandled target body for ${kind}`);
    return { kind, body };
  });
  const pathsByBody = {};
  const targetBranches = targetKinds.map(({ kind, body: bodyName }) => {
    const variants = objectVariants(bodySchema(bodyName));
    const keys = [...new Set(variants.flatMap((v) => Object.keys(v.properties ?? {})))];
    const freeKeys = variants.flatMap((v) =>
      Object.keys(v.patternProperties ?? {}).map((pattern) => ({ type: 'string', pattern }))
    );
    const propertyName = `propertyKey_${bodyName}`;
    defs[propertyName] ??= any(...(keys.length ? [{ enum: keys }] : []), ...freeKeys);
    pathsByBody[bodyName] ??= targetPaths(bodyName);
    const pathName = `targetPath_${bodyName}`;
    defs[pathName] ??= any(
      pathsByBody[bodyName].map((p, index) => {
        const name = `path_${bodyName}_${index}`;
        defs[name] = p.schema;
        p.schemaRef = ref(name);
        return p.schemaRef;
      })
    );
    return {
      ...object({ kind: { const: kind }, property: ref(propertyName), path: ref(pathName) }, [
        'kind',
      ]),
      not: { required: ['property', 'path'] },
    };
  });
  const groupedTargets = groupBy(targetBranches, (branch) => branch.properties.kind.const);
  defs.canonicalTarget = {
    ...object(
      { kind: { enum: Object.keys(groupedTargets) }, property: string, path: array(string, 1) },
      ['kind']
    ),
    not: { required: ['property', 'path'] },
    allOf: Object.entries(groupedTargets).map(([kind, branches]) => ({
      if: { properties: { kind: { const: kind } }, required: ['kind'] },
      then: any(branches),
    })),
  };
  defs.propertyTarget = {
    type: 'object',
    anyOf: [{ required: ['property'] }, { required: ['path'] }],
  };
  const pointer = { type: 'string', pattern: anchoredPattern('(?:/(?:[^~/]|~[01])*)*') };
  defs.profileTemplate = any(
    string,
    number,
    boolean,
    { type: 'null' },
    array(ref('profileTemplate')),
    { type: 'object', additionalProperties: ref('profileTemplate'), not: { required: ['input'] } },
    object({ input: pointer }, ['input'])
  );
  // ✅D-MW-81 (S5.2a): an `each` template is a `shape` template whose inputs may also read the list element —
  // `$item` itself or `$item/<pointer>`; a plain pointer reads the record.
  defs.eachTemplate = any(
    string,
    number,
    boolean,
    { type: 'null' },
    array(ref('eachTemplate')),
    { type: 'object', additionalProperties: ref('eachTemplate'), not: { required: ['input'] } },
    object(
      {
        input: {
          type: 'string',
          // `\x24` is `$`: emitted patterns carry no literal `$` (portable end anchors).
          pattern: anchoredPattern('(?:\\x24item)?(?:/(?:[^~/]|~[01])*)*'),
        },
      },
      ['input']
    )
  );
  const files = array({ type: 'string', minLength: 1 }, 1);
  const selectors = { at: pointer, files };
  const canonicalKind = { enum: [...new Set(targetKinds.map((k) => k.kind))] };
  const recordSelectors = { ...selectors, in: canonicalKind };
  const operation = (op, props, required) =>
    object({ op: { const: op }, ...props }, ['op', ...required]);
  const operations = [
    {
      ...operation(
        'kinds',
        {
          ...recordSelectors,
          // ✅D-MW-87: a `*` segment reads the pointer after it in each element of the list before it; the first
          // element `mapping` names is the kind (a pointer selecting a list of strings does the same).
          kind: pointer,
          id: pointer,
          // ✅D-MW-81 (S5.2a): a `null` kind skips the record into ignored[].
          mapping: {
            type: 'object',
            additionalProperties: any(canonicalKind, { type: 'null' }),
          },
          // ✅D-MW-87: `skip` lists a record whose kind is not in `mapping`, or missing, in ignored[] (default `error`).
          unmapped: { enum: ['error', 'skip'] },
        },
        ['at', 'mapping']
      ),
      if: { properties: { mapping: { minProperties: 2 } } },
      then: { required: ['kind'] },
    },
    // ✅D-MW-91 (S5.3a): `verbatim: true` — the string at `at` is the package path (`/` → `.`), no mapping or default.
    {
      ...operation(
        'package',
        {
          ...selectors,
          mapping: { type: 'object', additionalProperties: identifier },
          default: identifier,
          verbatim: { const: true },
        },
        []
      ),
      if: { required: ['verbatim'] },
      then: { required: ['at'], not: { anyOf: [{ required: ['mapping'] }, { required: ['default'] }] } },
      else: { required: ['mapping'] },
    },
    // ✅D-MW-98 (S5.3a T4c): `required: warn` — a record where `at` selects nothing gets one `ys/key-missing` warning.
    operation('rename', { ...recordSelectors, to: ref('propertyTarget'), required: { const: 'warn' } }, [
      'in',
      'at',
      'to',
    ]),
    operation(
      'shape',
      {
        ...recordSelectors,
        to: { type: 'object' },
        template: ref('profileTemplate'),
        required: { const: 'warn' },
      },
      ['at', 'to', 'template', 'in']
    ),
    ...['nest', 'unnest'].map((op) =>
      operation(op, { ...recordSelectors, to: ref('propertyTarget') }, ['in', 'at', 'to'])
    ),
    {
      ...operation('ignore', { ...recordSelectors, reason: string }, []),
      anyOf: [{ required: ['at'] }, { required: ['files'] }],
    },
    operation(
      'codes',
      { mapping: { type: 'object', additionalProperties: { type: 'string', minLength: 1 } } },
      ['mapping']
    ),
    // ✅D-MW-72 (S3.7b): `kind` names the referent kind where the target property names none.
    // ✅D-MW-101 (S5.3a): `as: ref` writes `{ref: <qualified qname>}` (a reference the loader resolves), no import.
    operation(
      'link',
      {
        ...recordSelectors,
        to: ref('propertyTarget'),
        by: { enum: ['sourceName', 'iri', 'path'] },
        kind: canonicalKind,
        as: { const: 'ref' },
        required: { const: 'warn' },
      },
      ['in', 'at', 'to', 'by']
    ),
    // ✅D-MW-77 (S3.7b, P-8 amended to ten): `a.x = b.y [AND …]` → relation.join pairs.
    // review-298 R2: the op exists for relation.join only — the schema says so, at the profile line.
    operation(
      'join-pairs',
      {
        ...selectors,
        in: { const: 'relation' },
        to: object({ kind: { const: 'relation' }, property: { const: 'join' } }, ['kind', 'property']),
      },
      ['in', 'at', 'to']
    ),
    // ✅D-MW-81 (S5.2a, P-8 amended to eleven): a list → one `shape` per element; `key` makes it an object.
    // ✅D-MW-87: `missing` is the key of an element that has none (read with `key` only).
    operation(
      'each',
      {
        ...recordSelectors,
        to: ref('propertyTarget'),
        shape: ref('eachTemplate'),
        key: pointer,
        missing: { type: 'string', minLength: 1 },
      },
      ['in', 'at', 'to', 'shape']
    ),
  ];
  // Group endpoint selectors by their value type. Repeating a full nested
  // value schema at every path causes eager validators to expand it thousands
  // of times. Each distinct type is validated once, with all its selectors.
  const typeGroups = new Map();
  function valuePair(target, value) {
    const key = JSON.stringify(value);
    if (!typeGroups.has(key)) typeGroups.set(key, { value, targets: [] });
    typeGroups.get(key).targets.push(target);
  }
  for (const [bodyName, kinds] of Object.entries(groupBy(targetKinds, (k) => k.body))) {
    const variants = objectVariants(bodySchema(bodyName));
    const kind = { enum: [...new Set(kinds.map((k) => k.kind))] };
    for (const variant of variants) {
      for (const [name, value] of Object.entries(variant.properties ?? {}))
        valuePair(
          { properties: { kind, property: { const: name } }, required: ['property'] },
          value
        );
      for (const [pattern, value] of Object.entries(variant.patternProperties ?? {}))
        valuePair(
          { properties: { kind, property: keySchema(pattern) }, required: ['property'] },
          value
        );
    }
    for (const p of pathsByBody[bodyName])
      valuePair({ properties: { kind, path: p.schemaRef }, required: ['path'] }, p.value);
  }
  operations.push({
    ...operation(
      'values',
      {
        ...recordSelectors,
        to: ref('propertyTarget'),
        mapping: { type: 'object' },
        default: data,
        // A blank or empty separator splits on whitespace runs (contracts §3; review-338 B3).
        split: { type: 'string' },
      },
      ['in', 'at', 'to']
    ),
    // ✅D-MW-81 (S5.2a): `split` turns a string into its parts — no `mapping`, no `default`; without it, `mapping` is required.
    if: { required: ['split'] },
    then: { not: { anyOf: [{ required: ['mapping'] }, { required: ['default'] }] } },
    else: { required: ['mapping'] },
    anyOf: [...typeGroups.values()].map(({ value, targets }) => ({
      properties: {
        to: any(targets),
        mapping: { type: 'object', additionalProperties: value },
        default: value,
      },
    })),
  });
  const nonEmpty = { type: 'string', minLength: 1 };
  const declaration = object({ profile: nonEmpty, grammar: nonEmpty }, ['profile', 'grammar']);
  const profile = {
    $schema: model.$schema,
    $id: `https://tatrman.org/schemas/${metadata.version}/profile.schema.json`,
    title: 'TTR profile definition or tree declaration',
    oneOf: [
      declaration,
      object(
        {
          profile: { type: 'string', pattern: anchoredPattern('.+/[0-9]+') },
          grammar: nonEmpty,
          extends: nonEmpty,
          overlay: any(nonEmpty, {
            type: 'object',
            additionalProperties: { type: 'object', additionalProperties: data },
          }),
          writable: { ...boolean, default: false },
          // MW-P5 S5.2c (✅D-MW-89, contracts §2): what a run does with a key no operation consumes — `error` is
          // `ys/unknown-key` (the P3 invariant); `ignore` drops it and reports it once per (file, record kind, key path)
          // in warnings[]. The nearest profile of a chain that declares it decides.
          unknown: { enum: ['error', 'ignore'], default: 'error' },
          // MW-P5 S5.1 (contracts §1, D-14): reader emission data, read by ttr-import only — profile-level flags, not
          // operations. `skeleton` marks every generated cn definition `abstract: true`; `sourceName` is a pointer,
          // relative to each record, whose string is the record's sidecar `sourceName` (default: the record id).
          skeleton: { ...boolean, default: false },
          sourceName: pointer,
          // MW-P5 S5.3 (readers contracts §1, as built): `foreignId` is a pointer, relative to each record, whose string
          // is the record's sidecar `foreignId` (the `xmi` front-end's `/@xmi/uuid`, a UUIDv5 of the element's xmi:id);
          // `cn-from-uml` has no default (review-372 F6): undeclared, nothing is dropped; `false` drops the declaring
          // profile's cn operations, and a cn operation elsewhere in the chain is then an error (✅R372-C).
          foreignId: pointer,
          'cn-from-uml': { ...boolean },
          // MW-P5 S5.2 T4 (⚑MW-P5-S52-1 (d) → ✅D-MW-81): synonyms → `lexicon` documents, one per locale, emitted by
          // ttr-import beside the engine's output. Each entry reads the records at `at` (ids at `id`), keeps those the
          // run emitted as `target`, and turns the elements at `terms` (a list, or a string cut at `split`) into the forms of
          // one `def term` per record and locale; the locale is each element's string at `language` or the constant `locale`.
          lexicon: array(
            {
              ...object(
                {
                  target: canonicalKind,
                  at: pointer,
                  id: pointer,
                  terms: pointer,
                  form: pointer,
                  language: pointer,
                  locale: { type: 'string', pattern: anchoredPattern('[a-z][a-z0-9_]*') },
                  split: { type: 'string', minLength: 1 },
                },
                ['target', 'at', 'id', 'terms'],
              ),
              oneOf: [{ required: ['language'] }, { required: ['locale'] }],
            },
            1,
          ),
          operations: array({
            ...object(
              {
                op: { enum: operations.map((o) => o.properties.op.const) },
                at: pointer,
                files,
                in: canonicalKind,
                kind: any(pointer, canonicalKind),
                id: pointer,
                to: ref('canonicalTarget'),
                mapping: { type: 'object' },
                default: data,
                template: ref('profileTemplate'),
                reason: string,
                by: string,
                shape: ref('eachTemplate'),
                key: pointer,
                split: string,
                unmapped: string,
                missing: string,
                verbatim: { type: 'boolean' },
                as: string,
                required: string,
              },
              ['op']
            ),
            allOf: operations.map((op) => ({
              if: { properties: { op: op.properties.op }, required: ['op'] },
              then: op,
            })),
          }),
        },
        ['profile', 'grammar', 'operations']
      ),
    ],
    $defs: defs,
  };
  return { model, profile, handled: [...handled].sort() };
}
