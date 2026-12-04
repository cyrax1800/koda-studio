#include "koda_proxy.hpp"

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <optional>
#include <string>
#include <string_view>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>
#include <vector>

#ifndef KODA_VERSION
#define KODA_VERSION "0.2.0"
#endif

#ifndef KODA_REPO_ROOT
#define KODA_REPO_ROOT ""
#endif

#ifndef KODA_NODE
#define KODA_NODE "node"
#endif

namespace fs = std::filesystem;

namespace {

constexpr int kMinSyncJavaVersion = 17;
constexpr int kMinServerJavaVersion = 21;

volatile sig_atomic_t g_child_pgid = 0;
volatile sig_atomic_t g_received_signal = 0;

void forward_signal_handler(int sig) {
    g_received_signal = sig;
    pid_t pgid = static_cast<pid_t>(g_child_pgid);
    if (pgid > 0) {
        kill(-pgid, sig);
    }
}

void log_err(std::string_view msg) {
    std::cerr << "[koda] " << msg << '\n';
}

std::optional<std::string> get_env(const char* name) {
    const char* val = std::getenv(name);
    if (!val || *val == '\0') return std::nullopt;
    return std::string(val);
}

std::string home_dir() {
    if (auto h = get_env("HOME")) return *h;
    return "";
}

std::string gradle_user_home() {
    if (auto g = get_env("GRADLE_USER_HOME")) return *g;
    std::string h = home_dir();
    return h.empty() ? ".gradle" : (fs::path(h) / ".gradle").string();
}

std::string expand_home(std::string_view p) {
    if (p == "~") return home_dir();
    if (p.size() >= 2 && p[0] == '~' && (p[1] == '/' || p[1] == '\\')) {
        return (fs::path(home_dir()) / p.substr(2)).string();
    }
    return std::string(p);
}

std::string trim(std::string_view s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) start++;
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) end--;
    return std::string(s.substr(start, end - start));
}

std::vector<std::string> split_args(std::string_view input) {
    std::vector<std::string> out;
    std::string cur;
    char quote = '\0';
    for (size_t i = 0; i < input.size(); ++i) {
        char ch = input[i];
        if (quote != '\0') {
            if (ch == '\\' && quote == '"' && i + 1 < input.size()) {
                cur.push_back(input[++i]);
            } else if (ch == quote) {
                quote = '\0';
            } else {
                cur.push_back(ch);
            }
        } else if (ch == '"' || ch == '\'') {
            quote = ch;
        } else if (ch == '\\' && i + 1 < input.size()) {
            cur.push_back(input[++i]);
        } else if (std::isspace(static_cast<unsigned char>(ch))) {
            if (!cur.empty()) {
                out.push_back(std::move(cur));
                cur.clear();
            }
        } else {
            cur.push_back(ch);
        }
    }
    if (!cur.empty()) out.push_back(std::move(cur));
    return out;
}

std::optional<std::string> read_gradle_property(const fs::path& file, std::string_view key) {
    std::ifstream in(file);
    if (!in) return std::nullopt;
    std::optional<std::string> result;
    std::string line;
    while (std::getline(in, line)) {
        size_t i = 0;
        while (i < line.size() && std::isspace(static_cast<unsigned char>(line[i]))) i++;
        if (i >= line.size() || line[i] == '#' || line[i] == '!') continue;
        size_t key_start = i;
        while (i < line.size() && line[i] != '=' && line[i] != ':' && !std::isspace(static_cast<unsigned char>(line[i]))) i++;
        std::string_view k(line.data() + key_start, i - key_start);
        while (i < line.size() && std::isspace(static_cast<unsigned char>(line[i]))) i++;
        if (i >= line.size() || (line[i] != '=' && line[i] != ':')) continue;
        i++;
        std::string raw = trim(std::string_view(line).substr(i));
        if (k == key) {
            std::string unescaped;
            unescaped.reserve(raw.size());
            for (size_t j = 0; j < raw.size(); ++j) {
                if (raw[j] == '\\' && j + 1 < raw.size()) {
                    unescaped.push_back(raw[++j]);
                } else {
                    unescaped.push_back(raw[j]);
                }
            }
            result = std::move(unescaped);
        }
    }
    return result;
}

