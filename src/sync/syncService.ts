import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import * as vscode from 'vscode';

import { readConfig, type GenerateSources } from '../config.ts';
import { findJavaRuntime } from '../gradle/javaHome.ts';
import type { ProjectModel, SyncProblem } from '../gradle/modelTypes.ts';
import { runSync, SyncCancelled } from '../gradle/syncRunner.ts';
import { log } from '../log.ts';
import { toModulesJson } from '../server/modulesJson.ts';
import { runningDaemons, stopDaemons } from './daemons.ts';

export type SyncState =
  | { kind: 'idle' }
  | { kind: 'syncing'; message: string }
  | { kind: 'synced'; variant: string | undefined; problems: number; at: number }
  | { kind: 'failed'; message: string };

export class SyncService implements vscode.Disposable {
  readonly folder: vscode.WorkspaceFolder;
  private readonly context: vscode.ExtensionContext;
  private readonly stateEmitter = new vscode.EventEmitter<SyncState>();
  private readonly syncedEmitter = new vscode.EventEmitter<{ modulesChanged: boolean }>();
  private current: Promise<boolean> | undefined;
  private abort: AbortController | undefined;
  private lastWrittenHash: string | undefined;
  private _missingLibraries = 0;
  private model: ProjectModel | undefined;
  private _state: SyncState = { kind: 'idle' };
  private disposed = false;
  private readonly startedDaemons: Set<number>;

  readonly onDidChangeState = this.stateEmitter.event;

  readonly onDidSync = this.syncedEmitter.event;

  constructor(context: vscode.ExtensionContext, folder: vscode.WorkspaceFolder) {
    this.context = context;
    this.folder = folder;
    this.startedDaemons = new Set(context.workspaceState.get<number[]>(DAEMONS_KEY, []));
  }

  get state(): SyncState {
    return this._state;
  }

  get root(): string {
    return this.folder.uri.fsPath;
  }

  get dataDir(): string {
    return path.join(this.root, '.gradle', 'koda');
  }

  get modelFile(): string {
    return path.join(this.dataDir, 'model.json');
  }

  get modulesFile(): string {
    return path.join(this.dataDir, 'modules.json');
  }

  get missingLibraries(): number {
    return this._missingLibraries;
  }

  get running(): boolean {
    return this.current !== undefined;
  }

  lastModel(): ProjectModel | undefined {
    if (!this.model && fs.existsSync(this.modelFile)) {
      try {
        this.model = JSON.parse(fs.readFileSync(this.modelFile, 'utf8')) as ProjectModel;
      } catch (e) {
        log().warn(`Ignoring unreadable ${this.modelFile}: ${String(e)}`);
      }
    }
    return this.model;
  }

  sync(options: { generate?: GenerateSources; reason: string }): Promise<boolean> {
    if (this.current) return this.current;
    const run = this.runSync(options).finally(() => {
      this.current = undefined;
      this.abort = undefined;
    });
    this.current = run;
    return run;
  }

  cancel(): void {
    this.abort?.abort();
  }

  async waitForIdle(): Promise<void> {
    await this.current?.catch(() => undefined);
  }

  refreshFromModel(reason: string): void {
    if (this.running) return;
    const model = this.lastModel();
    if (!model) return;
    if (this.writeModulesJson(model) && this._missingLibraries === 0) {
      log().info(`Updated modules.json (${reason})`);
      this.syncedEmitter.fire({ modulesChanged: true });
    }
  }

