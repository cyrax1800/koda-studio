import * as vscode from 'vscode';

import { DEFAULT_JVM_ARGS } from './server/jvmArgs.ts';

export type GenerateSources = 'none' | 'light' | 'full';

export interface KodaConfig {
  javaHome: string | undefined;
  gradleArguments: string[];
  variant: string | undefined;
  generateSources: GenerateSources;
  onGradleFileChange: 'ask' | 'always' | 'never';

  stopGradleDaemon: 'afterFirstSync' | 'always' | 'never';

  stopDaemonsOnClose: boolean;
  librarySources: 'download' | 'cached' | 'off';
  androidSdkSources: boolean;
  server: {
    javaHome: string | undefined;
    jvmArgs: string[];
  };

  composeStability: boolean;

  namedArguments: boolean;

  parameterNameHints: 'literals' | 'all' | 'none';
  codeLens: {
    enabled: boolean;
    implementations: boolean;
    maxSymbolsPerFile: number;
  };
}

export function readConfig(scope?: vscode.Uri): KodaConfig {
  const c = vscode.workspace.getConfiguration('kodaStudio', scope);
  const text = (key: string) => {
    const value = c.get<string | null>(key);
    return typeof value === 'string' && value.trim() !== '' ? value.trim() : undefined;
  };
  return {
    javaHome: text('gradle.javaHome'),
    gradleArguments: c.get<string[]>('gradle.arguments', []).filter((a) => typeof a === 'string' && a !== ''),
    variant: text('variant'),
    generateSources: c.get<GenerateSources>('sync.generateSources', 'light'),
    onGradleFileChange: c.get<'ask' | 'always' | 'never'>('sync.onGradleFileChange', 'ask'),
    stopGradleDaemon: c.get<'afterFirstSync' | 'always' | 'never'>('sync.stopGradleDaemon', 'afterFirstSync'),
    stopDaemonsOnClose: c.get<boolean>('sync.stopDaemonsOnClose', true),
    librarySources: c.get<'download' | 'cached' | 'off'>('librarySources', 'download'),
    androidSdkSources: c.get<boolean>('androidSdkSources', false),
    server: {
      javaHome: text('server.javaHome'),
      jvmArgs: c.get<string[]>('server.jvmArgs', DEFAULT_JVM_ARGS).filter((a) => typeof a === 'string' && a !== ''),
    },
    composeStability: c.get<boolean>('composeStability.enabled', true),
    namedArguments: c.get<boolean>('completion.namedArguments', true),
    parameterNameHints: c.get<'literals' | 'all' | 'none'>('inlayHints.parameterNames', 'literals'),
    codeLens: {
      enabled: c.get<boolean>('codeLens.enabled', true),
      implementations: c.get<boolean>('codeLens.implementations', false),
      maxSymbolsPerFile: c.get<number>('codeLens.maxSymbolsPerFile', 0),
    },
  };
}
