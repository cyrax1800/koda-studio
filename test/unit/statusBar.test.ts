import { describe, expect, it, vi } from 'vitest';

const createdItems: Array<{
  id: string;
  name?: string;
  command?: string;
  text: string;
  tooltip?: string;
  backgroundColor?: unknown;
  shown: boolean;
  disposed: boolean;
  show: () => void;
  hide: () => void;
  dispose: () => void;
}> = [];

vi.mock('vscode', () => ({
  StatusBarAlignment: { Left: 1, Right: 2 },
  ThemeColor: class ThemeColor {
    readonly id: string;
    constructor(id: string) {
      this.id = id;
    }
  },
  window: {
    createStatusBarItem: (id: string) => {
      const item = {
        id,
        text: '',
        shown: false,
        disposed: false,
        show() {
          this.shown = true;
        },
        hide() {
          this.shown = false;
        },
        dispose() {
          this.disposed = true;
        },
      };
      createdItems.push(item);
      return item;
    },
  },
}));

import { describe as describeServer, moduleName, ServerStatusBar, StatusBar } from '../../src/ui/statusBar.ts';
import type { KotlinServer, ServerProgress, ServerState } from '../../src/server/languageClient.ts';
import type { SyncService, SyncState } from '../../src/sync/syncService.ts';

describe('moduleName', () => {
  it('extracts module segment from dotted ids', () => {
    expect(moduleName('myapp.features.feature_home.prodDebug')).toBe('feature_home');
    expect(moduleName('app.main')).toBe('app');
    expect(moduleName('solo')).toBe('solo');
  });
});

describe('describe', () => {
  it('describes server states and progress', () => {
    expect(describeServer('stopped', undefined)).toBeUndefined();
    expect(describeServer('failed', undefined)?.text).toBe('$(error) Kotlin: stopped');
    expect(describeServer('starting', undefined)?.text).toBe('$(loading~spin) Kotlin: starting…');
    expect(describeServer('running', undefined)?.text).toBe('$(loading~spin) Kotlin: loading project…');
    expect(describeServer('running', { state: 'indexing', indexed: 10, toIndex: 100 })?.text).toBe(
      '$(loading~spin) Kotlin: indexing 10/100',
    );
    expect(describeServer('running', { state: 'ready', indexed: 100, toIndex: 100, preparing: 'app.core.ui.debug', modulesPrepared: 5 })?.text).toBe(
      '$(loading~spin) Kotlin: preparing ui (5 modules)',
    );
    expect(describeServer('running', { state: 'ready', indexed: 100, toIndex: 100, analyzing: 'Main.kt' })?.text).toBe(
      '$(loading~spin) Kotlin: analyzing Main.kt',
    );
    expect(describeServer('running', { state: 'ready', indexed: 100, toIndex: 100 })?.text).toBe('$(check) Kotlin');
    expect(describeServer('running', { state: 'failed', indexed: 0, toIndex: 0, message: 'boom' })?.tooltip).toContain('boom');
  });

  it('appends busy status when waitingFor is set', () => {
    const busy = describeServer('running', { state: 'indexing', indexed: 5, toIndex: 20 }, 'completing…');
    expect(busy?.text).toBe('$(loading~spin) Kotlin: completing… (indexing 5/20)');
    const ready = describeServer('running', { state: 'ready', indexed: 20, toIndex: 20 }, 'completing…');
    expect(ready?.text).toBe('$(loading~spin) Kotlin: completing…');
  });
});

describe('StatusBar and ServerStatusBar', () => {
  it('updates on state change and disposes its subscription', () => {
    createdItems.length = 0;
    let listener: ((state: SyncState) => void) | undefined;
    let subDisposed = false;
    const service = {
      state: { kind: 'idle' } as SyncState,
      lastModel: () => undefined,
      onDidChangeState: (fn: (state: SyncState) => void) => {
        listener = fn;
        return {
          dispose: () => {
            subDisposed = true;
          },
        };
      },
    } as unknown as SyncService;

    const bar = new StatusBar(service);
    const item = createdItems[0]!;
    expect(item.shown).toBe(true);
    expect(item.text).toBe('$(sync) Android');

    listener!({ kind: 'synced', variant: 'prodDebug', problems: 0, at: Date.now() });
    expect(item.text).toBe('$(check) Koda: prodDebug');

    listener!({ kind: 'failed', message: 'broken' });
    expect(item.text).toBe('$(error) Koda: sync failed');
    expect(item.backgroundColor).toBeDefined();

    bar.dispose();
    expect(subDisposed).toBe(true);
    expect(item.disposed).toBe(true);
  });

  it('hides ServerStatusBar when stopped and disposes all listeners', () => {
    createdItems.length = 0;
    let disposedCount = 0;
    const makeEvent = () => () => ({ dispose: () => void disposedCount++ });
    let state: ServerState = 'stopped';
    let progress: ServerProgress | undefined;
    let stateCb: (() => void) | undefined;
    const server = {
      get state() {
        return state;
      },
      get progress() {
        return progress;
      },
      waitingFor: undefined,
      onDidChangeState: (cb: () => void) => {
        stateCb = cb;
        return { dispose: () => void disposedCount++ };
      },
      onDidChangeProgress: makeEvent(),
      onDidChangeWaiting: makeEvent(),
    } as unknown as KotlinServer;

    const bar = new ServerStatusBar(server);
    const item = createdItems[0]!;
    expect(item.shown).toBe(false);

    state = 'running';
    progress = { state: 'ready', indexed: 1, toIndex: 1 };
    stateCb!();
    expect(item.shown).toBe(true);
    expect(item.text).toBe('$(check) Kotlin');

    bar.dispose();
    expect(disposedCount).toBe(3);
    expect(item.disposed).toBe(true);
  });
});
