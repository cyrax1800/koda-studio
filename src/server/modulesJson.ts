import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import type {
  AndroidComponent,
  AndroidComponentKind,
  ExternalLibrary,
  ExtrasComponent,
  GradleProjectModel,
  KotlinOptions,
  ProjectModel,
  SourceProviderModel,
} from '../gradle/modelTypes.ts';

export interface SerializedModule {
  id: string;
  dependencies: string[];

  contentRoots: string[];

  sourceRoots?: string[] | null;

  javaVersion: string;
  isSource: boolean;

  kotlinVersion?: string;

  compilerArguments?: string[];

  friends?: string[];
  isJdk?: boolean;
}

export interface ConvertOptions {

  librarySources: 'download' | 'cached' | 'off';

  androidSdkSources?: boolean;
  gradleUserHome?: string;

  fs?: {
    exists(p: string): boolean;
    readdir(p: string): string[];
    readFile(p: string): string | undefined;
  };
}

export interface ConvertResult {
  modules: SerializedModule[];
  warnings: string[];

  missingLibraries: number;
}

export const JDK_MODULE = 'jdk';

const COMPONENT_SUFFIX: Record<AndroidComponentKind, string> = {
  main: '',
  unitTest: 'UnitTest',
  androidTest: 'AndroidTest',
};

const DEFAULT_JVM_TARGET = '17';

const realFs = {
  exists: (p: string) => fs.existsSync(p),
  readdir: (p: string) => {
    try {
      return fs.readdirSync(p);
    } catch {
      return [];
    }
  },
  readFile: (p: string) => {
    try {
      return fs.readFileSync(p, 'utf8');
    } catch {
      return undefined;
    }
  },
};

export function toModulesJson(model: ProjectModel, options: ConvertOptions): ConvertResult {
  return new Converter(model, options).convert();
}

class Converter {
  private readonly fs: NonNullable<ConvertOptions['fs']>;
  private readonly gradleUserHome: string;
  private readonly projects: Map<string, GradleProjectModel>;
  private readonly sources: SerializedModule[] = [];
  private readonly libraries = new Map<string, SerializedModule>();
  private readonly warnings: string[] = [];
  private readonly missingLibraries = new Set<string>();
  private readonly jdk: SerializedModule;
  private readonly existsCache = new Map<string, boolean>();
  private readonly classJarsCache = new WeakMap<AndroidComponent, string[]>();
  private readonly sourcesJarCache = new Map<string, string | undefined>();

  private androidSdk: string | undefined;

  private readonly model: ProjectModel;
  private readonly options: ConvertOptions;

  constructor(model: ProjectModel, options: ConvertOptions) {
    this.model = model;
    this.options = options;
    this.fs = options.fs ?? realFs;
    this.gradleUserHome = options.gradleUserHome ?? process.env.GRADLE_USER_HOME ?? path.join(os.homedir(), '.gradle');
    this.projects = new Map(model.projects.map((p) => [p.path, p]));
    this.jdk = this.jdkModule(model.javaHome);
  }

  convert(): ConvertResult {
    for (const project of this.model.projects) {
      const holder = this.holderName(project.path);
      if (project.android) this.addAndroid(project, holder);
      else if (project.extras?.kind === 'jvm') this.addJvm(project, holder);
    }
    const libraryDependencies = [JDK_MODULE, ...(this.androidSdk ? [this.androidSdk] : [])];
    const libraries = [...this.libraries.values()].map((library) =>
      library.id === this.androidSdk ? library : { ...library, dependencies: libraryDependencies },
    );
    if (this.missingLibraries.size > 0) {
      const examples = [...this.missingLibraries].slice(0, 3).join(', ');
      this.warnings.push(`${this.missingLibraries.size} libraries have jars that no longer exist (${examples}…); sync again`);
    }
    return { modules: [this.jdk, ...libraries, ...this.sources], warnings: this.warnings, missingLibraries: this.missingLibraries.size };
  }

  private addAndroid(project: GradleProjectModel, holder: string): void {
    const android = project.android!;
    const variant = android.selectedVariant;
    const sdkLibrary = this.androidSdkLibrary(android.bootClasspath);
    const mainModule = this.androidModuleName(holder, variant, 'main');
    for (const kind of ['main', 'unitTest', 'androidTest'] as const) {
      const component = android.components[kind];
      if (!component) continue;
      const extras = project.extras?.components?.[kind];
      if (!extras) this.warnings.push(`${project.path}: no classpath for ${variant}${COMPONENT_SUFFIX[kind]}`);
      const id = this.androidModuleName(holder, variant, kind);

      const dependencies: string[] = [];
      if (sdkLibrary) dependencies.push(sdkLibrary);
      for (const jar of this.classJars(component)) {
        dependencies.push(this.fileLibrary(this.generatedJarName(project.path, id, jar), [jar]));
      }
      if (kind !== 'main') dependencies.push(mainModule);
      this.addProjectDependencies(dependencies, extras);
      this.addExternalLibraries(dependencies, extras?.libraries ?? []);
      dependencies.push(JDK_MODULE);

      this.sources.push(
        this.sourceModule(
          id,
          [...this.providerSourceDirs(component.sourceProviders), ...this.existing(component.generatedSourceFolders)],
          dependencies,
          extras?.kotlin,
          project.extras?.kotlinPluginVersion,
          kind === 'main' ? [] : [mainModule],
        ),
      );
    }
  }

