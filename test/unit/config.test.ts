import { describe, expect, it, vi } from 'vitest';

const queriedSections: string[] = [];
let mockValues: Record<string, unknown> = {};

vi.mock('vscode', () => ({
  workspace: {
    getConfiguration: (section: string) => {
      queriedSections.push(section);
      return {
        get: <T>(key: string, fallback?: T): T =>
          (key in mockValues ? mockValues[key] : fallback) as T,
      };
    },
  },
}));

import { readConfig } from '../../src/config.ts';
import { DEFAULT_JVM_ARGS } from '../../src/server/jvmArgs.ts';

describe('readConfig', () => {
  it('reads only the kodaStudio section with defaults', () => {
    queriedSections.length = 0;
    mockValues = {};
    const cfg = readConfig();
    expect(queriedSections).toEqual(['kodaStudio']);
    expect(cfg).toEqual({
      javaHome: undefined,
      gradleArguments: [],
      variant: undefined,
      generateSources: 'light',
      onGradleFileChange: 'ask',
      stopGradleDaemon: 'afterFirstSync',
      stopDaemonsOnClose: true,
      librarySources: 'download',
      androidSdkSources: false,
      server: {
        javaHome: undefined,
        jvmArgs: DEFAULT_JVM_ARGS,
      },
      composeStability: true,
      namedArguments: true,
      parameterNameHints: 'literals',
      codeLens: {
        enabled: true,
        implementations: false,
        maxSymbolsPerFile: 0,
      },
    });
  });

  it('trims text settings and filters empty arguments', () => {
    queriedSections.length = 0;
    mockValues = {
      'gradle.javaHome': '  /jdk/21  ',
      'gradle.arguments': ['-Pfoo=1', '', '--offline'],
      variant: '   ',
      'server.javaHome': '',
      'server.jvmArgs': ['-Xmx4g', ''],
      librarySources: 'off',
      androidSdkSources: true,
    };
    const cfg = readConfig();
    expect(cfg.javaHome).toBe('/jdk/21');
    expect(cfg.gradleArguments).toEqual(['-Pfoo=1', '--offline']);
    expect(cfg.variant).toBeUndefined();
    expect(cfg.server.javaHome).toBeUndefined();
    expect(cfg.server.jvmArgs).toEqual(['-Xmx4g']);
    expect(cfg.librarySources).toBe('off');
    expect(cfg.androidSdkSources).toBe(true);
  });
});
