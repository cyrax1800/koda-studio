import fs from 'node:fs/promises';
import * as vscode from 'vscode';

import { readConfig } from '../config.ts';
import { log } from '../log.ts';
import { implementationsTitle, isImportLine, lensTargets, usagesTitle, type LensTarget } from './symbolFilter.ts';

type Mode = 'usages' | 'implementations';

class UsageLens extends vscode.CodeLens {
  readonly uri: vscode.Uri;
  readonly target: LensTarget;
  readonly mode: Mode;

  constructor(uri: vscode.Uri, target: LensTarget, mode: Mode) {
    const position = new vscode.Position(target.position.line, target.position.character);
    super(new vscode.Range(position, position));
    this.uri = uri;
    this.target = target;
    this.mode = mode;
  }

  get key(): string {
    return `${this.uri.toString()}|${this.target.container}|${this.target.name}|${this.target.kind}|${this.mode}`;
  }
}

const INDEXING_GRACE_MS = 3 * 60_000;
const SEARCH_QUIET_MS = 1500;
const SYMBOLS_QUIET_MS = 500;
const MAX_LENS_CACHE = 2000;
const MAX_FILE_LINE_CACHE = 128;

interface CacheEntry {
  command: vscode.Command;
  generation: number;
}

class LruCache<K, V> {
  private readonly map = new Map<K, V>();
  private readonly maxSize: number;

  constructor(maxSize: number) {
    this.maxSize = maxSize;
  }

  get(key: K): V | undefined {
    const value = this.map.get(key);
    if (value === undefined) return undefined;
    this.map.delete(key);
    this.map.set(key, value);
    return value;
  }

  set(key: K, value: V): void {
    this.map.delete(key);
    this.map.set(key, value);
    if (this.map.size > this.maxSize) {
      const oldest = this.map.keys().next().value;
      if (oldest !== undefined) this.map.delete(oldest);
    }
  }

  delete(key: K): void {
    this.map.delete(key);
  }

  clear(): void {
    this.map.clear();
  }
}

export class UsagesCodeLensProvider implements vscode.CodeLensProvider<UsageLens>, vscode.Disposable {
  private readonly changed = new vscode.EventEmitter<void>();
  private readonly cache = new LruCache<string, CacheEntry>(MAX_LENS_CACHE);
  private readonly fileLines = new LruCache<string, string[]>(MAX_FILE_LINE_CACHE);
  private readonly revalidating = new Set<string>();
  private readonly limiter = new Limiter(2);
  private readonly typing = new TypingTracker();
  private readonly disposables: vscode.Disposable[] = [this.typing];
  private syncedAt = Date.now();
  private generation = 0;

  readonly onDidChangeCodeLenses = this.changed.event;

  constructor() {
    this.disposables.push(
      vscode.workspace.onDidSaveTextDocument((document) => {
        this.fileLines.delete(document.uri.toString());
        if (document.languageId === 'kotlin' || document.languageId === 'java') this.generation++;
      }),
      vscode.workspace.onDidChangeConfiguration((e) => {
        if (e.affectsConfiguration('kodaStudio.codeLens')) this.refresh();
      }),
    );
  }

  onSynced(): void {
    this.syncedAt = Date.now();
    this.refresh();
  }

  refresh(): void {
    this.cache.clear();
    this.fileLines.clear();
    this.changed.fire();
  }

  async provideCodeLenses(document: vscode.TextDocument, token: vscode.CancellationToken): Promise<UsageLens[]> {
    const config = readConfig(document.uri).codeLens;
    if (!config.enabled || document.uri.scheme !== 'file') return [];

    if (!vscode.workspace.getWorkspaceFolder(document.uri)) return [];

    if (!(await this.typing.quiet(SYMBOLS_QUIET_MS, token))) return [];
    const symbols = await vscode.commands.executeCommand<(vscode.DocumentSymbol | vscode.SymbolInformation)[] | undefined>(
      'vscode.executeDocumentSymbolProvider',
      document.uri,
    );
    if (token.isCancellationRequested || !symbols || symbols.length === 0 || !('selectionRange' in symbols[0]!)) return [];
    const targets = lensTargets(symbols as vscode.DocumentSymbol[], (line) =>
      line < document.lineCount ? document.lineAt(line).text : '',
    );

    if (config.maxSymbolsPerFile > 0 && targets.length > config.maxSymbolsPerFile) return [];
    const lenses: UsageLens[] = [];
    for (const target of targets) {
      lenses.push(new UsageLens(document.uri, target, 'usages'));
      if (config.implementations && target.implementable) lenses.push(new UsageLens(document.uri, target, 'implementations'));
    }
    const stale: UsageLens[] = [];
    for (const lens of lenses) {
      const cached = this.cache.get(lens.key);
      if (!cached) continue;
      lens.command = cached.command;
      if (cached.generation !== this.generation) stale.push(lens);
    }
    if (stale.length > 0) void this.revalidate(stale, token);
    return lenses;
  }