  private androidModuleName(holder: string, variant: string, kind: AndroidComponentKind): string {
    return `${holder}.${variant}${COMPONENT_SUFFIX[kind]}`;
  }

  private providerSourceDirs(providers: SourceProviderModel[]): string[] {
    return this.existing(providers.flatMap((p) => [...p.java, ...p.kotlin]));
  }

  private exists(p: string): boolean {
    let value = this.existsCache.get(p);
    if (value === undefined) {
      value = this.fs.exists(p);
      this.existsCache.set(p, value);
    }
    return value;
  }

  private classJars(component: AndroidComponent): string[] {
    let cached = this.classJarsCache.get(component);
    if (!cached) {
      const jars = [...component.classesFolders, ...Object.values(component.generatedClassPaths)];
      cached = unique(jars.filter((f) => f.endsWith('.jar') && this.exists(f)));
      this.classJarsCache.set(component, cached);
    }
    return cached;
  }

  private generatedJarName(projectPath: string, moduleId: string, jar: string): string {
    const kind = path.basename(jar) === 'R.jar' ? 'r' : path.basename(jar, '.jar');
    return `Gradle: android:${kind}:${projectPath}:${moduleId.slice(moduleId.lastIndexOf('.') + 1)}`;
  }

  private androidSdkLibrary(bootClasspath: string[]): string | undefined {
    const jars = bootClasspath.filter((f) => this.exists(f));
    const androidJar = jars.find((f) => path.basename(f) === 'android.jar');
    if (!androidJar) {
      this.warnings.push('android.jar not found on the boot classpath');
      return undefined;
    }
    const platform = path.basename(path.dirname(androidJar));
    let sources: string[] | null = null;
    if (this.options.androidSdkSources) {
      const dir = path.join(path.dirname(path.dirname(path.dirname(androidJar))), 'sources', platform);
      if (this.exists(dir)) sources = [dir];
    }
    const id = this.putLibrary(`Gradle: android:android-sdk:${platform}`, jars, sources);
    this.androidSdk ??= id;
    return id;
  }

  private addJvm(project: GradleProjectModel, holder: string): void {
    const components = project.extras?.components ?? {};
    const mainModule = `${holder}.main`;
    for (const kind of ['main', 'test'] as const) {
      const component = components[kind];
      if (!component) continue;
      const dependencies: string[] = [];
      if (kind === 'test') dependencies.push(mainModule);
      this.addProjectDependencies(dependencies, component);
      this.addExternalLibraries(dependencies, component.libraries ?? []);
      dependencies.push(JDK_MODULE);
      const sourceDirs = this.existing([...(component.javaDirs ?? []), ...(component.kotlinDirs ?? []), ...(component.generatedDirs ?? [])]);
      this.sources.push(
        this.sourceModule(`${holder}.${kind}`, sourceDirs, dependencies, component.kotlin, project.extras?.kotlinPluginVersion, kind === 'test' ? [mainModule] : []),
      );
    }
  }

  private addProjectDependencies(dependencies: string[], component: ExtrasComponent | undefined): void {
    for (const dependency of component?.projectDependencies ?? []) {
      if (dependency.build !== ':') continue;
      const target = this.projects.get(dependency.path);
      if (!target) {
        this.warnings.push(`project dependency ${dependency.path} is not part of the model`);
        continue;
      }
      const targetHolder = this.holderName(target.path);
      if (target.android) {
        const moduleId = this.androidModuleName(targetHolder, target.android.selectedVariant, 'main');
        const main = target.android.components.main;
        dependencies.push(moduleId);
        if (main) {
          for (const jar of this.classJars(main)) dependencies.push(this.fileLibrary(this.generatedJarName(target.path, moduleId, jar), [jar]));
        }
      } else if (target.extras?.kind === 'jvm' && target.extras.components?.main) {
        dependencies.push(`${targetHolder}.main`);
      }
    }
  }

