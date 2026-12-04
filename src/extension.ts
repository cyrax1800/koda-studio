import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import * as vscode from 'vscode';

import { UsagesCodeLensProvider } from './codelens/usagesCodeLens.ts';
import { disposeLog, log } from './log.ts';
import { KotlinServer } from './server/languageClient.ts';
import { findAndroidRoot } from './sync/androidRoot.ts';
import { appVariant, SyncService } from './sync/syncService.ts';
import { watchBuildOutputs, watchGradleFiles } from './sync/watchers.ts';
import { ServerStatusBar, StatusBar } from './ui/statusBar.ts';

export interface KodaApi {
  syncService: SyncService | undefined;
  server: KotlinServer | undefined;
  codeLens: UsagesCodeLensProvider;
}

let activeServer: KotlinServer | undefined;
let activeService: SyncService | undefined;

export async function activate(context: vscode.ExtensionContext): Promise<KodaApi> {
  const lenses = new UsagesCodeLensProvider();
  context.subscriptions.push(lenses, vscode.languages.registerCodeLensProvider({ language: 'kotlin', scheme: 'file' }, lenses));

  const folder = findAndroidRoot();
  const service = folder ? new SyncService(context, folder) : undefined;
  const server = folder && service ? new KotlinServer(context, folder, service.modulesFile) : undefined;
  const withService = (action: (s: SyncService) => unknown) => () => {
    if (!service) {
      void vscode.window.showInformationMessage('No Android Gradle project found in this workspace.');
      return;
    }
    return action(service);
  };

  context.subscriptions.push(
    vscode.commands.registerCommand('kodaStudio.sync', withService((s) => s.sync({ reason: 'command' }))),
    vscode.commands.registerCommand('kodaStudio.generateSources', withService((s) => s.sync({ generate: 'full', reason: 'generate sources' }))),
    vscode.commands.registerCommand('kodaStudio.selectVariant', withService((s) => selectVariant(s))),
    vscode.commands.registerCommand('kodaStudio.showLog', () => log().show()),
    vscode.commands.registerCommand('kodaStudio.restartServer', withService(() => server?.restart())),
    vscode.commands.registerCommand('kodaStudio.rebuildIndex', withService(() => server?.rebuildIndex())),

    vscode.commands.registerCommand('kodaStudio.smartCompletion', async () => {
      await server?.requestSmartCompletion();
      await vscode.commands.executeCommand('editor.action.triggerSuggest');
    }),
    vscode.commands.registerCommand('kodaStudio.statusMenu', withService((s) => statusMenu(s))),
    vscode.commands.registerCommand('kodaStudio.showServerLog', () => server?.showOutput()),
    vscode.commands.registerCommand('kodaStudio.clearCaches', withService((s) => server && clearCaches(s, server))),
  );
  const api: KodaApi = { syncService: service, server, codeLens: lenses };
  if (!service || !server) return api;
  activeService = service;
  activeServer = server;

  log().info(`Android Gradle project: ${service.root}`);
  void warnAboutOtherKotlinServers();
  context.subscriptions.push(
    service,
    new StatusBar(service),
    new ServerStatusBar(server),
    watchGradleFiles(service),
    watchBuildOutputs(service),
    server,
    service.onDidSync(() => {
      lenses.onSynced();
      void (server.state === 'stopped' ? server.start() : server.restart()).catch(() => undefined);
    }),
  );

  if (!service.lastModel()) {
    void service.sync({ reason: 'first open' });
    return api;
  }
  service.refreshFromModel('startup');
  if (service.missingLibraries > 0) {
    log().warn(`${service.missingLibraries} libraries are missing from the Gradle cache; syncing again.`);
    void service.sync({ reason: 'libraries missing from the Gradle cache' });
  } else {
    void server.start().catch(() => undefined);
    void gradleFilesNewerThan(service.root, service.modelFile).then((newer) => {
      if (!newer) return;
      const syncNow = 'Sync Now';
      void vscode.window.showInformationMessage('Gradle files have changed since the last Android sync.', syncNow).then((choice) => {
        if (choice === syncNow) void service.sync({ reason: 'Gradle files changed while closed' });
      });
    });
  }
  return api;
}

export async function deactivate(): Promise<void> {
  const server = activeServer;
  const service = activeService;
  activeServer = undefined;
  activeService = undefined;
  await server?.stop();
  await service?.shutdown();
  disposeLog();
}

