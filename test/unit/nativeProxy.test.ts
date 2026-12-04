import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';

const PROXY_BIN = path.resolve(process.cwd(), 'server', 'koda-lsp');
const hasProxy = process.platform !== 'win32' && fs.existsSync(PROXY_BIN);

interface RpcMessage {
  jsonrpc: string;
  id?: number | string;
  method?: string;
  params?: unknown;
  result?: unknown;
  error?: unknown;
}

class LspClient {
  private buf = Buffer.alloc(0);
  private nextId = 1;
  private pending = new Map<number, (msg: RpcMessage) => void>();
  public notifications: RpcMessage[] = [];
  private notifWaiters: Array<{ pred: (m: RpcMessage) => boolean; resolve: (m: RpcMessage) => void }> = [];

  readonly proc: ChildProcessWithoutNullStreams;

  constructor(proc: ChildProcessWithoutNullStreams) {
    this.proc = proc;
    proc.stdout.on('data', (chunk: Buffer) => {
      this.buf = Buffer.concat([this.buf, chunk]);
      this.drain();
    });
  }

  private drain(): void {
    for (;;) {
      const headerEnd = this.buf.indexOf('\r\n\r\n');
      if (headerEnd === -1) return;
      const header = this.buf.subarray(0, headerEnd).toString('ascii');
      const m = /content-length:\s*(\d+)/i.exec(header);
      if (!m) return;
      const len = Number(m[1]);
      const bodyStart = headerEnd + 4;
      if (this.buf.length < bodyStart + len) return;
      const body = this.buf.subarray(bodyStart, bodyStart + len).toString('utf8');
      this.buf = this.buf.subarray(bodyStart + len);
      const msg = JSON.parse(body) as RpcMessage;
      if (msg.id !== undefined && msg.method === undefined && typeof msg.id === 'number') {
        const resolve = this.pending.get(msg.id);
        if (resolve) {
          this.pending.delete(msg.id);
          resolve(msg);
        }
      } else {
        this.notifications.push(msg);
        for (let i = this.notifWaiters.length - 1; i >= 0; i--) {
          if (this.notifWaiters[i]!.pred(msg)) {
            const w = this.notifWaiters.splice(i, 1)[0]!;
            w.resolve(msg);
          }
        }
      }
    }
  }

  send(msg: RpcMessage): void {
    const payload = Buffer.from(JSON.stringify(msg), 'utf8');
    const frame = Buffer.concat([Buffer.from(`Content-Length: ${payload.length}\r\n\r\n`, 'ascii'), payload]);
    this.proc.stdin.write(frame);
  }

  request(method: string, params: unknown): Promise<RpcMessage> {
    const id = this.nextId++;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`Timed out waiting for ${method}`));
      }, 10_000);
      this.pending.set(id, (msg) => {
        clearTimeout(timer);
        resolve(msg);
      });
      this.send({ jsonrpc: '2.0', id, method, params });
    });
  }

  notify(method: string, params: unknown): void {
    this.send({ jsonrpc: '2.0', method, params });
  }

  waitNotification(pred: (m: RpcMessage) => boolean, timeoutMs = 10_000): Promise<RpcMessage> {
    const existing = this.notifications.find(pred);
    if (existing) return Promise.resolve(existing);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Timed out waiting for notification')), timeoutMs);
      this.notifWaiters.push({
        pred,
        resolve: (m) => {
          clearTimeout(timer);
          resolve(m);
        },
      });
    });
  }

  async close(): Promise<void> {
    try {
      await this.request('shutdown', null);
      this.notify('exit', null);
    } catch {
      this.proc.kill('SIGTERM');
    }
    await new Promise<void>((resolve) => {
      if (this.proc.exitCode !== null) return resolve();
      const t = setTimeout(() => {
        this.proc.kill('SIGKILL');
        resolve();
      }, 3000);
      this.proc.once('exit', () => {
        clearTimeout(t);
        resolve();
      });
    });
  }
}

const tempDirs: string[] = [];
afterEach(() => {
  while (tempDirs.length > 0) {
    const d = tempDirs.pop()!;
    fs.rmSync(d, { recursive: true, force: true });
  }
});

