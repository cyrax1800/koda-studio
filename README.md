# Koda Studio

Koda Studio provides Kotlin and Android code navigation, autocomplete, diagnostics, hover, references, rename, formatting, and Compose stability analysis in VS Code and Zed. It runs its own Kotlin 2.5.0 language server without requiring any JetBrains extension.

## Capabilities

- **Code navigation.** Go to definition, go to implementation (including transitive inheritors), find references across modules, Java files, and KDoc links, document symbols, workspace symbol search, semantic highlighting, and usages CodeLens in VS Code. Go to definition into libraries opens real sources (`-sources.jar` and installed Android SDK sources) or Vineflower-decompiled Java with method bodies, and chained go to definition keeps working inside opened Kotlin and Java library sources.
- **Autocomplete and editing.** Scope, member, nested class, extension, unimported symbol (with auto-import), keyword, label (`this@`, `return@`), type-only, override, and named-argument completion. Calls insert required arguments by name, trailing lambdas as blocks, and explicit type arguments when needed. Expected-type matches rank first, and smart completion (`Ctrl+Shift+Space` in VS Code) filters to matching types only.
- **Parameter info and hints.** Overload signatures with active-parameter tracking, literal or positional parameter name inlay hints, and live Compose stability hints, warnings, and Markdown hover explanations.
- **Diagnostics and actions.** Live Kotlin 2.5.0 Analysis API diagnostics using each module's compiler flags and bundled compiler plugins (Compose, kotlinx-serialization, Parcelize). Includes rename across open and closed files, Add Import and Implement Members quick fixes, Optimize Imports, and ktlint formatting.
- **Gradle and Android awareness.** Reads AGP 8 and AGP 9 models, composite builds (`includeBuild`), Kotlin Multiplatform Android modules, plain JVM Kotlin modules, test source set `internal` visibility, R classes, `BuildConfig`, View/Data Binding, AIDL, and KSP/kapt generated code.

## Architecture and native C++ performance

1. **Gradle sync sidecar (`sidecar/`, `gradle/koda.init.gradle`).** Runs the Gradle Tooling API 9.9.3 with AGP `builder-model` 9.5.3 in parallel, generates light sources (`R`, `BuildConfig`, binding, AIDL), and writes `.gradle/koda/model.json`, which converts to `.gradle/koda/modules.json`.
2. **Kotlin language server (`lsp/`).** Runs Kotlin Analysis API 2.5.0 on IntelliJ Platform 261 with LSP4J 1.0.0 and ktlint 1.8.0.
3. **RocksDB C++ index.** Stores project metadata, files, packages, declarations, and sources in a single tuned RocksDB 11.14.0 database with column families, a shared LRU block cache, Bloom filters, and prefix extraction.
4. **C++20 JNI WordIndex (`native/word_index.cpp`).** Scans `.kt` and `.java` files across threads with POSIX file I/O and branchless identifier tokenization, falling back to pure Kotlin if the native library is absent.
5. **C++20 hybrid LSP proxy (`native/koda-lsp.cpp`, `native/koda_proxy.hpp`, `native/kotlin_parser.hpp`, `native/symbol_index.hpp`).** Sits in front of `kotlin-lsp` for both VS Code and Zed. Answers `initialize`, `textDocument/documentSymbol`, and `workspace/symbol` in C++ using a multi-threaded Kotlin and Java parser with an `mmap`-persisted symbol cache, provides boot-time fallback `definition` and `completion` with auto-import edits while the JVM warms up, and forwards semantic requests transparently to the K2 backend once ready. Pass `--direct` in Zed to bypass the proxy and `execv` directly into Java.

## Requirements

- **JDK 21+** for the Kotlin 2.5.0 language server. Gradle sync supports JDK 17+ or 21+ projects.
- **VS Code 1.91+** or **Zed**.
- **Gradle 8.x or 9.x** Android (AGP 8.x or 9.x) or Kotlin JVM project.
- **C++20 compiler** (`clang++` or `g++`) to build the optional native C++ accelerators.

