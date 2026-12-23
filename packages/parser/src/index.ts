// SPDX-License-Identifier: Apache-2.0
import { parseFile } from './walker.js';
import type { ParseResult } from './ast.js';

export { parseString, parseFile } from './walker.js';
export { parseYamlDocument } from './yaml/index.js';
export type { YamlParseResult } from './yaml/index.js';
export { DiagnosticCode } from './diagnostics.js';
export { TAG_REGISTRY, resolveTag, EXPRESSION_TAG_REGISTRY, resolveExpressionTag } from './tag-registry.js';
export { conceptKeyword, conceptProperty, conceptRef, conceptEntry, embeddedBlockLocation } from './concept.js';
export type { TagEntry } from './tag-registry.js';
export { sqlPosToFile, fileToSqlOffset } from './sql-position.js';
export type { SqlTokenPos } from './sql-position.js';
export { attachTrivia } from './cst/attach.js';
export type { Trivia, TriviaKind } from './cst/trivia.js';
export type {
  Document,
  Definition,
  ModelDirective,
  SourceLocation,
  ParseError,
  ParseResult,
  ProjectDef,
  TableDef,
  ViewDef,
  ColumnDef,
  IndexDef,
  ConstraintDef,
  FkDef,
  ProcedureDef,
  EntityDef,
  AttributeDef,
  RelationDef,
  Er2dbEntityDef,
  Er2dbAttributeDef,
  Er2dbRelationDef,
  QueryDef,
  RoleDef,
  Er2cncRoleDef,
  PropertyValue,
  StringValue,
  TripleStringValue,
  TaggedBlockValue,
  SqlDialect,
  LanguageKind,
  NumberValue,
  BoolValue,
  NullValue,
  IdValue,
  ListValue,
  ObjectValue,
  ObjectEntry,
  FunctionCallValue,
  Reference,
  LocalizedString,
  LocalizedStringList,
  DataType,
  SimpleDataType,
  StructuredDataType,
  IndexType,
  ConstraintType,
  QueryLanguage,
  ParameterDirection,
  SearchBlock,
  MatchMethod,
  LexiconEntryDef,
  LexiconBlock,
  SemanticsBlock,
  SemanticsValue,
  SecurityBlock,
  SecurityStatement,
  OwnStatement,
  ClassifyStatement,
  GrantStatement,
  MaskStatement,
  ValueLabels,
  ParameterDef,
  BindingProperty,
  BindingPropertyBareId,
  BindingPropertyBlock,
  BindingColumnEntry,
  BindingColumnValue,
  ImportDecl,
  PackageDecl,
  GraphBlock,
  GraphLayout,
  AreaDef,
  SchemaDef,
  MdDomainDef,
  RestrictClause,
  RangeLiteral,
  DomainMember,
  DimensionDef,
  MdMapDef,
  CalcRef,
  CalcArg,
  HierarchyDef,
  HierarchyLevel,
  MeasureDef,
  AggregationSpec,
  CubeletDef,
  CrossRef,
  Md2DbCubeletDef,
  Md2DbDomainDef,
  Md2DbMapDef,
  Md2ErCubeletDef,
  ShapeSpec,
  AttrColumnBinding,
  MeasureColumnBinding,
  JournalingSpec,
  WorldDef,
  EngineDef,
  ExecutorDef,
  StorageDef,
  WorldSchemaDef,
  WorldSchemaField,
  AttributeTransition,
  PropertyNode,
  AutomationKind,
  AutoValue,
  AutoDurationValue,
  AutoTaggedValue,
  AutoCallValue,
  AutoStarValue,
  AutoObjectValue,
  AutoListValue,
  AutoEntry,
  AutoTransition,
  AutoSet,
  AutoBody,
  AutomationDef,
  IdentityDef,
  GrantDef,
  DeploymentDef,
  ClientDef,
  ProcessDef,
  StepDef,
  ConceptStereotype,
  ConceptSpelling,
  ConceptBindingKind,
  ConceptRefKey,
  ExpressionLanguage,
  EmbeddedBlock,
  ConceptParticipant,
  ConceptDescriptionProperty,
  ConceptLabelProperty,
  ConceptTagsProperty,
  ConceptRefProperty,
  ConceptFromProperty,
  ConceptUntilProperty,
  ConceptPerProperty,
  ConceptGroundsProperty,
  ConceptInvolvesProperty,
  ConceptPeriodProperty,
  ConceptExtentProperty,
  ConceptBasisProperty,
  ConceptValueSpaceProperty,
  ConceptDefinitionProperty,
  ConceptMembersProperty,
  ConceptFilterProperty,
  ConceptLexiconProperty,
  ConceptTargetProperty,
  ConceptEntry,
  ConceptProperty,
  ConceptBody,
  ConceptDef,
  ConceptSugar,
  ConceptBindingDef,
} from './ast.js';

export async function parseDirectory(rootPath: string, recursive = true): Promise<ParseResult[]> {
  const fs = await import('fs/promises');

  const results: ParseResult[] = [];

  async function walk(dir: string): Promise<void> {
    let entries;
    try {
      entries = await fs.readdir(dir, { withFileTypes: true });
    } catch {
      return;
    }

    for (const entry of entries) {
      if (entry.isDirectory()) {
        if (entry.name === '.modeler') continue;
        if (entry.name === 'node_modules') continue;
        if (entry.name === '.git') continue;
        if (recursive) {
          await walk(dir + '/' + entry.name);
        }
      } else if (entry.isFile() && entry.name.endsWith('.ttrm')) {
        const result = await parseFile(dir + '/' + entry.name);
        results.push(result);
      }
    }
  }

  await walk(rootPath);
  return results;
}
export { decodeTtrString, encodeTtrString } from './strings.js';

export { decimalText } from './yaml/numbers.js';
