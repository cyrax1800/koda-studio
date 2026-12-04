#pragma once

#include "json.hpp"
#include "lsp_io.hpp"
#include "symbol_index.hpp"

#include <atomic>
#include <cerrno>
#include <chrono>
#include <csignal>
#include <cstring>
#include <filesystem>
#include <functional>
#include <iostream>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <utility>
#include <vector>

namespace koda::proxy {

namespace fs = std::filesystem;

struct BackendCommand {
    std::string executable;
    std::vector<std::string> args;
    fs::path cwd;
    std::optional<std::string> java_home;
    std::optional<std::string> java_opts;
    bool search_path = false;
};

struct ProxyConfig {
    fs::path root;
    std::string version = "0.2.0";
    std::function<std::optional<BackendCommand>(const fs::path& root)> prepare_backend;
};

inline json::Value make_response(const json::Value& id, json::Value result) {
    json::Value msg = json::Value::object();
    msg.set("jsonrpc", "2.0");
    msg.set("id", id);
    msg.set("result", std::move(result));
    return msg;
}

inline json::Value make_notification(std::string method, json::Value params) {
    json::Value msg = json::Value::object();
    msg.set("jsonrpc", "2.0");
    msg.set("method", std::move(method));
    msg.set("params", std::move(params));
    return msg;
}

inline json::Value make_request(int64_t id, std::string method, json::Value params) {
    json::Value msg = json::Value::object();
    msg.set("jsonrpc", "2.0");
    msg.set("id", id);
    msg.set("method", std::move(method));
    msg.set("params", std::move(params));
    return msg;
}

inline json::Value default_empty_for_method(std::string_view method) {
    if (method == "textDocument/references" ||
        method == "textDocument/implementation" ||
        method == "textDocument/codeAction" ||
        method == "textDocument/formatting" ||
        method == "textDocument/inlayHint" ||
        method == "textDocument/definition" ||
        method == "textDocument/documentSymbol" ||
        method == "workspace/symbol") {
        return json::Value::array();
    }
    if (method == "textDocument/completion" || method == "kotlin/smartCompletion") {
        json::Value list = json::Value::object();
        list.set("isIncomplete", true);
        list.set("items", json::Value::array());
        return list;
    }
    if (method == "textDocument/semanticTokens/full" || method == "textDocument/semanticTokens/range") {
        json::Value tok = json::Value::object();
        tok.set("data", json::Value::array());
        return tok;
    }
    return json::Value(nullptr);
}

inline json::Value build_server_capabilities(const std::string& version) {
    json::Value caps = json::Value::object();
    caps.set("textDocumentSync", 2);
    caps.set("hoverProvider", true);
    caps.set("definitionProvider", true);

    json::Value comp = json::Value::object();
    comp.set("resolveProvider", false);
    json::Array comp_triggers;
    comp_triggers.emplace_back(".");
    comp_triggers.emplace_back("@");
    comp.set("triggerCharacters", std::move(comp_triggers));
    caps.set("completionProvider", std::move(comp));

    caps.set("implementationProvider", true);

    json::Value ca = json::Value::object();
    json::Array ca_kinds;
    ca_kinds.emplace_back("quickfix");
    ca_kinds.emplace_back("source.organizeImports");
    ca.set("codeActionKinds", std::move(ca_kinds));
    caps.set("codeActionProvider", std::move(ca));

    caps.set("documentFormattingProvider", true);
    caps.set("referencesProvider", true);
    caps.set("documentSymbolProvider", true);
    caps.set("workspaceSymbolProvider", true);
    caps.set("renameProvider", true);
    caps.set("inlayHintProvider", true);

    json::Value sig = json::Value::object();
    json::Array sig_triggers;
    sig_triggers.emplace_back("(");
    sig_triggers.emplace_back(",");
    json::Array sig_retriggers;
    sig_retriggers.emplace_back(",");
    sig_retriggers.emplace_back("=");
    sig.set("triggerCharacters", std::move(sig_triggers));
    sig.set("retriggerCharacters", std::move(sig_retriggers));
    caps.set("signatureHelpProvider", std::move(sig));

    json::Value legend = json::Value::object();
    json::Array ttypes;
    for (const char* t : {
             "namespace", "class", "enum", "interface", "struct", "typeParameter", "type",
             "parameter", "variable", "property", "enumMember", "decorator", "event",
             "function", "method", "macro", "label", "comment", "string", "keyword",
             "number", "regexp", "operator"}) {
        ttypes.emplace_back(t);
    }
    json::Array tmods;
    for (const char* m : {
             "declaration", "definition", "readonly", "static", "deprecated", "abstract",
             "async", "modification", "documentation", "defaultLibrary"}) {
        tmods.emplace_back(m);
    }
    legend.set("tokenTypes", std::move(ttypes));
    legend.set("tokenModifiers", std::move(tmods));

    json::Value sem = json::Value::object();
    sem.set("legend", std::move(legend));
    sem.set("full", true);
    sem.set("range", true);
    caps.set("semanticTokensProvider", std::move(sem));

    json::Value info = json::Value::object();
    info.set("name", "koda-lsp");
    info.set("version", version);

    json::Value res = json::Value::object();
    res.set("capabilities", std::move(caps));
    res.set("serverInfo", std::move(info));
    return res;
}

class HybridLspProxy {
public:
    explicit HybridLspProxy(ProxyConfig cfg)
        : cfg_(std::move(cfg)),
          client_reader_(STDIN_FILENO),
          client_writer_(STDOUT_FILENO) {}