Disable **Kotlin by JetBrains** and **Java and Kotlin by IntelliJ IDEA** in VS Code workspaces that use Koda Studio. In Zed, do not install Zed's **Kotlin** extension alongside Koda Studio, because both register the Kotlin language.

## Download

Prebuilt VS Code `.vsix` packages (`darwin-arm64`, `linux-x64`, `win32-x64`) and Zed bundles (`darwin-arm64`, `linux-x64`) are published on [GitHub Releases](https://github.com/cyrax1800/koda-studio/releases).

- **VS Code.** Download `koda-studio-<version>-<platform>.vsix` and run `code --install-extension koda-studio-<version>-<platform>.vsix`.
- **Zed.** Extract `koda-studio-zed-<version>-<platform>.tar.gz` into `~/.koda-studio` (`tar -xzf koda-studio-zed-<version>-<platform>.tar.gz --strip-components=1 -C ~/.koda-studio`), then run **zed: install dev extension** on `~/.koda-studio/zed`.

## VS Code setup and usage

Open a folder that contains `settings.gradle` or `settings.gradle.kts` (at the root or one level down). Koda Studio syncs the project and starts the Kotlin server automatically.

### Commands

| Command | Action |
|---|---|
| **Koda: Sync Project with Gradle Files** | Re-reads the Gradle model, rewrites `modules.json`, and restarts the server. |
| **Koda: Select Build Variant** | Picks the active build variant for application or library modules. |
| **Koda: Generate Sources (including KSP/kapt)** | Runs full source generation, including KSP and kapt tasks. |
| **Koda: Smart Completion (expected type)** | Lists only completions that match the expected type (`Ctrl+Shift+Space`). |
| **Koda: Restart Kotlin Server** | Restarts the language server process. |
| **Koda: Rebuild Kotlin Index** | Deletes the RocksDB index and re-indexes the workspace. |
| **Koda: Clear Caches and Restart…** | Clears the Kotlin index or both the index and Gradle sync data, then restarts. |
| **Koda: Show Sync Log** | Opens the Gradle sync log. |
| **Koda: Show Kotlin Server Log** | Opens the Kotlin language server log. |

### Shortcuts

| Shortcut (macOS / Windows, Linux) | Action |
|---|---|
| `Cmd+Option+L` / `Ctrl+Alt+L` | Format Kotlin file with ktlint. |
| `Ctrl+Option+O` / `Ctrl+Alt+O` | Optimize imports (also enabled on save by default). |
| `Cmd+Shift+Space` / `Ctrl+Shift+Space` | Trigger parameter info. |
| `Ctrl+Shift+Space` | Trigger smart completion. |

### Settings

| Setting | Default | Description |
|---|---|---|
| `kodaStudio.variant` | First debug variant | Active build variant. |
| `kodaStudio.sync.generateSources` | `light` | `none`, `light` (R, BuildConfig, binding, AIDL), or `full` (adds KSP/kapt). |
| `kodaStudio.sync.onGradleFileChange` | `ask` | `ask`, `always`, or `never` re-sync when build files change. |
| `kodaStudio.sync.stopGradleDaemon` | `afterFirstSync` | Stop the sync Gradle daemon `afterFirstSync`, `always`, or `never`. |
| `kodaStudio.sync.stopDaemonsOnClose` | `true` | Stop Gradle and Kotlin daemons started by Koda syncs when the window closes. |
| `kodaStudio.librarySources` | `download` | `download`, `cached`, or `off` for library `-sources.jar` files. |
| `kodaStudio.androidSdkSources` | `false` | Attach installed Android SDK sources (`<sdk>/sources/android-<api>`). |
| `kodaStudio.gradle.javaHome` | `null` | Override JDK for Gradle sync. |
| `kodaStudio.gradle.arguments` | `[]` | Extra Gradle CLI arguments for sync. |
| `kodaStudio.server.javaHome` | `null` | Override JDK 21+ for the Kotlin language server. |
| `kodaStudio.server.jvmArgs` | `["-Xmx3g", …]` | JVM arguments for the Kotlin language server. |
| `kodaStudio.completion.namedArguments` | `true` | Insert required Kotlin call arguments by name. |
| `kodaStudio.inlayHints.parameterNames` | `literals` | Parameter name hints for `literals`, `all`, or `none`. |
| `kodaStudio.composeStability.enabled` | `true` | Enable Compose stability hints, warnings, and hover details. |
| `kodaStudio.codeLens.enabled` | `true` | Show usages CodeLens above Kotlin declarations. |
| `kodaStudio.codeLens.implementations` | `false` | Show implementations CodeLens above interfaces and open or abstract declarations. |
| `kodaStudio.codeLens.maxSymbolsPerFile` | `0` | Skip CodeLens above this symbol count (`0` means no limit). |

## Zed setup and usage

1. Build and install the native C++ launcher and bundled servers:

```bash
npm install
npm run install:zed
```

This builds `server/koda-sync.jar`, `server/kotlin-lsp`, `dist/zed-launcher.cjs`, and compiles `native/koda-lsp.cpp` to `~/.koda-studio/bin/koda-lsp`.

2. In Zed, run **zed: install dev extension** and select the `zed/` directory.
3. Configure Zed's `settings.json` to use Koda for Kotlin:

```jsonc
{
	"languages": {
		"Kotlin": {
			"language_servers": ["koda", "!kotlin-language-server", "!kotlin-lsp"],
			"code_actions_on_format": {
				"source.organizeImports": true
			}
		}
	}
}
```

### Zed behavior and options

- The Zed extension attaches Koda to both Kotlin and Java buffers so chained go to definition works inside library and decompiled `.java` files, and renders styled completion and outline labels.
- Standard LSP `$/progress` notifications report project loading and indexing progress in Zed.
- Zed stores its index outside the workspace under `~/.cache/koda-studio/zed-index/<hash>`, isolated from VS Code's index and file watchers.
- Pass `"lsp": { "koda": { "binary": { "arguments": ["--sync"] } } }` to force a Gradle sync on launch.
- Supported environment variables under `lsp.koda.binary.env`: `KODA_JAVA_HOME`, `KODA_GRADLE_JAVA_HOME`, `KODA_JVM_ARGS`, `KODA_VARIANT`, `KODA_GENERATE`, `KODA_LIBRARY_SOURCES` (`download`, `cached`, `off`), `KODA_ANDROID_SDK_SOURCES`, and `KODA_GRADLE_ARGS`.
- Supported server options under `lsp.koda.initialization_options`: `composeStability`, `namedArguments`, `parameterNameHints`, and `watchFiles`.

## Project files created

- `.gradle/koda/model.json` and `.gradle/koda/modules.json` store the synced project graph.
- Indexes live outside the project in VS Code workspace storage or `~/.cache/koda-studio/zed-index/<hash>`.

## Development

```bash
npm install
npm run build:sidecar
npm run build:native
npm run build:lsp
npm run build
npm run typecheck
npm test
npm run install:zed
npm run package
```

Headless tooling without an editor:

```bash
java -jar server/koda-sync.jar --project-dir <project> \
	--init-script gradle/koda.init.gradle --out <project>/.gradle/koda/model.json
node tools/convert-model.ts <project>/.gradle/koda/model.json <project>/.gradle/koda/modules.json
node tools/lsp-probe.mjs --root <project> --server-cmd "$PWD/server/kotlin-lsp/bin/kotlin-lsp" \
	--init-options '{"modulesFile":"<project>/.gradle/koda/modules.json","indexDir":"/tmp/kotlin-index"}' \
	--probes <probes>.json
```

Third-party licenses and notices are listed in `THIRD_PARTY_NOTICES.md`.
