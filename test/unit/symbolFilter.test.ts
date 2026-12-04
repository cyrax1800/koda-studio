import { describe, expect, it } from 'vitest';

import {
  implementationsTitle,
  isImportLine,
  lensTargets,
  stripCommentsAndAnnotations,
  SymbolKind,
  usagesTitle,
  type SymbolLike,
} from '../../src/codelens/symbolFilter.ts';

const at = (line: number, character = 0) => ({ line, character });

function symbol(name: string, kind: number, line: number, children: SymbolLike[] = [], nameColumn = 6): SymbolLike {
  return { name, kind, range: { start: at(line) }, selectionRange: { start: at(line, nameColumn) }, children };
}

const source = [
  'package demo',
  'interface Repository {',
  '  fun load(): String',
  '}',
  'abstract class Base {',
  '  abstract fun render()',
  '  fun helper() {}',
  '  companion object {',
  '    const val KEY = "k"',
  '  }',
  '}',
  'val topLevel = 1',
  'fun main() { val local = 2 }',
];
const lineAt = (line: number) => source[line] ?? '';

const symbols: SymbolLike[] = [
  symbol('Repository', SymbolKind.Interface, 1, [symbol('load', SymbolKind.Method, 2)]),
  symbol('Base', SymbolKind.Class, 4, [
    symbol('render', SymbolKind.Method, 5, [], 15),
    symbol('helper', SymbolKind.Method, 6),
    symbol('Companion', SymbolKind.Object, 7, [symbol('KEY', SymbolKind.Constant, 8, [], 14)]),
  ], 15),
  symbol('topLevel', SymbolKind.Variable, 11, [], 4),
  symbol('main', SymbolKind.Function, 12, [symbol('local', SymbolKind.Variable, 12, [], 17)], 4),
];

describe('lensTargets', () => {
  it('picks declarations, recursing only into type-like containers', () => {
    expect(lensTargets(symbols, lineAt).map((t) => `${t.container}/${t.name}`)).toEqual([
      '/Repository',
      'Repository/load',
      '/Base',
      'Base/render',
      'Base/helper',
      'Base/Companion/KEY',
      '/topLevel',
      '/main',
    ]);
  });

  it('marks interfaces and abstract/open declarations as implementable', () => {
    const implementable = lensTargets(symbols, lineAt)
      .filter((t) => t.implementable)
      .map((t) => t.name);
    expect(implementable).toEqual(['Repository', 'load', 'Base', 'render']);
  });

  it('ignores anonymous symbols', () => {
    expect(lensTargets([symbol('<anonymous>', SymbolKind.Object, 0)], lineAt)).toEqual([]);
  });

  it('ignores open/abstract/sealed inside comments and annotations', () => {
    const lines = [
      '/** An open and abstract helper class */',
      '@Deprecated("use sealed variant instead")',
      'class PlainClass {',
      '  // open fun notActuallyOpen',
      '  @Suppress("open", "abstract")',
      '  fun plainMethod() {}',
      '  /* outer /* sealed */ comment */',
      '  @[Ann1 Ann2("open")]',
      '  open fun realOpen() {}',
      '}',
      '@file:Suppress("sealed")',
      'sealed class RealSealed',
    ];
    const syms: SymbolLike[] = [
      {
        name: 'PlainClass',
        kind: SymbolKind.Class,
        range: { start: at(0) },
        selectionRange: { start: at(2, 6) },
        children: [
          { name: 'plainMethod', kind: SymbolKind.Method, range: { start: at(3) }, selectionRange: { start: at(5, 6) } },
          { name: 'realOpen', kind: SymbolKind.Method, range: { start: at(6) }, selectionRange: { start: at(8, 11) } },
        ],
      },
      { name: 'RealSealed', kind: SymbolKind.Class, range: { start: at(10) }, selectionRange: { start: at(11, 13) } },
    ];
    const result = lensTargets(syms, (l) => lines[l] ?? '');
    expect(result.map((t) => [t.name, t.implementable])).toEqual([
      ['PlainClass', false],
      ['plainMethod', false],
      ['realOpen', true],
      ['RealSealed', true],
    ]);
  });
});

describe('stripCommentsAndAnnotations', () => {
  it('strips line, block, nested comments and complex annotations', () => {
    expect(stripCommentsAndAnnotations('// open\n/* abstract /* sealed */ */\n@get:MyAnn<Foo>(a = "open", b = """sealed""")\nclass ').trim()).toBe('class');
    expect(stripCommentsAndAnnotations('@Deprecated("x")\nopen class ').trim()).toBe('open class');
  });
});

describe('titles and imports', () => {
  it('formats counts', () => {
    expect([0, 1, 7].map(usagesTitle)).toEqual(['no usages', '1 usage', '7 usages']);
    expect([0, 1, 3].map(implementationsTitle)).toEqual(['no implementations', '1 implementation', '3 implementations']);
  });

  it('recognizes import lines', () => {
    expect(isImportLine('import com.demo.Base')).toBe(true);
    expect(isImportLine('  import com.demo.Base as B')).toBe(true);
    expect(isImportLine('val important = Base()')).toBe(false);
  });
});