    ~HybridLspProxy() {
        stop_backend();
    }

    int run() {
        std::signal(SIGPIPE, SIG_IGN);

        for (;;) {
            auto raw = client_reader_.read_message();
            if (!raw) break;
            auto parsed = json::parse(*raw);
            if (!parsed || !parsed->is_object()) continue;

            const auto* method_v = parsed->get("method");
            const auto* id_v = parsed->get("id");

            if (!method_v && id_v) {
                forward_client_response_to_backend(*parsed);
                continue;
            }
            if (!method_v || !method_v->is_string()) continue;
            const std::string& method = method_v->as_string();

            if (method == "initialize" && id_v) {
                handle_initialize(*id_v, *parsed);
                continue;
            }
            if (method == "initialized") {
                handle_initialized();
                continue;
            }
            if (method == "shutdown" && id_v) {
                handle_shutdown(*id_v);
                continue;
            }
            if (method == "exit") {
                break;
            }
            if (method == "textDocument/didOpen") {
                handle_did_open(*parsed);
                continue;
            }
            if (method == "textDocument/didChange") {
                handle_did_change(*parsed);
                continue;
            }
            if (method == "textDocument/didClose") {
                handle_did_close(*parsed);
                continue;
            }
            if (method == "textDocument/didSave") {
                handle_did_save(*parsed);
                continue;
            }
            if (method == "workspace/didChangeWatchedFiles") {
                handle_watched_files(*parsed);
                continue;
            }
            if (method == "$/cancelRequest") {
                handle_cancel(*parsed);
                continue;
            }
            if (method == "textDocument/documentSymbol" && id_v) {
                handle_document_symbol(*id_v, *parsed);
                continue;
            }
            if (method == "workspace/symbol" && id_v) {
                handle_workspace_symbol(*id_v, *parsed);
                continue;
            }
            if (method == "textDocument/definition" && id_v) {
                handle_definition(*id_v, *parsed);
                continue;
            }
            if (method == "textDocument/completion" && id_v) {
                handle_completion(*id_v, *parsed);
                continue;
            }

            if (id_v) {
                if (backend_ready_.load(std::memory_order_acquire)) {
                    forward_client_request_to_backend(*id_v, method, *parsed);
                } else {
                    send_to_client(make_response(*id_v, default_empty_for_method(method)));
                }
            } else {
                if (backend_ready_.load(std::memory_order_acquire)) {
                    send_to_backend(*raw);
                }
            }
        }

        stop_backend();
        return 0;
    }

private:
    struct PendingRequest {
        json::Value client_id;
        std::string method;
    };

    ProxyConfig cfg_;
    lsp::LspReader client_reader_;
    lsp::LspWriter client_writer_;
    index::SymbolIndex index_;

    fs::path workspace_root_;
    json::Value saved_init_params_;
    bool has_init_params_ = false;
    bool initialized_started_ = false;

    std::atomic<bool> shutting_down_{false};
    std::atomic<bool> backend_ready_{false};
    std::atomic<int64_t> next_backend_id_{1'000'000};
    int64_t init_backend_id_ = -1;

