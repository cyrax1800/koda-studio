import { spawn, type ChildProcess } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import * as vscode from 'vscode';
import { CloseAction, ErrorAction, LanguageClient, State, type LanguageClientOptions, type ServerOptions } from 'vscode-languageclient/node';

import { readConfig } from '../config.ts';
import { findJavaRuntime } from '../gradle/javaHome.ts';
import { log } from '../log.ts';

export type ServerState = 'stopped' | 'starting' | 'running' | 'failed';

export interface ServerProgress {
  state: 'loading' | 'indexing' | 'ready' | 'failed';
  indexed: number;
  toIndex: number;

  analyzing?: string;

  message?: string;

  restartRecommended?: boolean;

  preparing?: string;

  modulesPrepared?: number;
}

export class KotlinServer implements vscode.Disposable {
  private client: LanguageClient | undefined;
  private serverProcess: ChildProcess | undefined;
  private lifecycle: Promise<void> = Promise.resolve();
  private disposed = false;
  private readonly stateEmitter = new vscode.EventEmitter<ServerState>();
  private readonly progressEmitter = new vscode.EventEmitter<ServerProgress>();
  private _progress: ServerProgress | undefined;
  private _state: ServerState = 'stopped';

  private stopping = false;
  private crashes: number[] = [];

  private lastIndexRestart = 0;
  private readonly outputChannel = vscode.window.createOutputChannel('Kotlin Language Server', { log: true });

  readonly onDidChangeState = this.stateEmitter.event;
  readonly onDidChangeProgress = this.progressEmitter.event;

  private readonly waiting = new Map<number, string>();
  private nextWait = 0;
  private readonly waitingEmitter = new vscode.EventEmitter<void>();
  readonly onDidChangeWaiting = this.waitingEmitter.event;

  get waitingFor(): string | undefined {
    return [...this.waiting.values()].at(-1);
  }

  private track<T>(label: string, result: vscode.ProviderResult<T>): vscode.ProviderResult<T> {
    if (!result || typeof (result as Thenable<T>).then !== 'function') return result;
    const id = this.nextWait++;
    const timer = setTimeout(() => {
      this.waiting.set(id, label);
      this.waitingEmitter.fire();
    }, 300);
    const done = () => {
      clearTimeout(timer);
      if (this.waiting.delete(id)) this.waitingEmitter.fire();
    };
    return Promise.resolve(result as Thenable<T>).finally(done);
  }

  get progress(): ServerProgress | undefined {
    return this._progress;
  }

  showOutput(): void {
    this.outputChannel.show(true);
  }

  private readonly context: vscode.ExtensionContext;
  private readonly folder: vscode.WorkspaceFolder;
  private readonly modulesFile: string;

  private readonly sourceWatcher: vscode.FileSystemWatcher;

  constructor(context: vscode.ExtensionContext, folder: vscode.WorkspaceFolder, modulesFile: string) {
    this.context = context;
    this.folder = folder;
    this.modulesFile = modulesFile;
    this.sourceWatcher = vscode.workspace.createFileSystemWatcher(new vscode.RelativePattern(folder, '**/*.{kt,java}'));
  }

  async requestSmartCompletion(): Promise<void> {
    if (this.client?.isRunning()) await this.client.sendNotification('koda/smartCompletion');
  }

  get state(): ServerState {
    return this._state;
  }

  get indexDir(): string {
    if (this.context.storageUri) return path.join(this.context.storageUri.fsPath, 'kotlin-index');
    const hash = createHash('sha256').update(this.folder.uri.fsPath).digest('hex').slice(0, 16);
    return path.join(this.context.globalStorageUri.fsPath, 'kotlin-index', hash);
  }

  private enqueue<T>(op: () => Promise<T>): Promise<T> {
    const next = this.lifecycle.then(op, op);
    this.lifecycle = next.then(
      () => undefined,
      () => undefined,
    );
    return next;
  }

  start(): Promise<void> {
    return this.enqueue(() => this.startUnlocked());
  }

  restart(): Promise<void> {
    return this.enqueue(async () => {
      await this.stopUnlocked();
      await this.startUnlocked();
    });
  }

  rebuildIndex(): Promise<void> {
    return this.enqueue(async () => {
      await this.stopUnlocked();
      fs.rmSync(this.indexDir, { recursive: true, force: true });
      log().info(`Deleted the Kotlin index at ${this.indexDir}`);
      await this.startUnlocked();
    });
  }

  stop(): Promise<void> {
    return this.enqueue(() => this.stopUnlocked());
  }

  private async startUnlocked(): Promise<void> {
    if (this.disposed || this.client?.isRunning() || !fs.existsSync(this.modulesFile)) return;
    await this.doStart();
  }

  private async stopUnlocked(): Promise<void> {
    const client = this.client;
    this.client = undefined;
    if (client && client.state !== State.Stopped) {
      this.stopping = true;
      try {
        await client.stop(10_000);
      } catch (e) {
        log().warn(`Stopping the Kotlin server failed: ${String(e)}`);
      } finally {
        this.stopping = false;
      }
    }
    const server = this.serverProcess;
    this.serverProcess = undefined;
    if (server && !(await exited(server, 5_000))) {
      log().warn(`The Kotlin server (pid ${server.pid}) didn't exit; killing it.`);
      server.kill('SIGKILL');
    }
    this._progress = undefined;
    this.setState('stopped');
  }

