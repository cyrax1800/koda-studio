export const SymbolKind = {
  File: 0,
  Module: 1,
  Namespace: 2,
  Package: 3,
  Class: 4,
  Method: 5,
  Property: 6,
  Field: 7,
  Constructor: 8,
  Enum: 9,
  Interface: 10,
  Function: 11,
  Variable: 12,
  Constant: 13,
  Object: 18,
  EnumMember: 21,
  Struct: 22,
  TypeParameter: 25,
} as const;

export interface PositionLike {
  line: number;
  character: number;
}

export interface SymbolLike {
  name: string;
  kind: number;
  range: { start: PositionLike };
  selectionRange: { start: PositionLike };
  children?: SymbolLike[];
}

export interface LensTarget {
  name: string;
  kind: number;

  container: string;
  position: PositionLike;

  implementable: boolean;
}

const CONTAINERS = new Set<number>([
  SymbolKind.File,
  SymbolKind.Module,
  SymbolKind.Namespace,
  SymbolKind.Package,
  SymbolKind.Class,
  SymbolKind.Interface,
  SymbolKind.Enum,
  SymbolKind.Struct,
  SymbolKind.Object,
]);

const TYPES = new Set<number>([SymbolKind.Class, SymbolKind.Interface, SymbolKind.Enum, SymbolKind.Struct, SymbolKind.Object]);

const MEMBERS = new Set<number>([SymbolKind.Method, SymbolKind.Function, SymbolKind.Property, SymbolKind.Field, SymbolKind.Constant]);

const OPEN_MODIFIER = /\b(abstract|open|sealed)\b/;

export function lensTargets(symbols: SymbolLike[], lineAt: (line: number) => string): LensTarget[] {
  const targets: LensTarget[] = [];
  const visit = (symbol: SymbolLike, container: string[], parentKind: number | undefined) => {
    if (symbol.name.startsWith('<')) return;
    const companion = symbol.kind === SymbolKind.Object && symbol.name === 'Companion';
    const topLevel = container.length === 0;
    const isTarget =
      !companion &&
      (TYPES.has(symbol.kind) || MEMBERS.has(symbol.kind) || (symbol.kind === SymbolKind.Variable && topLevel));
    if (isTarget) {
      const declaration = stripCommentsAndAnnotations(declarationText(symbol, lineAt));
      const implementable =
        symbol.kind === SymbolKind.Interface ||
        (TYPES.has(symbol.kind) && OPEN_MODIFIER.test(declaration)) ||
        (MEMBERS.has(symbol.kind) && (parentKind === SymbolKind.Interface || /\b(abstract|open)\b/.test(declaration)));
      targets.push({
        name: symbol.name,
        kind: symbol.kind,
        container: container.join('/'),
        position: symbol.selectionRange.start,
        implementable,
      });
    }
    if (CONTAINERS.has(symbol.kind)) {
      for (const child of symbol.children ?? []) visit(child, [...container, symbol.name], symbol.kind);
    }
  };
  for (const symbol of symbols) visit(symbol, [], undefined);
  return targets;
}

function declarationText(symbol: SymbolLike, lineAt: (line: number) => string): string {
  const first = symbol.range.start.line;
  const last = symbol.selectionRange.start.line;
  const lines: string[] = [];
  for (let line = first; line <= last && line - first < 20; line++) {
    const text = lineAt(line);
    lines.push(line === last ? text.slice(0, symbol.selectionRange.start.character) : text);
  }
  return lines.join('\n');
}

export function stripCommentsAndAnnotations(text: string): string {
  const out: string[] = [];
  let i = 0;
  const len = text.length;

  const skipLineComment = () => {
    i += 2;
    while (i < len && text[i] !== '\n') i++;
  };

  const skipBlockComment = () => {
    i += 2;
    let depth = 1;
    while (i < len && depth > 0) {
      if (text[i] === '/' && text[i + 1] === '*') {
        depth++;
        i += 2;
      } else if (text[i] === '*' && text[i + 1] === '/') {
        depth--;
        i += 2;
      } else {
        i++;
      }
    }
  };

  const skipString = () => {
    if (text.startsWith('"""', i)) {
      i += 3;
      while (i < len) {
        if (text.startsWith('"""', i)) {
          i += 3;
          while (i < len && text[i] === '"') i++;
          return;
        }
        i++;
      }
      return;
    }
    const quote = text[i]!;
    i++;
    while (i < len && text[i] !== quote) {
      if (text[i] === '\\') i++;
      i++;
    }
    if (i < len) i++;
  };

  const skipBalanced = (open: string, close: string) => {
    i++;
    let depth = 1;
    while (i < len && depth > 0) {
      const ch = text[i]!;
      if (ch === '/' && text[i + 1] === '/') skipLineComment();
      else if (ch === '/' && text[i + 1] === '*') skipBlockComment();
      else if (ch === '"' || ch === "'") skipString();
      else if (ch === open) {
        depth++;
        i++;
      } else if (ch === close) {
        depth--;
        i++;
      } else {
        i++;
      }
    }
  };

  const skipWhitespace = () => {
    while (i < len && /\s/.test(text[i]!)) i++;
  };

  const skipIdentifier = () => {
    if (i < len && text[i] === '`') {
      i++;
      while (i < len && text[i] !== '`') i++;
      if (i < len) i++;
      return;
    }
    while (i < len && /[\w$]/.test(text[i]!)) i++;
  };

  const skipAnnotationBody = () => {
    skipIdentifier();
    while (i < len && text[i] === '.') {
      i++;
      skipIdentifier();
    }
    skipWhitespace();
    if (i < len && text[i] === '<') {
      skipBalanced('<', '>');
      skipWhitespace();
    }
    if (i < len && text[i] === '(') {
      skipBalanced('(', ')');
    }
  };

  while (i < len) {
    const ch = text[i]!;
    if (ch === '/' && text[i + 1] === '/') {
      skipLineComment();
      out.push(' ');
    } else if (ch === '/' && text[i + 1] === '*') {
      skipBlockComment();
      out.push(' ');
    } else if (ch === '@') {
      i++;
      const start = i;
      skipIdentifier();
      if (i < len && text[i] === ':') {
        i++;
        skipWhitespace();
        if (i < len && text[i] === '[') skipBalanced('[', ']');
        else skipAnnotationBody();
      } else {
        i = start;
        if (i < len && text[i] === '[') skipBalanced('[', ']');
        else skipAnnotationBody();
      }
      out.push(' ');
    } else {
      out.push(ch);
      i++;
    }
  }
  return out.join('');
}

export function usagesTitle(count: number): string {
  if (count === 0) return 'no usages';
  return count === 1 ? '1 usage' : `${count} usages`;
}

export function implementationsTitle(count: number): string {
  if (count === 0) return 'no implementations';
  return count === 1 ? '1 implementation' : `${count} implementations`;
}

export function isImportLine(text: string): boolean {
  return /^\s*import\s/.test(text);
}