std::optional<int> read_java_version(const fs::path& home) {
    std::ifstream in(home / "release");
    if (!in) return std::nullopt;
    std::string line;
    constexpr std::string_view prefix = "JAVA_VERSION=\"";
    while (std::getline(in, line)) {
        if (line.rfind(prefix, 0) != 0) continue;
        size_t pos = prefix.size();
        size_t p1 = pos;
        while (p1 < line.size() && std::isdigit(static_cast<unsigned char>(line[p1]))) p1++;
        if (p1 == pos) return std::nullopt;
        int major = std::stoi(line.substr(pos, p1 - pos));
        if (major == 1 && p1 < line.size() && line[p1] == '.') {
            size_t p2 = p1 + 1;
            size_t p3 = p2;
            while (p3 < line.size() && std::isdigit(static_cast<unsigned char>(line[p3]))) p3++;
            if (p3 > p2) major = std::stoi(line.substr(p2, p3 - p2));
        }
        return major;
    }
    return std::nullopt;
}

struct JavaRuntime {
    std::string home;
    std::string java;
    int version = 0;
    bool explicit_choice = false;
    std::string source;
};

std::optional<JavaRuntime> inspect_jdk(const std::string& home, std::string source, bool explicit_choice, int min_ver) {
    if (home.empty()) return std::nullopt;
    fs::path java_bin = fs::path(home) / "bin" / "java";
    if (access(java_bin.c_str(), X_OK) != 0) return std::nullopt;
    auto version = read_java_version(home);
    if (!version || *version < min_ver) return std::nullopt;
    return JavaRuntime{home, java_bin.string(), *version, explicit_choice, std::move(source)};
}

#ifdef __APPLE__
std::optional<std::string> mac_java_home(int min_ver) {
    int pipefd[2];
    if (pipe(pipefd) != 0) return std::nullopt;
    pid_t pid = fork();
    if (pid < 0) {
        close(pipefd[0]);
        close(pipefd[1]);
        return std::nullopt;
    }
    if (pid == 0) {
        close(pipefd[0]);
        dup2(pipefd[1], STDOUT_FILENO);
        close(pipefd[1]);
        int devnull = open("/dev/null", O_WRONLY);
        if (devnull >= 0) {
            dup2(devnull, STDERR_FILENO);
            close(devnull);
        }
        std::string ver = std::to_string(min_ver) + "+";
        char* argv[] = {
            const_cast<char*>("/usr/libexec/java_home"),
            const_cast<char*>("-v"),
            ver.data(),
            nullptr
        };
        execv("/usr/libexec/java_home", argv);
        _exit(127);
    }
    close(pipefd[1]);
    std::string out;
    char buf[512];
    ssize_t n;
    while ((n = read(pipefd[0], buf, sizeof(buf))) > 0) {
        out.append(buf, static_cast<size_t>(n));
    }
    close(pipefd[0]);
    int status = 0;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) return std::nullopt;
    std::string trimmed = trim(out);
    if (trimmed.empty()) return std::nullopt;
    return trimmed;
}
#endif

std::optional<JavaRuntime> find_java_on_path(int min_ver) {
    auto path_env = get_env("PATH");
    if (!path_env) return std::nullopt;
    std::string_view sv(*path_env);
    size_t start = 0;
    while (start <= sv.size()) {
        size_t sep = sv.find(':', start);
        std::string_view dir = (sep == std::string_view::npos) ? sv.substr(start) : sv.substr(start, sep - start);
        if (!dir.empty()) {
            fs::path candidate = fs::path(dir) / "java";
            if (access(candidate.c_str(), X_OK) == 0) {
                std::error_code ec;
                fs::path resolved = fs::canonical(candidate, ec);
                if (!ec && resolved.parent_path().filename() == "bin") {
                    fs::path home = resolved.parent_path().parent_path();
                    if (auto rt = inspect_jdk(home.string(), "PATH", false, min_ver)) return rt;
                }
            }
        }
        if (sep == std::string_view::npos) break;
        start = sep + 1;
    }
    return std::nullopt;
}

