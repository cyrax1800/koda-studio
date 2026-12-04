import { spawn } from 'node:child_process';
import path from 'node:path';
import readline from 'node:readline';

import type { GenerateSources } from '../config.ts';
import type { JavaRuntime } from './javaHome.ts';

export interface SyncRequest {
  extensionPath: string;
  projectDir: string;
  outFile: string;
  variant: string | undefined;
  generate: GenerateSources;
  gradleArguments: string[];
  java: JavaRuntime;

  stopDaemon?: boolean;

  downloadSources?: boolean;
}

export interface SyncListener {
  progress(message: string): void;
  phase(name: string, tasks: string[]): void;
  warning(message: string): void;
  output(line: string): void;
}

export interface SyncEvent {
  event: 'phase' | 'progress' | 'model' | 'warning' | 'error' | 'done';
  name?: string;
  message?: string;
  stage?: string;
  path?: string;
  tasks?: string[];
}

export class SyncCancelled extends Error {
  constructor() {
    super('Sync cancelled');
  }
}

export function syncArguments(request: SyncRequest): string[] {
  return [
    '-jar',
    path.join(request.extensionPath, 'server', 'koda-sync.jar'),
    '--project-dir',
    request.projectDir,
    '--init-script',
    path.join(request.extensionPath, 'gradle', 'koda.init.gradle'),
    '--out',
    request.outFile,
    '--generate',
    request.generate,
    ...(request.variant ? ['--variant', request.variant] : []),
    ...(request.java.explicit ? ['--java-home', request.java.home] : []),
    ...(request.stopDaemon ? ['--stop-daemon'] : []),
    ...(request.downloadSources ? ['--download-sources'] : []),
    ...request.gradleArguments.flatMap((a) => ['--gradle-arg', a]),
  ];
}

export function parseEvent(line: string): SyncEvent | undefined {
  if (!line.startsWith('{')) return undefined;
  try {
    const value = JSON.parse(line) as SyncEvent;
    return typeof value.event === 'string' ? value : undefined;
  } catch {
    return undefined;
  }
}

export function runSync(request: SyncRequest, listener: SyncListener, signal: AbortSignal): Promise<string> {
  if (signal.aborted) return Promise.reject(new SyncCancelled());
  return new Promise((resolve, reject) => {
    const child = spawn(request.java.java, syncArguments(request), {
      cwd: request.projectDir,
      env: { ...process.env, JAVA_HOME: request.java.home },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    let modelPath: string | undefined;
    let error: string | undefined;
    let cancelled = false;
    let settled = false;
    let killTimer: NodeJS.Timeout | undefined;
    const onAbort = () => {
      cancelled = true;
      child.kill('SIGTERM');
      killTimer = setTimeout(() => child.kill('SIGKILL'), 15_000);
      killTimer.unref();
    };
    signal.addEventListener('abort', onAbort, { once: true });

    const stdoutRl = readline.createInterface({ input: child.stdout });
    stdoutRl.on('line', (line) => {
      const event = parseEvent(line);
      if (!event) {
        listener.output(line);
        return;
      }
      switch (event.event) {
        case 'progress':
          if (event.message) listener.progress(event.message);
          break;
        case 'phase':
          listener.phase(event.name ?? '', event.tasks ?? []);
          break;
        case 'model':
        case 'done':
          modelPath = event.path ?? modelPath;
          break;
        case 'warning':
          listener.warning(event.message ?? '');
          break;
        case 'error':
          error = `${event.stage ? `${event.stage}: ` : ''}${event.message ?? 'unknown error'}`;
          break;
      }
    });
    const stderrRl = readline.createInterface({ input: child.stderr });
    stderrRl.on('line', (line) => listener.output(line));

    const cleanup = () => {
      signal.removeEventListener('abort', onAbort);
      if (killTimer) {
        clearTimeout(killTimer);
        killTimer = undefined;
      }
      stdoutRl.close();
      stderrRl.close();
    };

    child.on('error', (e) => {
      if (settled) return;
      settled = true;
      cleanup();
      reject(new Error(`Could not start ${request.java.java}: ${e.message}`));
    });
    child.on('close', (code) => {
      if (settled) return;
      settled = true;
      cleanup();
      if (cancelled) reject(new SyncCancelled());
      else if (code === 0 && modelPath) resolve(modelPath);
      else reject(new Error(error ?? `Sync exited with code ${code}`));
    });
  });
}