  private async runSync(options: { generate?: GenerateSources; reason: string }): Promise<boolean> {
    const config = readConfig(this.folder.uri);
    const generate = options.generate ?? config.generateSources;
    const firstSync = !this.lastModel();
    const previousState = this._state;
    const stopDaemon = config.stopGradleDaemon === 'always' || (config.stopGradleDaemon === 'afterFirstSync' && firstSync);
    this.abort = new AbortController();
    const signal = this.abort.signal;
    const started = Date.now();
    log().info(`Sync started (${options.reason}), variant=${config.variant ?? '<default>'}, generate=${generate}`);
    const daemonsBefore = runningDaemons();
    const rememberDaemons = () => {
      for (const pid of runningDaemons()) if (!daemonsBefore.has(pid)) this.startedDaemons.add(pid);
      void this.context.workspaceState.update(DAEMONS_KEY, [...this.startedDaemons]);
    };

    return vscode.window.withProgress<boolean>(
      { location: vscode.ProgressLocation.Notification, title: 'Koda: syncing', cancellable: true },
      async (progress, token) => {
        const cancelSub = token.onCancellationRequested(() => this.abort?.abort());
        const report = (message: string) => {
          progress.report({ message });
          this.setState({ kind: 'syncing', message });
        };
        report('starting Gradle…');
        try {
          const java = await findJavaRuntime(config.javaHome, this.root);
          log().info(`Using Java ${java.version} from ${java.source}: ${java.home}`);
          const modelPath = await runSync(
            {
              extensionPath: this.context.extensionPath,
              projectDir: this.root,
              outFile: this.modelFile,
              variant: config.variant,
              generate,
              gradleArguments: config.gradleArguments,
              java,
              stopDaemon,
              downloadSources: config.librarySources === 'download',
            },
            {
              progress: (message) => report(message),
              phase: (name, tasks) => {
                log().info(`Phase: ${name}${tasks.length ? ` (${tasks.length} tasks)` : ''}`);
                if (name === 'generate') report('generating sources…');
                if (name === 'stop-daemon') report('stopping the Gradle daemon to free memory for indexing…');
              },
              warning: (message) => log().warn(message),
              output: (line) => log().trace(line),
            },
            signal,
          );
          const model = JSON.parse(fs.readFileSync(modelPath, 'utf8')) as ProjectModel;
          this.model = model;
          const modulesChanged = this.writeModulesJson(model);
          const problems = collectProblems(model);
          for (const problem of problems) log().warn(`${problem.project ?? ''} [${problem.stage}] ${problem.message}`);
          const variant = appVariant(model);
          this.setState({ kind: 'synced', variant, problems: problems.length, at: Date.now() });
          log().info(`Sync finished in ${((Date.now() - started) / 1000).toFixed(1)}s, ${problems.length} problems`);
          if (problems.length > 0) {
            void showProblems(`Android sync finished with ${problems.length} problem(s).`);
          }
          this.syncedEmitter.fire({ modulesChanged });
          return true;
        } catch (e) {
          if (e instanceof SyncCancelled) {
            log().info('Sync cancelled');
            if (previousState.kind === 'synced') {
              this.setState(previousState);
            } else if (this.model) {
              this.setState({
                kind: 'synced',
                variant: appVariant(this.model),
                problems: collectProblems(this.model).length,
                at: this.modelMtime(),
              });
            } else {
              this.setState({ kind: 'idle' });
            }
            return false;
          }
          const message = e instanceof Error ? e.message : String(e);
          log().error(`Sync failed: ${message}`);
          this.setState({ kind: 'failed', message });
          void showProblems(`Android sync failed: ${firstLine(message)}`);
          return false;
        } finally {
          cancelSub.dispose();
        }
      },
    ).then((ok) => {
      rememberDaemons();
      return ok;
    });
  }

  private modelMtime(): number {
    try {
      return fs.statSync(this.modelFile).mtimeMs;
    } catch {
      return Date.now();
    }
  }

  async stopStartedDaemons(): Promise<void> {
    if (this.startedDaemons.size === 0) return;
    const stopped = stopDaemons(this.startedDaemons);
    if (stopped.length > 0) log().info(`Stopped ${stopped.length} JVM daemon(s) started by Koda syncs: ${stopped.join(', ')}`);
    this.startedDaemons.clear();
    await this.context.workspaceState.update(DAEMONS_KEY, []);
  }

  clearData(): void {
    this.model = undefined;
    this.lastWrittenHash = undefined;
    fs.rmSync(this.dataDir, { recursive: true, force: true });
    this.setState({ kind: 'idle' });
  }

  private writeModulesJson(model: ProjectModel): boolean {
    const config = readConfig(this.folder.uri);
    const { modules, warnings, missingLibraries } = toModulesJson(model, {
      librarySources: config.librarySources,
      androidSdkSources: config.androidSdkSources,
    });
    for (const warning of warnings) log().warn(warning);
    this._missingLibraries = missingLibraries;
    const text = JSON.stringify(modules);
    const hash = createHash('sha256').update(text).digest('hex');
    if (this.lastWrittenHash === undefined && fs.existsSync(this.modulesFile)) {
      this.lastWrittenHash = createHash('sha256').update(fs.readFileSync(this.modulesFile, 'utf8')).digest('hex');
    }
    if (hash === this.lastWrittenHash) return false;
    fs.mkdirSync(this.dataDir, { recursive: true });
    const temp = `${this.modulesFile}.tmp`;
    fs.writeFileSync(temp, text);
    fs.renameSync(temp, this.modulesFile);
    this.lastWrittenHash = hash;
    return true;
  }

  private setState(state: SyncState): void {
    this._state = state;
    if (!this.disposed) this.stateEmitter.fire(state);
  }

  async shutdown(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    this.abort?.abort();
    if (readConfig(this.folder.uri).stopDaemonsOnClose) await this.stopStartedDaemons();
    this.stateEmitter.dispose();
    this.syncedEmitter.dispose();
  }

  dispose(): Promise<void> {
    return this.shutdown();
  }
}

const DAEMONS_KEY = 'koda.startedDaemons';

function collectProblems(model: ProjectModel): SyncProblem[] {
  return [...model.problems, ...model.projects.flatMap((p) => p.extras?.problems ?? [])];
}

export function appVariant(model: ProjectModel): string | undefined {
  const apps = model.projects.filter((p) => p.android?.projectType === 'APPLICATION');
  return (apps[0] ?? model.projects.find((p) => p.android))?.android?.selectedVariant;
}

async function showProblems(message: string): Promise<void> {
  const show = 'Show Log';
  if ((await vscode.window.showWarningMessage(message, show)) === show) log().show();
}

function firstLine(text: string): string {
  const line = text.split('\n')[0] ?? text;
  return line.length > 300 ? `${line.slice(0, 300)}…` : line;
}
