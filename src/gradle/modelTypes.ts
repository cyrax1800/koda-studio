export interface ProjectModel {
  schemaVersion: 1;
  rootDir: string;
  rootProjectName: string;
  gradleVersion?: string;

  javaHome?: string;
  requestedVariant?: string;
  projects: GradleProjectModel[];
  problems: SyncProblem[];
  selectedVariants?: Record<string, string>;
}

export interface SyncProblem {
  project?: string;
  stage: string;
  message: string;
}

export interface GradleProjectModel {
  path: string;
  name: string;
  dir: string;
  android?: AndroidModel;
  extras?: ProjectExtras;
}

export interface AndroidModel {
  agpVersion: string;
  projectType: 'APPLICATION' | 'LIBRARY' | 'DYNAMIC_FEATURE' | 'TEST' | 'FUSED_LIBRARY' | string;
  namespace?: string;
  buildFolder?: string;
  selectedVariant: string;
  bootClasspath: string[];
  javaCompileOptions?: { sourceCompatibility?: string; targetCompatibility?: string };
  variants: { name: string; buildType?: string; productFlavors: string[] }[];
  components: Partial<Record<AndroidComponentKind, AndroidComponent>>;
}

export type AndroidComponentKind = 'main' | 'unitTest' | 'androidTest';

export interface AndroidComponent {
  sourceProviders: SourceProviderModel[];
  generatedSourceFolders: string[];
  classesFolders: string[];
  generatedClassPaths: Record<string, string>;
  compileTaskName?: string;
  ideSetupTaskNames: string[];
  sourceGenTaskName?: string;
}

export interface SourceProviderModel {
  name: string;
  java: string[];
  kotlin: string[];
  resources: string[];
  aidl: string[];
}

export interface ProjectExtras {
  projectPath: string;
  kind: 'android' | 'jvm' | 'other';
  variant?: string;

  kotlinPluginVersion?: string | null;
  problems: SyncProblem[];

  components?: Record<string, ExtrasComponent>;
  tasks?: string[];
}

export interface ExtrasComponent {
  configuration?: string;
  libraries?: ExternalLibrary[];
  projectDependencies?: { path: string; build: string }[];
  kotlin?: KotlinOptions | null;

  javaDirs?: string[];
  kotlinDirs?: string[];
  resourceDirs?: string[];
  generatedDirs?: string[];
  outputDirs?: string[];
  javaRelease?: string | null;
}

export interface ExternalLibrary {

  id: string;
  group?: string;
  module?: string;
  version?: string;
  files: string[];
  artifactType: string;
}

export interface KotlinOptions {
  task: string;
  jvmTarget?: string | null;
  languageVersion?: string | null;
  apiVersion?: string | null;
  freeCompilerArgs: string[];
  optIn: string[];
  pluginClasspath: string[];
  pluginOptions: string[];
}