    std::mutex state_mu_;
    std::unique_ptr<lsp::LspWriter> backend_writer_;
    pid_t backend_pid_ = -1;
    std::unordered_map<int64_t, PendingRequest> pending_requests_;
    std::unordered_map<std::string, int64_t> client_id_to_backend_id_;
    std::unordered_set<std::string> server_req_ids_;

    std::thread index_thread_;
    std::thread backend_boot_thread_;
    std::thread backend_reader_thread_;

    static std::string id_key(const json::Value& id) {
        return json::dump(id);
    }

    void send_to_client(const json::Value& msg) {
        client_writer_.write_message(json::dump(msg));
    }

    bool send_to_backend(std::string_view raw) {
        std::lock_guard<std::mutex> lock(state_mu_);
        if (!backend_writer_) return false;
        return backend_writer_->write_message(raw);
    }

    void log_info(std::string msg) {
        json::Value params = json::Value::object();
        params.set("type", 3);
        params.set("message", std::move(msg));
        send_to_client(make_notification("window/logMessage", std::move(params)));
    }

    void handle_initialize(const json::Value& id, const json::Value& req) {
        const auto* params = req.get("params");
        if (params && params->is_object()) {
            saved_init_params_ = *params;
            has_init_params_ = true;

            std::string root_uri;
            if (const auto* wfs = params->get("workspaceFolders"); wfs && wfs->is_array() && !wfs->as_array().empty()) {
                if (const auto* u = wfs->as_array()[0].get("uri"); u && u->is_string()) {
                    root_uri = u->as_string();
                }
            }
            if (root_uri.empty()) {
                if (const auto* ru = params->get("rootUri"); ru && ru->is_string()) {
                    root_uri = ru->as_string();
                }
            }
            if (!root_uri.empty()) {
                workspace_root_ = fs::path(index::uri_to_path(root_uri));
            } else {
                workspace_root_ = cfg_.root;
            }

            fs::path cache_dir;
            if (const auto* opts = params->get("initializationOptions"); opts && opts->is_object()) {
                if (const auto* idx = opts->get("indexDir"); idx && idx->is_string() && !idx->as_string().empty()) {
                    cache_dir = fs::path(idx->as_string());
                }
            }
            if (cache_dir.empty()) {
                cache_dir = workspace_root_ / ".gradle" / "koda";
            }
            index_.set_cache_path(cache_dir / "koda-fast-symbols.bin");
        } else {
            workspace_root_ = cfg_.root;
        }

        send_to_client(make_response(id, build_server_capabilities(cfg_.version)));

        index_thread_ = std::thread([this]() {
            auto t0 = std::chrono::steady_clock::now();
            auto stats = index_.build_workspace(workspace_root_);
            auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                          std::chrono::steady_clock::now() - t0)
                          .count();
            log_info("[koda-proxy] Fast C++ index: " + std::to_string(stats.files_total) + " files (" +
                     std::to_string(stats.files_reparsed) + " parsed), " + std::to_string(stats.symbols_total) +
                     " symbols in " + std::to_string(ms) + " ms" +
                     (stats.loaded_from_cache ? " (mmap cache)" : ""));
        });
    }

    void handle_initialized() {
        if (initialized_started_) return;
        initialized_started_ = true;
        if (!cfg_.prepare_backend) return;

        backend_boot_thread_ = std::thread([this]() {
            if (shutting_down_.load(std::memory_order_acquire)) return;
            auto cmd = cfg_.prepare_backend(workspace_root_);
            if (!cmd || shutting_down_.load(std::memory_order_acquire)) return;
            start_backend_process(*cmd);
        });
    }