  private async doStart(): Promise<void> {
    this.setState('starting');
    try {
      const config = readConfig(this.folder.uri);
      const java = await findJavaRuntime(config.server.javaHome, this.folder.uri.fsPath, 'kodaStudio.server.javaHome', 21);
      const launcher = path.join(this.context.extensionPath, 'server', 'kotlin-lsp', 'bin', process.platform === 'win32' ? 'kotlin-lsp.bat' : 'kotlin-lsp');
      if (!fs.existsSync(launcher)) throw new Error(`Kotlin server not found at ${launcher}. Run "npm run build:lsp".`);
      if (process.platform !== 'win32') ensureExecutable(launcher);
      const nativeProxy = path.join(this.context.extensionPath, 'server', process.platform === 'win32' ? 'koda-lsp.exe' : 'koda-lsp');
      const useProxy = process.platform !== 'win32' && fs.existsSync(nativeProxy);
      if (useProxy) ensureExecutable(nativeProxy);
      fs.mkdirSync(this.indexDir, { recursive: true });
      const jvmArgs = [...config.server.jvmArgs];
      if (java.version >= 24 && !jvmArgs.some((a) => a.startsWith('--sun-misc-unsafe-memory-access='))) {
        jvmArgs.push('--sun-misc-unsafe-memory-access=allow');
      }
      log().info(
        `Starting the Kotlin server${useProxy ? ' via native C++ proxy' : ''} with Java ${java.version} (${java.source}), ${jvmArgs.join(' ')}`,
      );

      const serverOptions: ServerOptions = async () => {
        const command = useProxy ? nativeProxy : launcher;
        const args = useProxy ? ['--proxy', '--root', this.folder.uri.fsPath, '--server-cmd', launcher] : [];
        const child = spawn(command, args, {
          cwd: this.folder.uri.fsPath,
          env: { ...process.env, JAVA_HOME: java.home, JAVA_OPTS: jvmArgs.join(' ') },
        });
        this.serverProcess = child;
        return child;
      };
      const clientOptions: LanguageClientOptions = {
        documentSelector: [
          { scheme: 'file', language: 'kotlin' },

          { scheme: 'file', language: 'java', pattern: `${escapeGlob(this.indexDir)}/decompiled/**/*.java` },
        ],
        workspaceFolder: this.folder,
        outputChannel: this.outputChannel,
        initializationOptions: {
          modulesFile: this.modulesFile,
          indexDir: this.indexDir,
          composeStability: config.composeStability,
          namedArguments: config.namedArguments,
          parameterNameHints: config.parameterNameHints,
        },
        synchronize: { fileEvents: this.sourceWatcher },
        middleware: {
          provideCompletionItem: (document, position, context, token, next) =>
            this.track('completing…', next(document, position, context, token)),
          provideDefinition: (document, position, token, next) => this.track('finding the declaration…', next(document, position, token)),
          provideImplementation: (document, position, token, next) =>
            this.track('finding implementations…', next(document, position, token)),
          provideHover: (document, position, token, next) => this.track('loading the documentation…', next(document, position, token)),
        },

        uriConverters: {
          code2Protocol: (uri) => uri.toString(true),
          protocol2Code: (value) => vscode.Uri.parse(value),
        },
        errorHandler: {
          error: () => ({ action: ErrorAction.Continue }),
          closed: () => {
            if (this.stopping) return { action: CloseAction.DoNotRestart, handled: true };

            const now = Date.now();
            this.crashes = [...this.crashes.filter((t) => now - t < 180_000), now];
            log().warn('The Kotlin server stopped unexpectedly; see the "Kotlin Language Server" output.');
            if (this.crashes.length <= 3) return { action: CloseAction.Restart, handled: true };
            this.setState('failed');
            return {
              action: CloseAction.DoNotRestart,
              message: 'The Kotlin server keeps stopping. See the "Kotlin Language Server" output, then run "Koda: Restart Kotlin Server".',
            };
          },
        },
      };
      const client = new LanguageClient('kodaStudio.kotlin', 'Kotlin Language Server', serverOptions, clientOptions);
      this.client = client;
      this._progress = undefined;
      client.onNotification('koda/status', (progress: ServerProgress) => {
        this._progress = progress;
        this.progressEmitter.fire(progress);
        if (progress.state === 'ready' && progress.restartRecommended && Date.now() - this.lastIndexRestart > 10 * 60_000) {
          this.lastIndexRestart = Date.now();
          log().info('Indexing of libraries finished; restarting the Kotlin server once so analysis uses the complete index.');
          void this.restart().catch(() => undefined);
        }
      });
      await client.start();
      this.setState('running');
    } catch (e) {
      this.setState('failed');
      log().error(`Kotlin server failed to start: ${e instanceof Error ? e.message : String(e)}`);
      throw e;
    }
  }

  private setState(state: ServerState): void {
    this._state = state;
    if (!this.disposed) this.stateEmitter.fire(state);
  }

  async dispose(): Promise<void> {
    if (this.disposed) return;
    this.disposed = true;
    await this.stop();
    this.stateEmitter.dispose();
    this.progressEmitter.dispose();
    this.waitingEmitter.dispose();
    this.sourceWatcher.dispose();
    this.outputChannel.dispose();
  }
}

function escapeGlob(value: string): string {
  return value.replace(/\\/g, '/').replace(/[*?{}[\]()!]/g, (ch) => (ch === ']' ? '[\\]]' : `[${ch}]`));
}

function ensureExecutable(file: string): void {
  try {
    const mode = fs.statSync(file).mode;
    if ((mode & 0o111) === 0) fs.chmodSync(file, mode | 0o755);
  } catch (e) {
    log().warn(`Could not make ${file} executable: ${String(e)}`);
  }
}

function exited(child: ChildProcess, timeoutMs: number): Promise<boolean> {
  if (child.exitCode !== null || child.signalCode !== null) return Promise.resolve(true);
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      child.off('exit', onExit);
      resolve(false);
    }, timeoutMs);
    const onExit = () => {
      clearTimeout(timer);
      resolve(true);
    };
    child.once('exit', onExit);
  });
}