std::vector<std::string> installed_jdk_homes() {
    std::vector<fs::path> roots;
    std::string h = home_dir();
#ifdef __APPLE__
    roots.push_back("/Library/Java/JavaVirtualMachines");
    if (!h.empty()) roots.push_back(fs::path(h) / "Library/Java/JavaVirtualMachines");
#else
    roots.push_back("/usr/lib/jvm");
    if (!h.empty()) roots.push_back(fs::path(h) / ".sdkman/candidates/java");
#endif
    roots.push_back(fs::path(gradle_user_home()) / "jdks");

    std::vector<std::string> homes;
    std::error_code ec;
    for (const auto& root : roots) {
        if (!fs::is_directory(root, ec)) continue;
        for (const auto& entry : fs::directory_iterator(root, ec)) {
            fs::path base = entry.path();
            fs::path mac_home = base / "Contents" / "Home";
            homes.push_back(fs::exists(mac_home, ec) ? mac_home.string() : base.string());
        }
    }
#ifdef __APPLE__
    homes.push_back("/Applications/Android Studio.app/Contents/jbr/Contents/Home");
#endif
    return homes;
}

std::optional<JavaRuntime> find_java(const char* explicit_env, const fs::path& gradle_root, int min_ver) {
    if (auto configured = get_env(explicit_env)) {
        auto rt = inspect_jdk(expand_home(*configured), explicit_env, true, min_ver);
        if (!rt) {
            log_err(std::string(explicit_env) + " must point to a JDK " + std::to_string(min_ver) + "+: " + *configured);
        }
        return rt;
    }

    if (auto p = read_gradle_property(gradle_root / "gradle.properties", "org.gradle.java.home")) {
        if (auto rt = inspect_jdk(expand_home(*p), "org.gradle.java.home", false, min_ver)) return rt;
    }
    if (auto p = read_gradle_property(fs::path(gradle_user_home()) / "gradle.properties", "org.gradle.java.home")) {
        if (auto rt = inspect_jdk(expand_home(*p), "~/.gradle/gradle.properties", false, min_ver)) return rt;
    }
    if (auto env_home = get_env("JAVA_HOME")) {
        if (auto rt = inspect_jdk(expand_home(*env_home), "JAVA_HOME", false, min_ver)) return rt;
    }

#ifdef __APPLE__
    if (auto mac = mac_java_home(min_ver)) {
        if (auto rt = inspect_jdk(*mac, "/usr/libexec/java_home", false, min_ver)) return rt;
    }
#endif

    std::vector<JavaRuntime> discovered;
    for (const auto& home : installed_jdk_homes()) {
        if (auto rt = inspect_jdk(home, "installed JDK", false, min_ver)) {
            discovered.push_back(std::move(*rt));
        }
    }
    if (!discovered.empty()) {
        auto best = std::max_element(discovered.begin(), discovered.end(),
                                     [](const JavaRuntime& a, const JavaRuntime& b) { return a.version < b.version; });
        return *best;
    }

    if (auto rt = find_java_on_path(min_ver)) return rt;

    log_err("No JDK " + std::to_string(min_ver) + "+ found. Set " + explicit_env + " or JAVA_HOME.");
    return std::nullopt;
}