    void start_backend_process(const BackendCommand& cmd) {
        int to_child[2];
        int from_child[2];
        if (::pipe(to_child) != 0) return;
        if (::pipe(from_child) != 0) {
            ::close(to_child[0]);
            ::close(to_child[1]);
            return;
        }

        pid_t pid = ::fork();
        if (pid < 0) {
            ::close(to_child[0]);
            ::close(to_child[1]);
            ::close(from_child[0]);
            ::close(from_child[1]);
            return;
        }

        if (pid == 0) {
            ::setpgid(0, 0);
            ::dup2(to_child[0], STDIN_FILENO);
            ::dup2(from_child[1], STDOUT_FILENO);
            ::close(to_child[0]);
            ::close(to_child[1]);
            ::close(from_child[0]);
            ::close(from_child[1]);

            if (!cmd.cwd.empty()) {
                if (::chdir(cmd.cwd.c_str()) != 0) _exit(126);
            }
            if (cmd.java_home) ::setenv("JAVA_HOME", cmd.java_home->c_str(), 1);
            if (cmd.java_opts) ::setenv("JAVA_OPTS", cmd.java_opts->c_str(), 1);

            std::vector<char*> argv;
            argv.reserve(cmd.args.size() + 2);
            argv.push_back(const_cast<char*>(cmd.executable.c_str()));
            for (const auto& a : cmd.args) argv.push_back(const_cast<char*>(a.c_str()));
            argv.push_back(nullptr);

            if (cmd.search_path) ::execvp(cmd.executable.c_str(), argv.data());
            else ::execv(cmd.executable.c_str(), argv.data());
            _exit(127);
        }

        ::setpgid(pid, pid);
        ::close(to_child[0]);
        ::close(from_child[1]);

        {
            std::lock_guard<std::mutex> lock(state_mu_);
            if (shutting_down_.load(std::memory_order_acquire)) {
                ::close(to_child[1]);
                ::close(from_child[0]);
                ::kill(-pid, SIGTERM);
                int status = 0;
                ::waitpid(pid, &status, 0);
                return;
            }
            backend_pid_ = pid;
            backend_writer_ = std::make_unique<lsp::LspWriter>(to_child[1]);
            init_backend_id_ = next_backend_id_.fetch_add(1, std::memory_order_relaxed);
        }

        backend_reader_thread_ = std::thread([this, read_fd = from_child[0]]() {
            backend_read_loop(read_fd);
            ::close(read_fd);
        });

        json::Value init_req = make_request(
            init_backend_id_,
            "initialize",
            has_init_params_ ? saved_init_params_ : json::Value::object());
        send_to_backend(json::dump(init_req));
    }

