import { spawn, type ChildProcess } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

import type { GenerateSources } from '../config.ts';
import { findJavaRuntime } from '../gradle/javaHome.ts';
import type { ProjectModel } from '../gradle/modelTypes.ts';
import { runSync, SyncCancelled } from '../gradle/syncRunner.ts';
import { DEFAULT_JVM_ARGS } from '../server/jvmArgs.ts';
import { toModulesJson } from '../server/modulesJson.ts';

const VERSION = '0.2.0';
const home = path.resolve(__dirname, '..');

function log(message: string): void {
  process.stderr.write(`[koda] ${message}\n`);
}

function option(name: string): string | undefined {
  const i = process.argv.indexOf(name);
  return i >= 0 ? process.argv[i + 1] : undefined;
}

function readLibrarySources(): 'download' | 'cached' | 'off' {
  const value = process.env.KODA_LIBRARY_SOURCES;
  if (value === 'off' || value === 'cached' || value === 'download') return value;
  return 'download';
}

function readAndroidSdkSources(): boolean {
  return /^(1|true|yes)$/i.test(process.env.KODA_ANDROID_SDK_SOURCES ?? '');
}

function splitArgs(input: string): string[] {
  const args: string[] = [];
  let current = '';
  let quote: '"' | "'" | undefined;
  for (let i = 0; i < input.length; i++) {
    const ch = input[i]!;
    if (quote) {
      if (ch === '\\' && quote === '"' && i + 1 < input.length) current += input[++i]!;
      else if (ch === quote) quote = undefined;
      else current += ch;
    } else if (ch === '"' || ch === "'") {
      quote = ch;
    } else if (ch === '\\' && i + 1 < input.length) {
      current += input[++i]!;
    } else if (/\s/.test(ch)) {
      if (current.length > 0) {
        args.push(current);
        current = '';
      }
    } else {
      current += ch;
    }
  }
  if (current.length > 0) args.push(current);
  return args;
}

function convertModel(modelFile: string, modulesFile: string): number {
  const model = JSON.parse(fs.readFileSync(modelFile, 'utf8')) as ProjectModel;
  const librarySources = readLibrarySources();
  const androidSdkSources = readAndroidSdkSources();
  const { modules, warnings, missingLibraries } = toModulesJson(model, { librarySources, androidSdkSources });
  for (const warning of warnings) log(`warning: ${warning}`);
  if (missingLibraries > 0) log(`${missingLibraries} library jars are missing from the Gradle cache.`);
  const temp = `${modulesFile}.tmp`;
  fs.writeFileSync(temp, JSON.stringify(modules));
  fs.renameSync(temp, modulesFile);
  return modules.length;
}

async function sync(root: string, dataDir: string, modulesFile: string, signal: AbortSignal): Promise<void> {
  const java = await findJavaRuntime(process.env.KODA_GRADLE_JAVA_HOME || undefined, root, 'KODA_GRADLE_JAVA_HOME');
  const generate = (process.env.KODA_GENERATE as GenerateSources | undefined) ?? 'light';
  const librarySources = readLibrarySources();
  const gradleArguments = splitArgs(process.env.KODA_GRADLE_ARGS ?? '');
  log(`Syncing ${root} with Gradle (Java ${java.version} from ${java.source}, generate=${generate}); this can take minutes.`);
  const started = Date.now();
  const modelPath = await runSync(
    {
      extensionPath: home,
      projectDir: root,
      outFile: path.join(dataDir, 'model.json'),
      variant: process.env.KODA_VARIANT || undefined,
      generate,
      gradleArguments,
      java,
      stopDaemon: true,
      downloadSources: librarySources === 'download',
    },
    {
      progress: (message) => log(message),
      phase: (name) => log(`phase: ${name}`),
      warning: (message) => log(`warning: ${message}`),
      output: () => undefined,
    },
    signal,
  );
  const count = convertModel(modelPath, modulesFile);
  log(`Sync finished in ${((Date.now() - started) / 1000).toFixed(1)}s: ${count} modules.`);
}

function staleModel(modelFile: string): boolean {
  if (!fs.existsSync(modelFile)) return false;
  try {
    const model = JSON.parse(fs.readFileSync(modelFile, 'utf8')) as ProjectModel;
    const { missingLibraries } = toModulesJson(model, {
      librarySources: readLibrarySources(),
      androidSdkSources: readAndroidSdkSources(),
    });
    if (missingLibraries > 0) log(`${missingLibraries} library jars of the last sync are gone from the Gradle cache; syncing again.`);
    return missingLibraries > 0;
  } catch (e) {
    log(`Ignoring unreadable ${modelFile}: ${String(e)}`);
    return false;
  }
}

async function main(): Promise<void> {
  if (process.argv.includes('--version') || process.argv.includes('-v')) {
    process.stdout.write(`koda-lsp ${VERSION} (node)\n`);
    return;
  }

  const root = path.resolve(option('--root') ?? process.cwd());
  const dataDir = path.join(root, '.gradle', 'koda');
  fs.mkdirSync(dataDir, { recursive: true });
  const modelFile = path.join(dataDir, 'model.json');
  const modulesFile = path.join(dataDir, 'modules.json');

  if (process.argv.includes('--convert-only')) {
    if (!fs.existsSync(modelFile)) throw new Error(`Model file not found at ${modelFile}`);
    const count = convertModel(modelFile, modulesFile);
    log(`Converted ${modelFile} -> ${modulesFile} (${count} modules).`);
    return;
  }

  const syncAbort = new AbortController();
  let server: ChildProcess | undefined;
  for (const sig of ['SIGTERM', 'SIGINT', 'SIGHUP'] as const) {
    process.on(sig, () => {
      if (server) server.kill(sig);
      else syncAbort.abort();
    });
  }

  if (process.argv.includes('--sync') || !fs.existsSync(modulesFile) || staleModel(modelFile)) {
    await sync(root, dataDir, modulesFile, syncAbort.signal);
  }

  const launcher = path.join(home, 'server', 'kotlin-lsp', 'bin', process.platform === 'win32' ? 'kotlin-lsp.bat' : 'kotlin-lsp');
  if (!fs.existsSync(launcher)) throw new Error(`Kotlin server not found at ${launcher}. Run "npm run build:lsp".`);
  const java = await findJavaRuntime(process.env.KODA_JAVA_HOME || undefined, root, 'KODA_JAVA_HOME');
  const jvmArgs = process.env.KODA_JVM_ARGS ?? DEFAULT_JVM_ARGS.join(' ');
  log(`Starting the Kotlin server for ${root} with Java ${java.version} (${java.source})`);

  server = spawn(launcher, [], {
    cwd: root,
    env: { ...process.env, JAVA_HOME: java.home, JAVA_OPTS: jvmArgs },
    stdio: 'inherit',
  });
  server.on('exit', (code, signal) => process.exit(code ?? (signal ? 1 : 0)));
}

main().catch((e: unknown) => {
  if (e instanceof SyncCancelled) {
    log('Sync cancelled');
    process.exit(130);
  }
  log(`Couldn't start: ${e instanceof Error ? e.message : String(e)}`);
  process.exit(1);
});