int run_subprocess_to_stderr(const std::string& exe, const std::vector<std::string>& args,
                             const fs::path& cwd, const std::optional<std::string>& java_home,
                             bool search_path) {
    struct sigaction sa {};
    sa.sa_handler = forward_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;

    struct sigaction old_int {}, old_term {}, old_hup {};
    sigaction(SIGINT, &sa, &old_int);
    sigaction(SIGTERM, &sa, &old_term);
    sigaction(SIGHUP, &sa, &old_hup);
    g_received_signal = 0;

    pid_t pid = fork();
    if (pid < 0) {
        log_err(std::string("fork failed: ") + std::strerror(errno));
        sigaction(SIGINT, &old_int, nullptr);
        sigaction(SIGTERM, &old_term, nullptr);
        sigaction(SIGHUP, &old_hup, nullptr);
        return 1;
    }

    if (pid == 0) {
        setpgid(0, 0);
        sigaction(SIGINT, &old_int, nullptr);
        sigaction(SIGTERM, &old_term, nullptr);
        sigaction(SIGHUP, &old_hup, nullptr);

        dup2(STDERR_FILENO, STDOUT_FILENO);
        if (chdir(cwd.c_str()) != 0) _exit(126);
        if (java_home) setenv("JAVA_HOME", java_home->c_str(), 1);

        std::vector<char*> argv;
        argv.reserve(args.size() + 2);
        argv.push_back(const_cast<char*>(exe.c_str()));
        for (const auto& a : args) argv.push_back(const_cast<char*>(a.c_str()));
        argv.push_back(nullptr);

        if (search_path) execvp(exe.c_str(), argv.data());
        else execv(exe.c_str(), argv.data());
        _exit(127);
    }

    setpgid(pid, pid);
    g_child_pgid = pid;

    int status = 0;
    for (;;) {
        pid_t r = waitpid(pid, &status, 0);
        if (r == pid) break;
        if (r < 0 && errno == EINTR) {
            int sig = static_cast<int>(g_received_signal);
            if (sig != 0) {
                kill(-pid, sig);
                for (int waited = 0; waited < 150; ++waited) {
                    pid_t w = waitpid(pid, &status, WNOHANG);
                    if (w == pid || (w < 0 && errno != EINTR)) goto done_wait;
                    usleep(100'000);
                }
                kill(-pid, SIGKILL);
                while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
                goto done_wait;
            }
            continue;
        }
        break;
    }
done_wait:

    g_child_pgid = 0;
    sigaction(SIGINT, &old_int, nullptr);
    sigaction(SIGTERM, &old_term, nullptr);
    sigaction(SIGHUP, &old_hup, nullptr);

    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}

fs::path resolve_repo_root(const char* argv0) {
    if (auto env_home = get_env("KODA_HOME")) return fs::path(*env_home);
    if (std::strlen(KODA_REPO_ROOT) > 0) return fs::path(KODA_REPO_ROOT);
    std::error_code ec;
    fs::path exe = fs::canonical(argv0, ec);
    if (!ec) {
        fs::path parent = exe.parent_path().parent_path();
        if (fs::exists(parent / "server" / "kotlin-lsp", ec)) return parent;
        if (fs::exists(exe.parent_path() / "kotlin-lsp", ec)) return exe.parent_path().parent_path();
    }
    return fs::current_path();
}

std::optional<std::string> build_classpath(const fs::path& lib_dir) {
    std::error_code ec;
    if (!fs::is_directory(lib_dir, ec)) return std::nullopt;
    std::vector<std::string> jars;
    for (const auto& entry : fs::directory_iterator(lib_dir, ec)) {
        if (entry.path().extension() == ".jar") {
            jars.push_back(entry.path().string());
        }
    }
    if (jars.empty()) return std::nullopt;
    std::sort(jars.begin(), jars.end());
    std::string cp;
    for (size_t i = 0; i < jars.size(); ++i) {
        if (i > 0) cp.push_back(':');
        cp += jars[i];
    }
    return cp;
}

std::string resolve_node_exe() {
    if (std::strlen(KODA_NODE) > 0 && std::string_view(KODA_NODE).find('/') != std::string_view::npos) {
        if (access(KODA_NODE, X_OK) == 0) return KODA_NODE;
    }
    return "node";
}

bool run_zed_sync_if_needed(const fs::path& repo, const fs::path& root, bool force_sync) {
    fs::path data_dir = root / ".gradle" / "koda";
    fs::path model_file = data_dir / "model.json";
    fs::path modules_file = data_dir / "modules.json";

    std::error_code ec;
    if (!force_sync && fs::exists(modules_file, ec)) return true;

    fs::create_directories(data_dir, ec);
    auto sync_java = find_java("KODA_GRADLE_JAVA_HOME", root, kMinSyncJavaVersion);
    if (!sync_java) return false;

    fs::path sync_jar = repo / "server" / "koda-sync.jar";
    fs::path init_script = repo / "gradle" / "koda.init.gradle";
    if (!fs::exists(sync_jar, ec)) {
        log_err("Sync sidecar not found at " + sync_jar.string() + ". Run \"npm run build:sidecar\".");
        return false;
    }

    std::string generate = get_env("KODA_GENERATE").value_or("light");
    std::string lib_sources = get_env("KODA_LIBRARY_SOURCES").value_or("download");
    log_err("Syncing " + root.string() + " with Gradle (Java " + std::to_string(sync_java->version) +
            " from " + sync_java->source + ", generate=" + generate + ")");

    std::vector<std::string> sync_args = {
        "-jar", sync_jar.string(),
        "--project-dir", root.string(),
        "--init-script", init_script.string(),
        "--out", model_file.string(),
        "--generate", generate,
        "--stop-daemon",
    };
    if (auto variant = get_env("KODA_VARIANT")) {
        sync_args.push_back("--variant");
        sync_args.push_back(*variant);
    }
    if (sync_java->explicit_choice) {
        sync_args.push_back("--java-home");
        sync_args.push_back(sync_java->home);
    }
    if (lib_sources == "download") {
        sync_args.push_back("--download-sources");
    }
    if (auto gradle_args = get_env("KODA_GRADLE_ARGS")) {
        for (const auto& ga : split_args(*gradle_args)) {
            sync_args.push_back("--gradle-arg");
            sync_args.push_back(ga);
        }
    }

    int sync_code = run_subprocess_to_stderr(sync_java->java, sync_args, root, sync_java->home, false);
    if (sync_code != 0) {
        log_err("Sync exited with code " + std::to_string(sync_code));
        return false;
    }

    fs::path converter = repo / "dist" / "zed-launcher.cjs";
    if (!fs::exists(converter, ec)) {
        log_err("Converter not found at " + converter.string() + ". Run \"node esbuild.mjs --production\".");
        return false;
    }
    std::string node_exe = resolve_node_exe();
    bool node_search_path = (node_exe.find('/') == std::string::npos);
    std::vector<std::string> convert_args = {
        converter.string(),
        "--convert-only",
        "--root", root.string(),
    };
    int convert_code = run_subprocess_to_stderr(node_exe, convert_args, root, std::nullopt, node_search_path);
    if (convert_code != 0) {
        log_err("Model conversion failed with code " + std::to_string(convert_code));
        return false;
    }
    return true;
}

std::optional<koda::proxy::BackendCommand> build_jvm_backend_command(
    const fs::path& repo,
    const fs::path& root,
    const std::vector<std::string>& forwarded) {
    fs::path lib_dir = repo / "server" / "kotlin-lsp" / "lib";
    auto classpath = build_classpath(lib_dir);
    if (!classpath) {
        log_err("Kotlin server not found at " + (repo / "server" / "kotlin-lsp").string() + ". Run \"npm run build:lsp\".");
        return std::nullopt;
    }
    auto server_java = find_java("KODA_JAVA_HOME", root, kMinServerJavaVersion);
    if (!server_java) return std::nullopt;

    std::vector<std::string> jvm_args;
    if (auto env_jvm = get_env("KODA_JVM_ARGS")) {
        jvm_args = split_args(*env_jvm);
    } else {
        jvm_args = {
            "-Xmx3g",
            "-XX:+UseG1GC",
            "-XX:G1PeriodicGCInterval=30000",
            "-XX:MinHeapFreeRatio=10",
            "-XX:MaxHeapFreeRatio=30",
            "-XX:+UseStringDeduplication",
            "--enable-native-access=ALL-UNNAMED",
        };
    }
    if (server_java->version >= 24) {
        bool has_unsafe = false;
        for (const auto& a : jvm_args) {
            if (a.rfind("--sun-misc-unsafe-memory-access=", 0) == 0) {
                has_unsafe = true;
                break;
            }
        }
        if (!has_unsafe) jvm_args.push_back("--sun-misc-unsafe-memory-access=allow");
    }

    log_err("Starting the Kotlin server for " + root.string() + " with Java " +
            std::to_string(server_java->version) + " (" + server_java->source + ")");

    koda::proxy::BackendCommand cmd;
    cmd.executable = server_java->java;
    cmd.cwd = root;
    cmd.java_home = server_java->home;
    for (const auto& a : jvm_args) cmd.args.push_back(a);
    cmd.args.push_back("-cp");
    cmd.args.push_back(*classpath);
    cmd.args.push_back("org.kotlinlsp.MainKt");
    for (const auto& f : forwarded) cmd.args.push_back(f);
    return cmd;
}

int run_benchmark(const fs::path& dir) {
    fs::path cache_file = fs::temp_directory_path() / ("koda-bench-" + std::to_string(::getpid()) + ".bin");
    std::error_code ec;
    fs::remove(cache_file, ec);

    koda::index::SymbolIndex cold_idx;
    cold_idx.set_cache_path(cache_file);
    auto t0 = std::chrono::steady_clock::now();
    auto cold_stats = cold_idx.build_workspace(dir);
    double cold_ms = std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();

    std::vector<double> warm_runs;
    std::vector<double> query_runs;
    for (int i = 0; i < 15; ++i) {
        koda::index::SymbolIndex warm_idx;
        warm_idx.set_cache_path(cache_file);
        auto wt0 = std::chrono::steady_clock::now();
        warm_idx.build_workspace(dir);
        warm_runs.push_back(std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - wt0).count());

        auto qt0 = std::chrono::steady_clock::now();
        auto res = warm_idx.workspace_symbols("Server", 50);
        (void)res;
        query_runs.push_back(std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - qt0).count());
    }

    std::sort(warm_runs.begin(), warm_runs.end());
    std::sort(query_runs.begin(), query_runs.end());
    fs::remove(cache_file, ec);

    std::cout << std::fixed << std::setprecision(2)
              << "PROXY_INDEX_BENCH files=" << cold_stats.files_total
              << " symbols=" << cold_stats.symbols_total
              << " cold_ms=" << cold_ms
              << " warm_mmap_median_ms=" << warm_runs[warm_runs.size() / 2]
              << " (min=" << warm_runs.front() << ", max=" << warm_runs.back() << ")"
              << " workspace_symbol_median_ms=" << query_runs[query_runs.size() / 2]
              << " (min=" << query_runs.front() << ", max=" << query_runs.back() << ")\n";
    return 0;
}

}