function makeProject(): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'koda-proxy-test-'));
  tempDirs.push(dir);
  fs.mkdirSync(path.join(dir, 'src', 'demo'), { recursive: true });
  fs.writeFileSync(
    path.join(dir, 'src', 'demo', 'UserRepository.kt'),
    [
      'package demo',
      '',
      'typealias UserId = Long',
      '',
      'enum class Role { ADMIN, MEMBER }',
      '',
      'data class UserModel(val id: UserId, val name: String)',
      '',
      'interface UserRepository {',
      '    suspend fun findById(id: UserId): UserModel?',
      '    companion object {',
      '        const val DEFAULT_LIMIT = 20',
      '    }',
      '}',
      '',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(dir, 'src', 'demo', 'Helper.java'),
    [
      'package demo;',
      '',
      'public class JavaHelper {',
      '    public static String formatName(String input) { return input; }',
      '}',
      '',
    ].join('\n'),
  );
  fs.writeFileSync(
    path.join(dir, 'src', 'demo', 'Main.kt'),
    [
      'package app',
      '',
      'import demo.UserRepository',
      '',
      'class MainScreen(private val repo: UserRepository) {',
      '    fun load() {',
      '        val ref = UserMo',
      '    }',
      '}',
      '',
    ].join('\n'),
  );
  return dir;
}

