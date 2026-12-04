import fs from 'node:fs';
import path from 'node:path';
import * as vscode from 'vscode';

const SETTINGS_FILES = ['settings.gradle', 'settings.gradle.kts'];
const BUILD_FILES = ['build.gradle', 'build.gradle.kts'];
const PROJECT_MARKER =
  /com\.android\.(application|library|dynamic-feature|test|tools\.build|kotlin\.multiplatform\.library)|android[.-](application|library)|\bagp\s*=|org\.jetbrains\.kotlin\.(jvm|android|multiplatform)|kotlin\s*\(\s*["'](jvm|android|multiplatform)["']\s*\)|kotlin[.-](jvm|android|multiplatform)|\bkotlin\s*=|alias\s*\([^)]*(android|kotlin)/;

export function findAndroidRoot(): vscode.WorkspaceFolder | undefined {
  for (const folder of vscode.workspace.workspaceFolders ?? []) {
    if (folder.uri.scheme !== 'file') continue;
    const root = findGradleRoot(folder.uri.fsPath);
    if (!root) continue;
    if (root === folder.uri.fsPath) return folder;
    return { ...folder, uri: vscode.Uri.file(root), name: `${folder.name}/${path.basename(root)}` };
  }
  return undefined;
}

export function findGradleRoot(dir: string): string | undefined {
  if (isAndroidGradleRoot(dir)) return dir;
  let entries: fs.Dirent[];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return undefined;
  }
  const subdirs = entries
    .filter((e) => e.isDirectory() && !e.name.startsWith('.') && e.name !== 'build' && e.name !== 'node_modules')
    .map((e) => e.name)
    .sort();
  for (const name of subdirs) {
    const candidate = path.join(dir, name);
    if (isAndroidGradleRoot(candidate)) return candidate;
  }
  return undefined;
}

export function isAndroidGradleRoot(dir: string): boolean {
  if (!SETTINGS_FILES.some((f) => fs.existsSync(path.join(dir, f)))) return false;
  const candidates = [
    ...SETTINGS_FILES,
    ...BUILD_FILES,
    'gradle/libs.versions.toml',
    'app/build.gradle',
    'app/build.gradle.kts',
  ];
  if (candidates.some((f) => matchesMarker(path.join(dir, f)))) return true;

  const gradleDir = path.join(dir, 'gradle');
  try {
    for (const file of fs.readdirSync(gradleDir)) {
      if (file.endsWith('.versions.toml') && matchesMarker(path.join(gradleDir, file))) return true;
    }
  } catch {

  }

  let entries: fs.Dirent[];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return false;
  }
  for (const entry of entries) {
    if (!entry.isDirectory() || entry.name.startsWith('.') || entry.name === 'build' || entry.name === 'node_modules') continue;
    const sub = path.join(dir, entry.name);
    if (BUILD_FILES.some((f) => matchesMarker(path.join(sub, f)))) return true;
    if (entry.name === 'build-logic' || entry.name === 'buildSrc') {
      try {
        for (const nested of fs.readdirSync(sub, { withFileTypes: true })) {
          if (nested.isDirectory() && BUILD_FILES.some((f) => matchesMarker(path.join(sub, nested.name, f)))) return true;
        }
      } catch {

      }
    }
  }
  return false;
}

function matchesMarker(file: string): boolean {
  try {
    return PROJECT_MARKER.test(fs.readFileSync(file, 'utf8'));
  } catch {
    return false;
  }
}
