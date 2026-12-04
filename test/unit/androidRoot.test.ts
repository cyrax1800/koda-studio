import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import { afterEach, describe, expect, it, vi } from 'vitest';

let mockFolders: Array<{ uri: { scheme: string; fsPath: string }; name: string; index: number }> = [];

vi.mock('vscode', () => ({
  Uri: {
    file: (fsPath: string) => ({ scheme: 'file', fsPath }),
  },
  workspace: {
    get workspaceFolders() {
      return mockFolders;
    },
  },
}));

import { findAndroidRoot, findGradleRoot, isAndroidGradleRoot } from '../../src/sync/androidRoot.ts';

const tempDirs: string[] = [];
function mkProject(files: Record<string, string>): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'koda-root-'));
  tempDirs.push(dir);
  for (const [rel, content] of Object.entries(files)) {
    const full = path.join(dir, rel);
    fs.mkdirSync(path.dirname(full), { recursive: true });
    fs.writeFileSync(full, content);
  }
  return dir;
}

afterEach(() => {
  mockFolders = [];
  while (tempDirs.length > 0) {
    fs.rmSync(tempDirs.pop()!, { recursive: true, force: true });
  }
});

describe('isAndroidGradleRoot', () => {
  it('recognizes standard Android projects', () => {
    const dir = mkProject({
      'settings.gradle.kts': 'rootProject.name = "demo"',
      'app/build.gradle.kts': 'plugins { id("com.android.application") }',
    });
    expect(isAndroidGradleRoot(dir)).toBe(true);
  });

  it('recognizes plain Kotlin/JVM Gradle projects', () => {
    const dir = mkProject({
      'settings.gradle.kts': 'rootProject.name = "svc"',
      'build.gradle.kts': 'plugins { kotlin("jvm") version "2.3.10" }',
    });
    expect(isAndroidGradleRoot(dir)).toBe(true);
  });

  it('recognizes projects using AGP convention plugins in build-logic', () => {
    const dir = mkProject({
      'settings.gradle.kts': 'includeBuild("build-logic")\ninclude(":feature")',
      'build-logic/convention/build.gradle.kts': 'dependencies { compileOnly("com.android.tools.build:gradle:8.9.0") }',
    });
    expect(isAndroidGradleRoot(dir)).toBe(true);
  });

  it('rejects directories without settings.gradle or without Kotlin/Android markers', () => {
    expect(isAndroidGradleRoot(mkProject({ 'build.gradle.kts': 'plugins { id("com.android.application") }' }))).toBe(false);
    expect(isAndroidGradleRoot(mkProject({ 'settings.gradle.kts': 'rootProject.name = "plain-c"', 'build.gradle.kts': 'plugins { id("cpp-application") }' }))).toBe(false);
  });
});

describe('findGradleRoot and findAndroidRoot', () => {
  it('finds nested */settings.gradle.kts projects', () => {
    const dir = mkProject({
      'android/settings.gradle.kts': 'rootProject.name = "app"',
      'android/gradle/libs.versions.toml': '[versions]\nagp = "8.9.0"\n',
    });
    expect(findGradleRoot(dir)).toBe(path.join(dir, 'android'));

    mockFolders = [{ uri: { scheme: 'file', fsPath: dir }, name: 'repo', index: 0 }];
    const found = findAndroidRoot();
    expect(found?.uri.fsPath).toBe(path.join(dir, 'android'));
    expect(found?.name).toBe('repo/android');
  });

  it('returns the workspace folder directly when root is a Gradle project', () => {
    const dir = mkProject({
      'settings.gradle': 'include ":app"',
      'app/build.gradle': 'apply plugin: "com.android.application"',
    });
    const folder = { uri: { scheme: 'file', fsPath: dir }, name: 'app', index: 0 };
    mockFolders = [folder];
    expect(findAndroidRoot()).toBe(folder);
  });
});