    void backend_read_loop(int read_fd) {
        lsp::LspReader reader(read_fd);
        for (;;) {
            auto raw = reader.read_message();
            if (!raw) break;
            auto parsed = json::parse(*raw);
            if (!parsed || !parsed->is_object()) continue;

            const auto* method_v = parsed->get("method");
            const auto* id_v = parsed->get("id");

            if (!method_v && id_v) {
                if (id_v->is_int() && id_v->as_int() == init_backend_id_) {
                    complete_backend_handshake();
                    continue;
                }
                if (id_v->is_int()) {
                    std::optional<PendingRequest> pending;
                    {
                        std::lock_guard<std::mutex> lock(state_mu_);
                        auto it = pending_requests_.find(id_v->as_int());
                        if (it != pending_requests_.end()) {
                            pending = std::move(it->second);
                            client_id_to_backend_id_.erase(id_key(pending->client_id));
                            pending_requests_.erase(it);
                        }
                    }
                    if (pending) {
                        json::Value reply = *parsed;
                        reply.set("id", pending->client_id);
                        send_to_client(reply);
                    }
                }
                continue;
            }

            if (method_v && id_v) {
                {
                    std::lock_guard<std::mutex> lock(state_mu_);
                    server_req_ids_.insert(id_key(*id_v));
                }
                client_writer_.write_message(*raw);
                continue;
            }

            client_writer_.write_message(*raw);
        }

        backend_ready_.store(false, std::memory_order_release);
        std::vector<PendingRequest> orphaned;
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            orphaned.reserve(pending_requests_.size());
            for (auto& [_, p] : pending_requests_) orphaned.push_back(std::move(p));
            pending_requests_.clear();
            client_id_to_backend_id_.clear();
            server_req_ids_.clear();
        }
        if (!shutting_down_.load(std::memory_order_acquire)) {
            for (const auto& p : orphaned) {
                send_to_client(make_response(p.client_id, default_empty_for_method(p.method)));
            }
        }
    }

    void complete_backend_handshake() {
        send_to_backend(json::dump(make_notification("initialized", json::Value::object())));
        auto open_docs = index_.snapshot_open_docs();
        for (const auto& doc : open_docs) {
            json::Value td = json::Value::object();
            td.set("uri", doc.uri);
            td.set("languageId", doc.language_id);
            td.set("version", doc.version);
            td.set("text", doc.text);
            json::Value params = json::Value::object();
            params.set("textDocument", std::move(td));
            send_to_backend(json::dump(make_notification("textDocument/didOpen", std::move(params))));
        }
        backend_ready_.store(true, std::memory_order_release);
        log_info("[koda-proxy] Kotlin K2 backend ready (" + std::to_string(open_docs.size()) + " open docs synced)");
    }

    void forward_client_request_to_backend(const json::Value& client_id, const std::string& method, const json::Value& req) {
        int64_t bid = next_backend_id_.fetch_add(1, std::memory_order_relaxed);
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            pending_requests_[bid] = PendingRequest{client_id, method};
            client_id_to_backend_id_[id_key(client_id)] = bid;
        }
        json::Value fwd = req;
        fwd.set("id", bid);
        if (!send_to_backend(json::dump(fwd))) {
            std::lock_guard<std::mutex> lock(state_mu_);
            pending_requests_.erase(bid);
            client_id_to_backend_id_.erase(id_key(client_id));
            send_to_client(make_response(client_id, default_empty_for_method(method)));
        }
    }

    void forward_client_response_to_backend(const json::Value& resp) {
        const auto* id_v = resp.get("id");
        if (!id_v) return;
        std::string key = id_key(*id_v);
        bool matched = false;
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            matched = server_req_ids_.erase(key) > 0;
        }
        if (matched) send_to_backend(json::dump(resp));
    }

    void handle_did_open(const json::Value& msg) {
        if (const auto* params = msg.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                const auto* uri = td->get("uri");
                const auto* text = td->get("text");
                if (uri && uri->is_string() && text && text->is_string()) {
                    std::string lang = td->get("languageId") ? td->get("languageId")->as_string() : "kotlin";
                    int64_t ver = td->get("version") ? td->get("version")->as_int() : 0;
                    index_.on_did_open(uri->as_string(), std::move(lang), ver, text->as_string());
                }
            }
        }
        if (backend_ready_.load(std::memory_order_acquire)) send_to_backend(json::dump(msg));
    }

    void handle_did_change(const json::Value& msg) {
        if (const auto* params = msg.get("params")) {
            const auto* td = params->get("textDocument");
            const auto* changes = params->get("contentChanges");
            if (td && changes && changes->is_array()) {
                const auto* uri = td->get("uri");
                if (uri && uri->is_string()) {
                    int64_t ver = td->get("version") ? td->get("version")->as_int() : 0;
                    index_.on_did_change(uri->as_string(), ver, changes->as_array());
                }
            }
        }
        if (backend_ready_.load(std::memory_order_acquire)) send_to_backend(json::dump(msg));
    }

    void handle_did_close(const json::Value& msg) {
        if (const auto* params = msg.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                if (const auto* uri = td->get("uri"); uri && uri->is_string()) {
                    index_.on_did_close(uri->as_string());
                }
            }
        }
        if (backend_ready_.load(std::memory_order_acquire)) send_to_backend(json::dump(msg));
    }

    void handle_did_save(const json::Value& msg) {
        if (const auto* params = msg.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                if (const auto* uri = td->get("uri"); uri && uri->is_string()) {
                    index_.on_file_saved_or_changed(uri->as_string());
                }
            }
        }
        if (backend_ready_.load(std::memory_order_acquire)) send_to_backend(json::dump(msg));
    }

    void handle_watched_files(const json::Value& msg) {
        if (const auto* params = msg.get("params")) {
            if (const auto* changes = params->get("changes"); changes && changes->is_array()) {
                for (const auto& ch : changes->as_array()) {
                    if (const auto* uri = ch.get("uri"); uri && uri->is_string()) {
                        index_.on_file_saved_or_changed(uri->as_string());
                    }
                }
            }
        }
        if (backend_ready_.load(std::memory_order_acquire)) send_to_backend(json::dump(msg));
    }

    void handle_cancel(const json::Value& msg) {
        const auto* params = msg.get("params");
        if (!params) return;
        const auto* id_v = params->get("id");
        if (!id_v) return;
        std::optional<int64_t> bid;
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            auto it = client_id_to_backend_id_.find(id_key(*id_v));
            if (it != client_id_to_backend_id_.end()) bid = it->second;
        }
        if (bid) {
            json::Value p = json::Value::object();
            p.set("id", *bid);
            send_to_backend(json::dump(make_notification("$/cancelRequest", std::move(p))));
        }
    }

    void handle_document_symbol(const json::Value& id, const json::Value& req) {
        std::string uri;
        if (const auto* params = req.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                if (const auto* u = td->get("uri"); u && u->is_string()) uri = u->as_string();
            }
        }
        send_to_client(make_response(id, uri.empty() ? json::Value::array() : index_.document_symbols(uri)));
    }

    void handle_workspace_symbol(const json::Value& id, const json::Value& req) {
        std::string query;
        if (const auto* params = req.get("params")) {
            if (const auto* q = params->get("query"); q && q->is_string()) query = q->as_string();
        }
        send_to_client(make_response(id, index_.workspace_symbols(query)));
    }

    void handle_definition(const json::Value& id, const json::Value& req) {
        if (backend_ready_.load(std::memory_order_acquire)) {
            forward_client_request_to_backend(id, "textDocument/definition", req);
            return;
        }
        std::string uri;
        uint32_t line = 0, col = 0;
        if (const auto* params = req.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                if (const auto* u = td->get("uri"); u && u->is_string()) uri = u->as_string();
            }
            if (const auto* pos = params->get("position")) {
                if (const auto* l = pos->get("line")) line = static_cast<uint32_t>(l->as_int());
                if (const auto* c = pos->get("character")) col = static_cast<uint32_t>(c->as_int());
            }
        }
        send_to_client(make_response(id, uri.empty() ? json::Value::array() : index_.fast_definition(uri, line, col)));
    }

    void handle_completion(const json::Value& id, const json::Value& req) {
        if (backend_ready_.load(std::memory_order_acquire)) {
            forward_client_request_to_backend(id, "textDocument/completion", req);
            return;
        }
        std::string uri;
        uint32_t line = 0, col = 0;
        if (const auto* params = req.get("params")) {
            if (const auto* td = params->get("textDocument")) {
                if (const auto* u = td->get("uri"); u && u->is_string()) uri = u->as_string();
            }
            if (const auto* pos = params->get("position")) {
                if (const auto* l = pos->get("line")) line = static_cast<uint32_t>(l->as_int());
                if (const auto* c = pos->get("character")) col = static_cast<uint32_t>(c->as_int());
            }
        }
        send_to_client(make_response(
            id,
            uri.empty() ? default_empty_for_method("textDocument/completion") : index_.fast_completion(uri, line, col)));
    }

    void handle_shutdown(const json::Value& id) {
        shutting_down_.store(true, std::memory_order_release);
        if (backend_ready_.load(std::memory_order_acquire)) {
            int64_t sid = next_backend_id_.fetch_add(1, std::memory_order_relaxed);
            send_to_backend(json::dump(make_request(sid, "shutdown", json::Value(nullptr))));
        }
        send_to_client(make_response(id, json::Value(nullptr)));
    }

    void stop_backend() {
        shutting_down_.store(true, std::memory_order_release);
        backend_ready_.store(false, std::memory_order_release);

        pid_t pid = -1;
        {
            std::lock_guard<std::mutex> lock(state_mu_);
            if (backend_writer_) {
                backend_writer_->write_message(json::dump(make_notification("exit", json::Value(nullptr))));
                backend_writer_->close_fd();
                backend_writer_.reset();
            }
            pid = backend_pid_;
            backend_pid_ = -1;
        }

        if (pid > 0) {
            int status = 0;
            bool exited = false;
            for (int i = 0; i < 20; ++i) {
                pid_t r = ::waitpid(pid, &status, WNOHANG);
                if (r == pid || (r < 0 && errno != EINTR)) {
                    exited = true;
                    break;
                }
                ::usleep(100'000);
            }
            if (!exited) {
                ::kill(-pid, SIGTERM);
                for (int i = 0; i < 10; ++i) {
                    pid_t r = ::waitpid(pid, &status, WNOHANG);
                    if (r == pid || (r < 0 && errno != EINTR)) {
                        exited = true;
                        break;
                    }
                    ::usleep(100'000);
                }
            }
            if (!exited) {
                ::kill(-pid, SIGKILL);
                while (::waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
            }
        }

        if (backend_boot_thread_.joinable()) backend_boot_thread_.join();
        if (backend_reader_thread_.joinable()) backend_reader_thread_.join();
        if (index_thread_.joinable()) index_thread_.join();
    }
};

}
