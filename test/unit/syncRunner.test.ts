import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { expandHome, gradleProperty, javaVersion } from '../../src/gradle/javaHome.ts';
import { parseEvent, runSync, SyncCancelled, syncArguments } from '../../src/gradle/syncRunner.ts';

const tempDirs: string[] = [];
function mkTemp(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

afterEach(() => {
  while (tempDirs.length > 0) {
    fs.rmSync(tempDirs.pop()!, { recursive: true, force: true });
  }
});

const java = { home: '/jdk', java: '/jdk/bin/java', version: 21, explicit: false, source: 'JAVA_HOME' };

describe('syncArguments', () => {
  it('passes the project, model file and init script to the sidecar', () => {
    const args = syncArguments({
      extensionPath: '/ext',
      projectDir: '/work/app',
      outFile: '/work/app/.gradle/koda/model.json',
      variant: 'prodDebug',
      generate: 'light',
      gradleArguments: ['-Pfoo=bar', '--offline'],
      java,
    });
    expect(args).toEqual([
      '-jar', path.join('/ext', 'server', 'koda-sync.jar'),
      '--project-dir', '/work/app',
      '--init-script', path.join('/ext', 'gradle', 'koda.init.gradle'),
      '--out', '/work/app/.gradle/koda/model.json',
      '--generate', 'light',
      '--variant', 'prodDebug',
      '--gradle-arg', '-Pfoo=bar',
      '--gradle-arg', '--offline',
    ]);
  });

  it('forces the JDK onto Gradle only when the user chose it', () => {
    const base = { extensionPath: '/e', projectDir: '/p', outFile: '/o', variant: undefined, generate: 'none' as const, gradleArguments: [] };
    expect(syncArguments({ ...base, java })).not.toContain('--java-home');
    expect(syncArguments({ ...base, java: { ...java, explicit: true } })).toEqual(expect.arrayContaining(['--java-home', '/jdk']));
  });
});

describe('parseEvent', () => {
  it('parses sidecar event lines', () => {
    expect(parseEvent('{"event":"phase","name":"generate","tasks":[":app:generateDebugRFile"]}')).toEqual({
      event: 'phase',
      name: 'generate',
      tasks: [':app:generateDebugRFile'],
    });
  });

  it('ignores anything else', () => {
    expect(parseEvent('> Task :app:compileDebugKotlin')).toBeUndefined();
    expect(parseEvent('{not json')).toBeUndefined();
    expect(parseEvent('{"no":"event"}')).toBeUndefined();
  });
});

describe('runSync', () => {
  const noopListener = {
    progress: () => undefined,
    phase: () => undefined,
    warning: () => undefined,
    output: () => undefined,
  };

  it('rejects immediately when signal is already aborted', async () => {
    const controller = new AbortController();
    controller.abort();
    await expect(
      runSync(
        { extensionPath: '/e', projectDir: '/p', outFile: '/o', variant: undefined, generate: 'none', gradleArguments: [], java },
        noopListener,
        controller.signal,
      ),
    ).rejects.toBeInstanceOf(SyncCancelled);
  });

  it('rejects cleanly on spawn error', async () => {
    const controller = new AbortController();
    await expect(
      runSync(
        {
          extensionPath: '/e',
          projectDir: os.tmpdir(),
          outFile: '/o',
          variant: undefined,
          generate: 'none',
          gradleArguments: [],
          java: { ...java, java: '/nonexistent/koda/bin/java' },
        },
        noopListener,
        controller.signal,
      ),
    ).rejects.toThrow(/Could not start/);
  });
});

describe('javaVersion, gradleProperty and expandHome', () => {
  const jdk = (release: string) => {
    const dir = mkTemp('jdk-');
    fs.writeFileSync(path.join(dir, 'release'), release);
    return dir;
  };

  it('reads the major version from the release file', () => {
    expect(javaVersion(jdk('JAVA_VERSION="21.0.12.1"\n'))).toBe(21);
    expect(javaVersion(jdk('IMPLEMENTOR="x"\nJAVA_VERSION="17"\n'))).toBe(17);
    expect(javaVersion(jdk('JAVA_VERSION="1.8.0_392"\n'))).toBe(8);
  });

  it('returns undefined without a release file', () => {
    expect(javaVersion(mkTemp('nojdk-'))).toBeUndefined();
  });

  it('parses gradle.properties with last-wins semantics', () => {
    const dir = mkTemp('props-');
    const file = path.join(dir, 'gradle.properties');
    fs.writeFileSync(
      file,
      [
        '# org.gradle.java.home=/commented',
        'org.gradle.java.home=/first/jdk',
        'other.prop=value',
        'org.gradle.java.home = /second/jdk\\:21',
      ].join('\n'),
    );
    expect(gradleProperty(file, 'org.gradle.java.home')).toBe('/second/jdk:21');
    expect(gradleProperty(file, 'missing.prop')).toBeUndefined();
  });

  it('expands ~ only when standalone or followed by a separator', () => {
    expect(expandHome('~')).toBe(os.homedir());
    expect(expandHome('~/jdks/21')).toBe(`${os.homedir()}/jdks/21`);
    expect(expandHome('~otheruser/jdks/21')).toBe('~otheruser/jdks/21');
    expect(expandHome('/usr/lib/jvm/21')).toBe('/usr/lib/jvm/21');
  });
});