async function warnAboutOtherKotlinServers(): Promise<void> {
  const others = ['jetbrains.kotlin-server', 'jetbrains.intellij-server'].filter((id) => vscode.extensions.getExtension(id));
  if (others.length === 0) return;
  const show = 'Show Extensions';
  const choice = await vscode.window.showWarningMessage(
    'Koda Studio runs its own Kotlin language server. Disable "Kotlin by JetBrains" and "Java and Kotlin by IntelliJ IDEA" ' +
      'for this workspace so two servers don\'t analyze the same files.',
    show,
  );
  if (choice === show) await vscode.commands.executeCommand('workbench.extensions.search', others.map((id) => `@id:${id}`).join(' '));
}

async function selectVariant(service: SyncService): Promise<void> {
  const model = service.lastModel();
  if (!model) {
    void vscode.window.showInformationMessage('Sync the project once to see its build variants.');
    return;
  }
  const apps = model.projects.filter((p) => p.android?.projectType === 'APPLICATION');
  const source = apps[0] ?? model.projects.find((p) => p.android);
  const variants = source?.android?.variants ?? [];
  const current = appVariant(model);
  const picked = await vscode.window.showQuickPick(
    variants.map((v) => ({
      label: v.name,
      description: [v.productFlavors.join(' + '), v.buildType].filter(Boolean).join(' · '),
      detail: v.name === current ? 'current' : undefined,
    })),
    { title: `Build variant${source ? ` of ${source.path}` : ''}`, placeHolder: current },
  );
  if (!picked || picked.label === current) return;
  await vscode.workspace.getConfiguration('kodaStudio', service.folder.uri).update('variant', picked.label, vscode.ConfigurationTarget.Workspace);
  await service.sync({ reason: `variant ${picked.label}` });
}

async function statusMenu(service: SyncService): Promise<void> {
  const items: (vscode.QuickPickItem & { command: string })[] = [
    { label: '$(sync) Sync Project with Gradle Files', command: 'kodaStudio.sync' },
    { label: '$(list-selection) Select Build Variant…', command: 'kodaStudio.selectVariant' },
    { label: '$(gear) Generate Sources (including KSP/kapt)', command: 'kodaStudio.generateSources' },
    { label: '$(output) Show Sync Log', command: 'kodaStudio.showLog' },
    { label: '$(debug-restart) Restart Kotlin Server', command: 'kodaStudio.restartServer' },
    { label: '$(trash) Rebuild Kotlin Index', command: 'kodaStudio.rebuildIndex' },
    { label: '$(clear-all) Clear Caches and Restart…', command: 'kodaStudio.clearCaches' },
  ];
  if (service.running) items.unshift({ label: '$(stop) Cancel Sync', command: 'kodaStudio.cancelSync' });
  const picked = await vscode.window.showQuickPick(items, { title: 'Koda Studio' });
  if (!picked) return;
  if (picked.command === 'kodaStudio.cancelSync') service.cancel();
  else await vscode.commands.executeCommand(picked.command);
}

async function clearCaches(service: SyncService, server: KotlinServer): Promise<void> {
  const index = { label: '$(database) Kotlin index', description: 'Re-index the project and libraries; keeps the Gradle sync', detail: server.indexDir };
  const all = { label: '$(clear-all) Kotlin index and Gradle sync', description: 'As a first open: sync with Gradle, then index everything', detail: service.dataDir };
  const picked = await vscode.window.showQuickPick([index, all], { title: 'Koda: Clear Caches and Restart', placeHolder: 'What to clear' });
  if (!picked) return;
  await server.stop();
  fs.rmSync(server.indexDir, { recursive: true, force: true });
  log().info(`Cleared the Kotlin index at ${server.indexDir}`);
  if (service.running) {
    service.cancel();
    await service.waitForIdle();
  }
  if (picked === all) {
    service.clearData();
    log().info(`Cleared the Gradle sync data at ${service.dataDir}`);
    await service.sync({ reason: 'caches cleared' });
    return;
  }
  await server.start();
}

async function gradleFilesNewerThan(root: string, modelFile: string): Promise<boolean> {
  let modelTime: number;
  try {
    modelTime = (await fsp.stat(modelFile)).mtimeMs;
  } catch {
    return true;
  }
  const names = new Set(['build.gradle', 'build.gradle.kts', 'settings.gradle', 'settings.gradle.kts', 'gradle.properties']);
  const stack = [root];
  let visited = 0;
  while (stack.length > 0 && visited < 5000) {
    const dir = stack.pop()!;
    visited++;
    let entries: fs.Dirent[];
    try {
      entries = await fsp.readdir(dir, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const entry of entries) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) {
        if (!entry.name.startsWith('.') && entry.name !== 'build' && entry.name !== 'node_modules' && entry.name !== 'src') stack.push(full);
      } else if (names.has(entry.name) || entry.name.endsWith('.versions.toml')) {
        try {
          if ((await fsp.stat(full)).mtimeMs > modelTime) return true;
        } catch {

        }
      }
    }
  }
  return false;
}