  private addExternalLibraries(dependencies: string[], libraries: ExternalLibrary[]): void {
    for (const library of libraries) {
      const files = library.files.filter((f) => this.exists(f));
      if (files.length < library.files.length) this.missingLibraries.add(library.id);
      if (files.length === 0) continue;
      const sources = this.sourcesJar(library);
      dependencies.push(this.putLibrary(`Gradle: ${library.id}`, files, sources ? [sources] : null));
    }
  }

  private fileLibrary(id: string, files: string[]): string {
    return this.putLibrary(id, files, null);
  }

  private putLibrary(id: string, jars: string[], sources: string[] | null): string {
    const library: SerializedModule = { id, dependencies: [], contentRoots: jars, sourceRoots: sources, javaVersion: DEFAULT_JVM_TARGET, isSource: false, isJdk: false };
    for (let i = 1; ; i++) {
      const candidate = i === 1 ? id : `${id} (${i})`;
      const existing = this.libraries.get(candidate);
      if (!existing) {
        this.libraries.set(candidate, { ...library, id: candidate });
        return candidate;
      }
      if (sameStrings(existing.contentRoots, jars)) {
        if (sources && sources.length > 0) {
          const merged = existing.sourceRoots ? unique([...existing.sourceRoots, ...sources]) : [...sources];
          if (!existing.sourceRoots || merged.length !== existing.sourceRoots.length) {
            this.libraries.set(candidate, { ...existing, sourceRoots: merged });
          }
        }
        return candidate;
      }
    }
  }

  private sourcesJar(library: ExternalLibrary): string | undefined {
    if (this.options.librarySources === 'off' || !library.group || !library.module || !library.version) return undefined;
    const key = library.id;
    if (this.sourcesJarCache.has(key)) return this.sourcesJarCache.get(key);
    const dir = path.join(this.gradleUserHome, 'caches', 'modules-2', 'files-2.1', library.group, library.module, library.version);
    const fileName = `${library.module}-${library.version}-sources.jar`;
    let found: string | undefined;
    for (const hash of this.fs.readdir(dir)) {
      const candidate = path.join(dir, hash, fileName);
      if (this.exists(candidate)) {
        found = candidate;
        break;
      }
    }
    this.sourcesJarCache.set(key, found);
    return found;
  }

  private sourceModule(
    id: string,
    sourceDirs: string[],
    dependencies: string[],
    kotlin: KotlinOptions | null | undefined,
    kotlinPluginVersion: string | null | undefined,
    friends: string[],
  ): SerializedModule {
    return {
      id,
      dependencies: unique(dependencies),
      contentRoots: unique(sourceDirs),
      javaVersion: kotlin?.jvmTarget ?? DEFAULT_JVM_TARGET,
      isSource: true,
      kotlinVersion: kotlin?.languageVersion ?? majorMinor(kotlinPluginVersion) ?? '2.2',
      compilerArguments: [
        ...(kotlin?.apiVersion ? ['-api-version', kotlin.apiVersion] : []),
        ...(kotlin?.freeCompilerArgs ?? []),
        ...(kotlin?.optIn ?? []).map((o) => `-opt-in=${o}`),

        ...(kotlin?.pluginClasspath ?? []).map((jar) => `-Xplugin=${jar}`),
        ...(kotlin?.pluginOptions ?? []).flatMap((option) => ['-P', option]),
      ],
      ...(friends.length > 0 ? { friends } : {}),
    };
  }

  private jdkModule(javaHome: string | undefined): SerializedModule {
    const release = javaHome ? this.fs.readFile(path.join(javaHome, 'release')) : undefined;
    const version = /JAVA_VERSION="(\d+)(?:\.(\d+))?/.exec(release ?? '');
    const major = version ? (version[1] === '1' ? `1.${version[2]}` : version[1]) : undefined;
    if (!javaHome) this.warnings.push('no JDK in the model; the JDK the server runs on is used');
    return { id: JDK_MODULE, dependencies: [], contentRoots: javaHome ? [javaHome] : [], sourceRoots: null, javaVersion: major ?? DEFAULT_JVM_TARGET, isSource: false, isJdk: true };
  }

  private existing(dirs: string[]): string[] {
    return unique(dirs).filter((d) => this.exists(d));
  }

  private holderName(projectPath: string): string {
    return projectPath === ':' ? this.model.rootProjectName : `${this.model.rootProjectName}${projectPath.replace(/:/g, '.')}`;
  }
}

function sameStrings(a: readonly string[], b: readonly string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function unique<T>(values: T[]): T[] {
  return [...new Set(values)];
}

function majorMinor(version: string | null | undefined): string | undefined {
  const match = /^(\d+)\.(\d+)/.exec(version ?? '');
  return match ? `${match[1]}.${match[2]}` : undefined;
}