  private async revalidate(lenses: UsageLens[], token?: vscode.CancellationToken): Promise<void> {
    const mine = lenses.filter((lens) => !this.revalidating.has(lens.key));
    for (const lens of mine) this.revalidating.add(lens.key);
    let changed = false;
    try {
      await Promise.all(
        mine.map((lens) =>
          this.limiter.run(async () => {
            if (token?.isCancellationRequested) return;
            if (!(await this.typing.quiet(SEARCH_QUIET_MS, token))) return;
            const visible = vscode.window.visibleTextEditors.some((e) => e.document.uri.toString() === lens.uri.toString());
            if (!visible) return;
            const before = this.cache.get(lens.key)?.command.title;
            const command = await this.compute(lens, token).catch(() => undefined);
            if (command && command.title !== before) changed = true;
          }),
        ),
      );
    } finally {
      for (const lens of mine) this.revalidating.delete(lens.key);
    }
    if (changed) this.changed.fire();
  }

  async resolveCodeLens(lens: UsageLens, token: vscode.CancellationToken): Promise<UsageLens> {
    const cached = this.cache.get(lens.key);
    if (cached) {
      lens.command = cached.command;
      return lens;
    }
    try {
      const command = await this.limiter.run(async () =>
        (await this.typing.quiet(SEARCH_QUIET_MS, token)) ? this.compute(lens, token) : undefined,
      );
      lens.command = command ?? { title: '…', command: '' };
    } catch (e) {
      log().debug(`CodeLens for ${lens.target.name} failed: ${String(e)}`);
      lens.command = { title: '…', command: '' };
    }
    return lens;
  }

  private async compute(lens: UsageLens, token?: vscode.CancellationToken): Promise<vscode.Command | undefined> {
    if (token?.isCancellationRequested) return undefined;
    const generation = this.generation;
    const position = lens.range.start;
    const providerCommand = lens.mode === 'usages' ? 'vscode.executeReferenceProvider' : 'vscode.executeImplementationProvider';
    const results =
      (await vscode.commands.executeCommand<(vscode.Location | vscode.LocationLink)[] | undefined>(providerCommand, lens.uri, position)) ??
      [];
    if (token?.isCancellationRequested) return undefined;
    const locations: vscode.Location[] = [];
    for (const raw of results) {
      const location = toLocation(raw);
      if (location.uri.toString() === lens.uri.toString() && location.range.contains(position)) continue;
      if (lens.mode === 'implementations' || !isImportLine(await this.lineText(location))) {
        locations.push(location);
      }
    }
    const command: vscode.Command = {
      title: lens.mode === 'usages' ? usagesTitle(locations.length) : implementationsTitle(locations.length),
      command: locations.length > 0 ? 'editor.action.showReferences' : '',
      arguments: locations.length > 0 ? [lens.uri, position, locations] : undefined,
    };
    const maybeStillIndexing = locations.length === 0 && Date.now() - this.syncedAt < INDEXING_GRACE_MS;
    if (!maybeStillIndexing) this.cache.set(lens.key, { command, generation });
    return command;
  }

  private async lineText(location: vscode.Location): Promise<string> {
    const line = location.range.start.line;
    const key = location.uri.toString();
    const open = vscode.workspace.textDocuments.find((d) => d.uri.toString() === key);
    if (open) return line < open.lineCount ? open.lineAt(line).text : '';
    if (location.uri.scheme !== 'file') return '';
    let lines = this.fileLines.get(key);
    if (!lines) {
      try {
        lines = (await fs.readFile(location.uri.fsPath, 'utf8')).split('\n');
      } catch {
        lines = [];
      }
      this.fileLines.set(key, lines);
    }
    return lines[line] ?? '';
  }

  dispose(): void {
    this.changed.dispose();
    for (const d of this.disposables) d.dispose();
  }
}

function toLocation(value: vscode.Location | vscode.LocationLink): vscode.Location {
  return 'targetUri' in value ? new vscode.Location(value.targetUri, value.targetSelectionRange ?? value.targetRange) : value;
}

class TypingTracker implements vscode.Disposable {
  private lastEdit = 0;
  private readonly subscription = vscode.workspace.onDidChangeTextDocument((e) => {
    if (e.contentChanges.length > 0 && (e.document.languageId === 'kotlin' || e.document.languageId === 'java')) {
      this.lastEdit = Date.now();
    }
  });

  async quiet(ms: number, token?: vscode.CancellationToken): Promise<boolean> {
    for (;;) {
      if (token?.isCancellationRequested) return false;
      const wait = this.lastEdit + ms - Date.now();
      if (wait <= 0) return true;
      const ok = await new Promise<boolean>((resolve) => {
        let sub: vscode.Disposable | undefined;
        const finish = (value: boolean) => {
          clearTimeout(timer);
          sub?.dispose();
          resolve(value);
        };
        const timer = setTimeout(() => finish(true), wait);
        sub = token?.onCancellationRequested(() => finish(false));
      });
      if (!ok) return false;
    }
  }

  dispose(): void {
    this.subscription.dispose();
  }
}

class Limiter {
  private active = 0;
  private readonly queue: (() => void)[] = [];
  private readonly size: number;

  constructor(size: number) {
    this.size = size;
  }

  async run<T>(task: () => Promise<T> | T): Promise<T> {
    if (this.active >= this.size) await new Promise<void>((resolve) => this.queue.push(resolve));
    this.active++;
    try {
      return await task();
    } finally {
      this.active--;
      this.queue.shift()?.();
    }
  }
}