int main(int argc, char* argv[]) {
    bool force_sync = false;
    bool direct_mode = false;
    bool proxy_mode = false;
    bool no_backend = false;
    std::string server_cmd;
    std::string benchmark_dir;
    fs::path root = fs::current_path();
    std::vector<std::string> forwarded;

    for (int i = 1; i < argc; ++i) {
        std::string_view arg(argv[i]);
        if (arg == "--version" || arg == "-v") {
            std::cout << "koda-lsp " << KODA_VERSION << " (native C++20 hybrid proxy)\n";
            return 0;
        } else if (arg == "--sync") {
            force_sync = true;
        } else if (arg == "--direct") {
            direct_mode = true;
        } else if (arg == "--proxy") {
            proxy_mode = true;
        } else if (arg == "--no-backend") {
            no_backend = true;
        } else if (arg == "--server-cmd" && i + 1 < argc) {
            server_cmd = argv[++i];
        } else if (arg == "--benchmark-index" && i + 1 < argc) {
            benchmark_dir = argv[++i];
        } else if (arg == "--root" && i + 1 < argc) {
            root = fs::weakly_canonical(fs::path(argv[++i]));
        } else {
            forwarded.emplace_back(arg);
        }
    }

    if (!benchmark_dir.empty()) {
        return run_benchmark(fs::weakly_canonical(fs::path(benchmark_dir)));
    }

    fs::path repo = resolve_repo_root(argv[0]);

    if (direct_mode) {
        if (!run_zed_sync_if_needed(repo, root, force_sync)) return 1;
        auto cmd = build_jvm_backend_command(repo, root, forwarded);
        if (!cmd) return 1;
        if (chdir(cmd->cwd.c_str()) != 0) {
            log_err("Could not chdir to " + cmd->cwd.string() + ": " + std::strerror(errno));
            return 1;
        }
        if (cmd->java_home) setenv("JAVA_HOME", cmd->java_home->c_str(), 1);
        std::vector<char*> c_argv;
        c_argv.reserve(cmd->args.size() + 2);
        c_argv.push_back(cmd->executable.data());
        for (auto& a : cmd->args) c_argv.push_back(a.data());
        c_argv.push_back(nullptr);
        execv(cmd->executable.c_str(), c_argv.data());
        log_err("execv(" + cmd->executable + ") failed: " + std::strerror(errno));
        return 127;
    }

    koda::proxy::ProxyConfig cfg;
    cfg.root = root;
    cfg.version = KODA_VERSION;

    if (!no_backend) {
        if (proxy_mode && !server_cmd.empty()) {
            cfg.prepare_backend = [server_cmd, forwarded](const fs::path& ws_root) -> std::optional<koda::proxy::BackendCommand> {
                koda::proxy::BackendCommand cmd;
                cmd.executable = server_cmd;
                cmd.args = forwarded;
                cmd.cwd = ws_root;
                cmd.search_path = (server_cmd.find('/') == std::string::npos);
                return cmd;
            };
        } else {
            cfg.prepare_backend = [repo, force_sync, forwarded](const fs::path& ws_root) -> std::optional<koda::proxy::BackendCommand> {
                if (!run_zed_sync_if_needed(repo, ws_root, force_sync)) return std::nullopt;
                return build_jvm_backend_command(repo, ws_root, forwarded);
            };
        }
    }

    koda::proxy::HybridLspProxy proxy(std::move(cfg));
    return proxy.run();
}