describe.skipIf(!hasProxy)('native C++20 hybrid LSP proxy', () => {
  it('serves instant initialize, documentSymbol, workspace/symbol, fallback definition, and auto-import completion', async () => {
    const root = makeProject();
    const indexDir = path.join(root, '.index');
    const proc = spawn(PROXY_BIN, ['--no-backend', '--root', root]);
    const client = new LspClient(proc);
    try {
      const t0 = performance.now();
      const init = await client.request('initialize', {
        rootUri: `file://${root}`,
        workspaceFolders: [{ uri: `file://${root}`, name: 'test' }],
        initializationOptions: { indexDir },
        capabilities: {},
      });
      const initMs = performance.now() - t0;
      expect(initMs).toBeLessThan(1000);
      const result = init.result as { capabilities: Record<string, unknown>; serverInfo: { name: string } };
      expect(result.serverInfo.name).toBe('koda-lsp');
      expect(result.capabilities.workspaceSymbolProvider).toBe(true);
      expect(result.capabilities.documentSymbolProvider).toBe(true);

      client.notify('initialized', {});

      const repoFile = path.join(root, 'src', 'demo', 'UserRepository.kt');
      const repoUri = `file://${repoFile}`;
      const repoText = fs.readFileSync(repoFile, 'utf8');
      client.notify('textDocument/didOpen', {
        textDocument: { uri: repoUri, languageId: 'kotlin', version: 1, text: repoText },
      });

      const docSyms = await client.request('textDocument/documentSymbol', {
        textDocument: { uri: repoUri },
      });
      const syms = docSyms.result as Array<{ name: string; children?: Array<{ name: string }> }>;
      expect(syms.map((s) => s.name)).toEqual(['UserId', 'Role', 'UserModel', 'UserRepository']);
      const repoSym = syms.find((s) => s.name === 'UserRepository')!;
      expect(repoSym.children?.map((c) => c.name)).toContain('findById');
      expect(repoSym.children?.map((c) => c.name)).toContain('Companion');

      client.notify('textDocument/didChange', {
        textDocument: { uri: repoUri, version: 2 },
        contentChanges: [
          {
            range: { start: { line: 14, character: 0 }, end: { line: 14, character: 0 } },
            text: '\nfun liveAddedFn(): Int = 1\n',
          },
        ],
      });
      const docSymsAfterEdit = await client.request('textDocument/documentSymbol', {
        textDocument: { uri: repoUri },
      });
      const syms2 = docSymsAfterEdit.result as Array<{ name: string }>;
      expect(syms2.map((s) => s.name)).toContain('liveAddedFn');

      await new Promise((r) => setTimeout(r, 100));

      const wsSyms = await client.request('workspace/symbol', { query: 'UserRepo' });
      const wsList = wsSyms.result as Array<{ name: string; location: { uri: string } }>;
      expect(wsList.some((s) => s.name === 'UserRepository')).toBe(true);

      const javaSyms = await client.request('workspace/symbol', { query: 'JavaHelper' });
      const javaList = javaSyms.result as Array<{ name: string }>;
      expect(javaList.some((s) => s.name === 'JavaHelper')).toBe(true);

      const mainFile = path.join(root, 'src', 'demo', 'Main.kt');
      const mainUri = `file://${mainFile}`;
      client.notify('textDocument/didOpen', {
        textDocument: { uri: mainUri, languageId: 'kotlin', version: 1, text: fs.readFileSync(mainFile, 'utf8') },
      });

      const def = await client.request('textDocument/definition', {
        textDocument: { uri: mainUri },
        position: { line: 4, character: 40 },
      });
      const defLocs = def.result as Array<{ uri: string; range: { start: { line: number } } }>;
      expect(defLocs.length).toBeGreaterThan(0);
      expect(defLocs[0]!.uri).toBe(repoUri);
      expect(defLocs[0]!.range.start.line).toBe(8);

      const comp = await client.request('textDocument/completion', {
        textDocument: { uri: mainUri },
        position: { line: 6, character: 24 },
      });
      const compList = comp.result as {
        isIncomplete: boolean;
        items: Array<{ label: string; additionalTextEdits?: Array<{ newText: string }> }>;
      };
      expect(compList.isIncomplete).toBe(true);
      const userModel = compList.items.find((i) => i.label === 'UserModel');
      expect(userModel).toBeDefined();
      expect(userModel?.additionalTextEdits?.[0]?.newText).toBe('import demo.UserModel\n');

      expect(fs.existsSync(path.join(indexDir, 'koda-fast-symbols.bin'))).toBe(true);
    } finally {
      await client.close();
    }
  });

  it('hands off semantic requests to backend after async boot while keeping documentSymbol and workspace/symbol in C++', async () => {
    const root = makeProject();
    const mockBackend = path.join(root, 'mock-lsp.mjs');
    fs.writeFileSync(
      mockBackend,
      [
        '#!/usr/bin/env node',
        'let buf = Buffer.alloc(0);',
        'const send = (obj) => {',
        '  const b = Buffer.from(JSON.stringify(obj), "utf8");',
        '  process.stdout.write(`Content-Length: ${b.length}\\r\\n\\r\\n`);',
        '  process.stdout.write(b);',
        '};',
        'process.stdin.on("data", (chunk) => {',
        '  buf = Buffer.concat([buf, chunk]);',
        '  for (;;) {',
        '    const end = buf.indexOf("\\r\\n\\r\\n");',
        '    if (end === -1) return;',
        '    const m = /content-length:\\s*(\\d+)/i.exec(buf.subarray(0, end).toString("ascii"));',
        '    const len = Number(m[1]);',
        '    if (buf.length < end + 4 + len) return;',
        '    const msg = JSON.parse(buf.subarray(end + 4, end + 4 + len).toString("utf8"));',
        '    buf = buf.subarray(end + 4 + len);',
        '    if (msg.method === "initialize") {',
        '      setTimeout(() => send({ jsonrpc: "2.0", id: msg.id, result: { capabilities: {} } }), 250);',
        '    } else if (msg.method === "textDocument/didOpen") {',
        '      send({ jsonrpc: "2.0", method: "koda/status", params: { state: "ready", syncedUri: msg.params.textDocument.uri } });',
        '    } else if (msg.method === "textDocument/hover") {',
        '      send({ jsonrpc: "2.0", id: msg.id, result: { contents: { kind: "markdown", value: "from-k2-backend" } } });',
        '    } else if (msg.method === "shutdown") {',
        '      send({ jsonrpc: "2.0", id: msg.id, result: null });',
        '    } else if (msg.method === "exit") {',
        '      process.exit(0);',
        '    }',
        '  }',
        '});',
      ].join('\n'),
    );
    fs.chmodSync(mockBackend, 0o755);

    const proc = spawn(PROXY_BIN, ['--proxy', '--root', root, '--server-cmd', mockBackend]);
    const client = new LspClient(proc);
    try {
      const t0 = performance.now();
      await client.request('initialize', {
        rootUri: `file://${root}`,
        workspaceFolders: [{ uri: `file://${root}`, name: 'test' }],
        capabilities: {},
      });
      expect(performance.now() - t0).toBeLessThan(150);

      const mainFile = path.join(root, 'src', 'demo', 'Main.kt');
      const mainUri = `file://${mainFile}`;
      client.notify('initialized', {});
      client.notify('textDocument/didOpen', {
        textDocument: { uri: mainUri, languageId: 'kotlin', version: 1, text: fs.readFileSync(mainFile, 'utf8') },
      });

      const earlyHover = await client.request('textDocument/hover', {
        textDocument: { uri: mainUri },
        position: { line: 4, character: 8 },
      });
      expect(earlyHover.result).toBeNull();

      const status = await client.waitNotification(
        (m) => m.method === 'koda/status' && (m.params as { state?: string })?.state === 'ready',
      );
      expect((status.params as { syncedUri?: string }).syncedUri).toBe(mainUri);

      const warmHover = await client.request('textDocument/hover', {
        textDocument: { uri: mainUri },
        position: { line: 4, character: 8 },
      });
      expect((warmHover.result as { contents: { value: string } }).contents.value).toBe('from-k2-backend');

      const docSyms = await client.request('textDocument/documentSymbol', {
        textDocument: { uri: mainUri },
      });
      expect((docSyms.result as Array<{ name: string }>).map((s) => s.name)).toEqual(['MainScreen']);
    } finally {
      await client.close();
    }
  });
});
