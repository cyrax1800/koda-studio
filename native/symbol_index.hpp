#pragma once

#include "json.hpp"
#include "kotlin_parser.hpp"

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <filesystem>
#include <fstream>
#include <shared_mutex>
#include <string>
#include <string_view>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace koda::index {

namespace fs = std::filesystem;

inline std::string to_lower_ascii(std::string_view s) {
    std::string out;
    out.resize(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        out[i] = (c >= 'A' && c <= 'Z') ? static_cast<char>(c + 32) : static_cast<char>(c);
    }
    return out;
}

inline std::string path_to_uri(const std::string& abs_path) {
    if (abs_path.rfind("file://", 0) == 0) return abs_path;
    return "file://" + abs_path;
}

inline std::string uri_to_path(std::string_view uri) {
    std::string_view body = uri;
    if (body.rfind("file://", 0) == 0) body.remove_prefix(7);
    std::string out;
    out.reserve(body.size());
    for (size_t i = 0; i < body.size(); ++i) {
        if (body[i] == '%' && i + 2 < body.size()) {
            auto hex = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
                if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
                return -1;
            };
            int hi = hex(body[i + 1]);
            int lo = hex(body[i + 2]);
            if (hi >= 0 && lo >= 0) {
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 2;
                continue;
            }
        }
        out.push_back(body[i]);
    }
    return out;
}

inline bool is_java_path(std::string_view p) {
    return p.size() >= 5 && p.substr(p.size() - 5) == ".java";
}

inline bool is_kotlin_or_java_path(std::string_view p) {
    if (p.size() >= 3 && p.substr(p.size() - 3) == ".kt") return true;
    if (p.size() >= 4 && p.substr(p.size() - 4) == ".kts") return true;
    if (p.size() >= 5 && p.substr(p.size() - 5) == ".java") return true;
    return false;
}

struct FlatSymbol {
    std::string name;
    std::string lower_name;
    std::string detail;
    std::string container;
    std::string package_name;
    std::string fq_name;
    uint32_t file_id = 0;
    parser::SymbolKind kind = parser::SymbolKind::Class;
    parser::Range range;
    parser::Range selection_range;
};

struct IndexedFile {
    std::string path;
    std::string uri;
    std::string package_name;
    int64_t mtime_ns = 0;
    uint64_t size = 0;
    bool is_java = false;
    std::vector<FlatSymbol> symbols;
};

struct OpenDocument {
    std::string uri;
    std::string path;
    std::string language_id;
    int64_t version = 0;
    std::string text;
    parser::ParsedFile parsed;
};

inline json::Value range_to_json(const parser::Range& r) {
    json::Value start = json::Value::object();
    start.set("line", static_cast<int64_t>(r.start.line));
    start.set("character", static_cast<int64_t>(r.start.col));
    json::Value end = json::Value::object();
    end.set("line", static_cast<int64_t>(r.end.line));
    end.set("character", static_cast<int64_t>(r.end.col));
    json::Value obj = json::Value::object();
    obj.set("start", std::move(start));
    obj.set("end", std::move(end));
    return obj;
}

inline json::Value doc_symbol_to_json(const parser::ParsedSymbol& s) {
    json::Value obj = json::Value::object();
    obj.set("name", s.name);
    if (!s.detail.empty()) obj.set("detail", s.detail);
    obj.set("kind", static_cast<int64_t>(s.kind));
    obj.set("range", range_to_json(s.range));
    obj.set("selectionRange", range_to_json(s.selection_range));
    if (!s.children.empty()) {
        json::Array kids;
        kids.reserve(s.children.size());
        for (const auto& c : s.children) kids.push_back(doc_symbol_to_json(c));
        obj.set("children", std::move(kids));
    }
    return obj;
}

inline int completion_kind_for(parser::SymbolKind k) {
    switch (k) {
        case parser::SymbolKind::Class: return 7;
        case parser::SymbolKind::Interface: return 8;
        case parser::SymbolKind::Enum: return 13;
        case parser::SymbolKind::Module: return 9;
        case parser::SymbolKind::Function: return 3;
        case parser::SymbolKind::Method: return 2;
        case parser::SymbolKind::Constructor: return 4;
        case parser::SymbolKind::Property: return 10;
        case parser::SymbolKind::Field: return 5;
        case parser::SymbolKind::Constant: return 21;
        case parser::SymbolKind::EnumMember: return 20;
        case parser::SymbolKind::Struct: return 22;
        default: return 6;
    }
}

inline bool read_file_fast(const std::string& path, std::string& out) {
    int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;
    struct stat st {};
    if (::fstat(fd, &st) != 0 || st.st_size < 0 || st.st_size > 16 * 1024 * 1024) {
        ::close(fd);
        return false;
    }
    size_t sz = static_cast<size_t>(st.st_size);
    out.resize(sz);
    size_t got = 0;
    while (got < sz) {
        ssize_t n = ::read(fd, out.data() + got, sz - got);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            ::close(fd);
            return false;
        }
        got += static_cast<size_t>(n);
    }
    ::close(fd);
    return true;
}

inline bool stat_file_meta(const std::string& path, int64_t& mtime_ns, uint64_t& size) {
    struct stat st {};
    if (::stat(path.c_str(), &st) != 0) return false;
#ifdef __APPLE__
    mtime_ns = static_cast<int64_t>(st.st_mtimespec.tv_sec) * 1'000'000'000LL + st.st_mtimespec.tv_nsec;
#else
    mtime_ns = static_cast<int64_t>(st.st_mtim.tv_sec) * 1'000'000'000LL + st.st_mtim.tv_nsec;
#endif
    size = static_cast<uint64_t>(st.st_size);
    return true;
}

inline void flatten_symbols(const std::vector<parser::ParsedSymbol>& syms,
                            const std::string& package_name,
                            uint32_t file_id,
                            std::vector<FlatSymbol>& out) {
    for (const auto& s : syms) {
        FlatSymbol fsym;
        fsym.name = s.name;
        fsym.lower_name = to_lower_ascii(s.name);
        fsym.detail = s.detail;
        fsym.container = s.container;
        fsym.package_name = package_name;
        if (!package_name.empty()) {
            fsym.fq_name = package_name + "." + (s.container.empty() ? s.name : (s.container + "." + s.name));
        } else {
            fsym.fq_name = s.container.empty() ? s.name : (s.container + "." + s.name);
        }
        fsym.file_id = file_id;
        fsym.kind = s.kind;
        fsym.range = s.range;
        fsym.selection_range = s.selection_range;
        out.push_back(std::move(fsym));
        if (!s.children.empty()) {
            flatten_symbols(s.children, package_name, file_id, out);
        }
    }
}

class SymbolIndex {
public:
    struct IndexStats {
        size_t files_total = 0;
        size_t files_reparsed = 0;
        size_t symbols_total = 0;
        bool loaded_from_cache = false;
    };

    void set_cache_path(fs::path cache_file) {
        std::unique_lock lock(mu_);
        cache_file_ = std::move(cache_file);
    }

    IndexStats build_workspace(const fs::path& root) {
        IndexStats stats;
        std::unordered_map<std::string, IndexedFile> cached_by_path;
        fs::path cache_path;
        {
            std::shared_lock lock(mu_);
            cache_path = cache_file_;
        }
        if (!cache_path.empty()) {
            stats.loaded_from_cache = load_mmap_cache(cache_path, cached_by_path);
        }

        std::vector<std::string> paths;
        collect_source_files(root, paths);

        struct WorkItem {
            std::string path;
            int64_t mtime_ns = 0;
            uint64_t size = 0;
            bool reused = false;
            IndexedFile result;
        };

        std::vector<WorkItem> items;
        items.reserve(paths.size());
        std::vector<size_t> to_parse;

        for (auto& p : paths) {
            int64_t mtime_ns = 0;
            uint64_t size = 0;
            if (!stat_file_meta(p, mtime_ns, size)) continue;
            WorkItem item;
            item.path = std::move(p);
            item.mtime_ns = mtime_ns;
            item.size = size;
            auto it = cached_by_path.find(item.path);
            if (it != cached_by_path.end() && it->second.mtime_ns == mtime_ns && it->second.size == size) {
                item.reused = true;
                item.result = std::move(it->second);
            } else {
                to_parse.push_back(items.size());
            }
            items.push_back(std::move(item));
        }

        stats.files_total = items.size();
        stats.files_reparsed = to_parse.size();

        if (!to_parse.empty()) {
            unsigned hw = std::thread::hardware_concurrency();
            size_t num_threads = std::min<size_t>(std::max<unsigned>(1, hw), std::min<size_t>(16, to_parse.size()));
            std::atomic<size_t> next_idx{0};
            std::vector<std::thread> workers;
            workers.reserve(num_threads);
            for (size_t t = 0; t < num_threads; ++t) {
                workers.emplace_back([&]() {
                    std::string buf;
                    for (;;) {
                        size_t slot = next_idx.fetch_add(1, std::memory_order_relaxed);
                        if (slot >= to_parse.size()) break;
                        auto& item = items[to_parse[slot]];
                        if (!read_file_fast(item.path, buf)) continue;
                        bool java = is_java_path(item.path);
                        auto parsed = parser::parse_source(buf, java);
                        IndexedFile idx_file;
                        idx_file.path = item.path;
                        idx_file.uri = path_to_uri(item.path);
                        idx_file.package_name = std::move(parsed.package_name);
                        idx_file.mtime_ns = item.mtime_ns;
                        idx_file.size = item.size;
                        idx_file.is_java = java;
                        flatten_symbols(parsed.symbols, idx_file.package_name, 0, idx_file.symbols);
                        item.result = std::move(idx_file);
                    }
                });
            }
            for (auto& th : workers) th.join();
        }

        std::vector<IndexedFile> new_files;
        new_files.reserve(items.size());
        std::unordered_map<std::string, uint32_t> new_file_map;
        new_file_map.reserve(items.size() * 2);
        std::vector<FlatSymbol> all_syms;

        for (auto& item : items) {
            if (item.result.path.empty()) continue;
            uint32_t fid = static_cast<uint32_t>(new_files.size());
            for (auto& s : item.result.symbols) {
                s.file_id = fid;
                all_syms.push_back(s);
            }
            new_file_map.emplace(item.result.path, fid);
            new_files.push_back(std::move(item.result));
        }

        std::sort(all_syms.begin(), all_syms.end(), [](const FlatSymbol& a, const FlatSymbol& b) {
            if (a.lower_name != b.lower_name) return a.lower_name < b.lower_name;
            if (a.name != b.name) return a.name < b.name;
            return a.file_id < b.file_id;
        });

        stats.symbols_total = all_syms.size();

        bool changed = (stats.files_reparsed > 0 || !stats.loaded_from_cache || cached_by_path.size() != new_files.size());
        if (changed && !cache_path.empty()) {
            save_mmap_cache(cache_path, new_files);
        }

        {
            std::unique_lock lock(mu_);
            files_ = std::move(new_files);
            file_id_by_path_ = std::move(new_file_map);
            sorted_symbols_ = std::move(all_syms);
            indexed_ = true;
        }
        return stats;
    }

    void on_did_open(std::string uri, std::string language_id, int64_t version, std::string text) {
        std::string path = uri_to_path(uri);
        bool java = (language_id == "java") || is_java_path(path);
        auto parsed = parser::parse_source(text, java);
        std::unique_lock lock(mu_);
        OpenDocument doc;
        doc.uri = uri;
        doc.path = path;
        doc.language_id = std::move(language_id);
        doc.version = version;
        doc.text = std::move(text);
        doc.parsed = std::move(parsed);
        open_docs_[path] = std::move(doc);
    }

    void on_did_change(const std::string& uri, int64_t version, const json::Array& changes) {
        std::string path = uri_to_path(uri);
        std::unique_lock lock(mu_);
        auto it = open_docs_.find(path);
        if (it == open_docs_.end()) return;
        auto& doc = it->second;
        doc.version = version;
        for (const auto& ch : changes) {
            const auto* text_v = ch.get("text");
            if (!text_v || !text_v->is_string()) continue;
            const auto* range_v = ch.get("range");
            if (!range_v || range_v->is_null()) {
                doc.text = text_v->as_string();
            } else {
                const auto* s_v = range_v->get("start");
                const auto* e_v = range_v->get("end");
                if (!s_v || !e_v) continue;
                uint32_t sl = static_cast<uint32_t>(s_v->get("line") ? s_v->get("line")->as_int() : 0);
                uint32_t sc = static_cast<uint32_t>(s_v->get("character") ? s_v->get("character")->as_int() : 0);
                uint32_t el = static_cast<uint32_t>(e_v->get("line") ? e_v->get("line")->as_int() : 0);
                uint32_t ec = static_cast<uint32_t>(e_v->get("character") ? e_v->get("character")->as_int() : 0);
                parser::LineIndex lidx(doc.text);
                size_t start_off = lidx.pos_to_offset(sl, sc);
                size_t end_off = lidx.pos_to_offset(el, ec);
                if (end_off >= start_off && end_off <= doc.text.size()) {
                    doc.text.replace(start_off, end_off - start_off, text_v->as_string());
                }
            }
        }
        bool java = (doc.language_id == "java") || is_java_path(doc.path);
        doc.parsed = parser::parse_source(doc.text, java);
    }

    void on_did_close(const std::string& uri) {
        std::string path = uri_to_path(uri);
        std::unique_lock lock(mu_);
        open_docs_.erase(path);
    }

    void on_file_saved_or_changed(const std::string& uri) {
        std::string path = uri_to_path(uri);
        if (!is_kotlin_or_java_path(path)) return;
        std::string content;
        int64_t mtime_ns = 0;
        uint64_t size = 0;
        bool exists = stat_file_meta(path, mtime_ns, size) && read_file_fast(path, content);

        IndexedFile updated;
        if (exists) {
            bool java = is_java_path(path);
            auto parsed = parser::parse_source(content, java);
            updated.path = path;
            updated.uri = path_to_uri(path);
            updated.package_name = std::move(parsed.package_name);
            updated.mtime_ns = mtime_ns;
            updated.size = size;
            updated.is_java = java;
            flatten_symbols(parsed.symbols, updated.package_name, 0, updated.symbols);
        }

        std::unique_lock lock(mu_);
        auto it = file_id_by_path_.find(path);
        uint32_t fid = 0;
        if (it != file_id_by_path_.end()) {
            fid = it->second;
            sorted_symbols_.erase(
                std::remove_if(sorted_symbols_.begin(), sorted_symbols_.end(),
                               [fid](const FlatSymbol& s) { return s.file_id == fid; }),
                sorted_symbols_.end());
            if (exists) {
                for (auto& s : updated.symbols) s.file_id = fid;
                files_[fid] = std::move(updated);
            } else {
                files_[fid].symbols.clear();
            }
        } else if (exists) {
            fid = static_cast<uint32_t>(files_.size());
            for (auto& s : updated.symbols) s.file_id = fid;
            file_id_by_path_.emplace(path, fid);
            files_.push_back(std::move(updated));
        } else {
            return;
        }
        if (exists && !files_[fid].symbols.empty()) {
            for (const auto& s : files_[fid].symbols) {
                auto pos = std::lower_bound(sorted_symbols_.begin(), sorted_symbols_.end(), s,
                                            [](const FlatSymbol& a, const FlatSymbol& b) {
                                                if (a.lower_name != b.lower_name) return a.lower_name < b.lower_name;
                                                if (a.name != b.name) return a.name < b.name;
                                                return a.file_id < b.file_id;
                                            });
                sorted_symbols_.insert(pos, s);
            }
        }
    }

    std::vector<OpenDocument> snapshot_open_docs() const {
        std::shared_lock lock(mu_);
        std::vector<OpenDocument> out;
        out.reserve(open_docs_.size());
        for (const auto& [_, doc] : open_docs_) out.push_back(doc);
        return out;
    }

    json::Value document_symbols(const std::string& uri) const {
        std::string path = uri_to_path(uri);
        {
            std::shared_lock lock(mu_);
            auto it = open_docs_.find(path);
            if (it != open_docs_.end()) {
                json::Array arr;
                arr.reserve(it->second.parsed.symbols.size());
                for (const auto& s : it->second.parsed.symbols) {
                    arr.push_back(doc_symbol_to_json(s));
                }
                return json::Value(std::move(arr));
            }
        }
        std::string text;
        if (!read_file_fast(path, text)) return json::Value::array();
        auto parsed = parser::parse_source(text, is_java_path(path));
        json::Array arr;
        arr.reserve(parsed.symbols.size());
        for (const auto& s : parsed.symbols) arr.push_back(doc_symbol_to_json(s));
        return json::Value(std::move(arr));
    }

    json::Value workspace_symbols(std::string_view query, size_t limit = 100) const {
        std::shared_lock lock(mu_);
        std::string lq = to_lower_ascii(query);

        struct Scored {
            int score;
            const FlatSymbol* sym;
        };
        std::vector<Scored> matches;

        if (lq.empty()) {
            matches.reserve(std::min(limit, sorted_symbols_.size()));
            for (const auto& s : sorted_symbols_) {
                if (s.kind == parser::SymbolKind::Class || s.kind == parser::SymbolKind::Interface ||
                    s.kind == parser::SymbolKind::Enum || s.kind == parser::SymbolKind::Module ||
                    s.kind == parser::SymbolKind::Function) {
                    matches.push_back({10, &s});
                    if (matches.size() >= limit) break;
                }
            }
        } else {
            auto lo = std::lower_bound(sorted_symbols_.begin(), sorted_symbols_.end(), lq,
                                       [](const FlatSymbol& s, const std::string& key) {
                                           return s.lower_name < key;
                                       });
            for (auto it = lo; it != sorted_symbols_.end(); ++it) {
                if (it->lower_name.rfind(lq, 0) != 0) break;
                int sc = (it->lower_name == lq) ? 100 : 80;
                if (it->container.empty()) sc += 5;
                matches.push_back({sc, &(*it)});
                if (matches.size() >= limit * 4) break;
            }
            if (matches.size() < limit) {
                for (const auto& s : sorted_symbols_) {
                    if (s.lower_name.rfind(lq, 0) == 0) continue;
                    int sc = fuzzy_score(s.name, s.lower_name, query, lq);
                    if (sc > 0) {
                        matches.push_back({sc, &s});
                        if (matches.size() >= limit * 6) break;
                    }
                }
            }
            std::sort(matches.begin(), matches.end(), [](const Scored& a, const Scored& b) {
                if (a.score != b.score) return a.score > b.score;
                if (a.sym->name.size() != b.sym->name.size()) return a.sym->name.size() < b.sym->name.size();
                return a.sym->name < b.sym->name;
            });
            if (matches.size() > limit) matches.resize(limit);
        }

        json::Array arr;
        arr.reserve(matches.size());
        for (const auto& m : matches) {
            const auto& s = *m.sym;
            if (s.file_id >= files_.size()) continue;
            json::Value loc = json::Value::object();
            loc.set("uri", files_[s.file_id].uri);
            loc.set("range", range_to_json(s.selection_range));
            json::Value item = json::Value::object();
            item.set("name", s.name);
            item.set("kind", static_cast<int64_t>(s.kind));
            item.set("location", std::move(loc));
            if (!s.container.empty()) item.set("containerName", s.container);
            else if (!s.package_name.empty()) item.set("containerName", s.package_name);
            arr.push_back(std::move(item));
        }
        return json::Value(std::move(arr));
    }

    json::Value fast_definition(const std::string& uri, uint32_t line, uint32_t col) const {
        std::string path = uri_to_path(uri);
        std::shared_lock lock(mu_);

        std::string fallback_text;
        const std::string* text_ptr = nullptr;
        const parser::ParsedFile* parsed_ptr = nullptr;
        parser::ParsedFile fallback_parsed;

        auto oit = open_docs_.find(path);
        if (oit != open_docs_.end()) {
            text_ptr = &oit->second.text;
            parsed_ptr = &oit->second.parsed;
        } else {
            if (!read_file_fast(path, fallback_text)) return json::Value::array();
            fallback_parsed = parser::parse_source(fallback_text, is_java_path(path));
            text_ptr = &fallback_text;
            parsed_ptr = &fallback_parsed;
        }

        auto ctx = parser::extract_cursor_context(*text_ptr, line, col);
        if (ctx.identifier.empty()) return json::Value::array();

        std::vector<json::Value> locations;
        auto push_loc = [&](const std::string& target_uri, const parser::Range& r) {
            json::Value loc = json::Value::object();
            loc.set("uri", target_uri);
            loc.set("range", range_to_json(r));
            locations.push_back(std::move(loc));
        };

        std::string target_name = ctx.identifier;
        std::string imported_fq;
        std::unordered_set<std::string> wildcard_pkgs;
        for (const auto& imp : parsed_ptr->imports) {
            if (imp.wildcard) {
                wildcard_pkgs.insert(imp.fq_name);
            } else if (!imp.alias.empty() && imp.alias == ctx.identifier) {
                imported_fq = imp.fq_name;
                size_t dot = imp.fq_name.rfind('.');
                target_name = (dot == std::string::npos) ? imp.fq_name : imp.fq_name.substr(dot + 1);
                break;
            } else {
                size_t dot = imp.fq_name.rfind('.');
                std::string_view tail = (dot == std::string::npos) ? std::string_view(imp.fq_name) : std::string_view(imp.fq_name).substr(dot + 1);
                if (tail == ctx.identifier) {
                    imported_fq = imp.fq_name;
                    break;
                }
            }
        }

        if (!ctx.after_dot) {
            std::vector<FlatSymbol> local_flat;
            flatten_symbols(parsed_ptr->symbols, parsed_ptr->package_name, 0, local_flat);
            for (const auto& s : local_flat) {
                if (s.name == target_name) {
                    push_loc(uri, s.selection_range);
                }
            }
            if (!locations.empty()) return json::Value(std::move(locations));
        }

        std::string ltarget = to_lower_ascii(target_name);
        auto lo = std::lower_bound(sorted_symbols_.begin(), sorted_symbols_.end(), ltarget,
                                   [](const FlatSymbol& s, const std::string& key) {
                                       return s.lower_name < key;
                                   });

        struct Candidate {
            int rank;
            const FlatSymbol* sym;
        };
        std::vector<Candidate> cands;

        for (auto it = lo; it != sorted_symbols_.end() && it->lower_name == ltarget; ++it) {
            if (it->name != target_name) continue;
            int rank = 10;
            if (!imported_fq.empty() && it->fq_name == imported_fq) {
                rank = 100;
            } else if (ctx.after_dot && !ctx.qualifier.empty()) {
                if (it->container == ctx.qualifier ||
                    (it->container.size() > ctx.qualifier.size() &&
                     it->container.ends_with("." + ctx.qualifier))) {
                    rank = 90;
                } else {
                    rank = 20;
                }
            } else if (!parsed_ptr->package_name.empty() && it->package_name == parsed_ptr->package_name) {
                rank = 80;
            } else if (wildcard_pkgs.count(it->package_name)) {
                rank = 70;
            } else if (it->container.empty()) {
                rank = 50;
            }
            cands.push_back({rank, &(*it)});
        }

        std::sort(cands.begin(), cands.end(), [](const Candidate& a, const Candidate& b) {
            return a.rank > b.rank;
        });

        int top_rank = cands.empty() ? 0 : cands[0].rank;
        for (const auto& c : cands) {
            if (c.rank < top_rank && locations.size() >= 1) break;
            if (c.sym->file_id >= files_.size()) continue;
            push_loc(files_[c.sym->file_id].uri, c.sym->selection_range);
            if (locations.size() >= 10) break;
        }
        return json::Value(std::move(locations));
    }

    json::Value fast_completion(const std::string& uri, uint32_t line, uint32_t col, size_t limit = 60) const {
        std::string path = uri_to_path(uri);
        std::shared_lock lock(mu_);

        std::string fallback_text;
        const std::string* text_ptr = nullptr;
        const parser::ParsedFile* parsed_ptr = nullptr;
        parser::ParsedFile fallback_parsed;

        auto oit = open_docs_.find(path);
        if (oit != open_docs_.end()) {
            text_ptr = &oit->second.text;
            parsed_ptr = &oit->second.parsed;
        } else {
            if (!read_file_fast(path, fallback_text)) return make_completion_list({});
            fallback_parsed = parser::parse_source(fallback_text, is_java_path(path));
            text_ptr = &fallback_text;
            parsed_ptr = &fallback_parsed;
        }

        auto ctx = parser::extract_cursor_context(*text_ptr, line, col);
        std::string lprefix = to_lower_ascii(ctx.prefix);

        std::unordered_set<std::string> imported_fqs;
        std::unordered_set<std::string> wildcard_pkgs;
        for (const auto& imp : parsed_ptr->imports) {
            if (imp.wildcard) wildcard_pkgs.insert(imp.fq_name);
            else imported_fqs.insert(imp.fq_name);
        }

        json::Array items;
        std::unordered_set<std::string> seen;

        auto add_item = [&](const std::string& label, const std::string& detail,
                            const std::string& pkg, const std::string& fq,
                            parser::SymbolKind kind, const std::string& sort_prefix,
                            bool needs_import) {
            std::string dedup = label + "|" + fq;
            if (!seen.insert(dedup).second) return;
            json::Value item = json::Value::object();
            item.set("label", label);
            item.set("kind", static_cast<int64_t>(completion_kind_for(kind)));
            if (!detail.empty()) item.set("detail", detail);
            else if (!pkg.empty()) item.set("detail", pkg);
            if (!pkg.empty()) {
                json::Value ld = json::Value::object();
                if (!detail.empty()) ld.set("detail", detail);
                ld.set("description", pkg);
                item.set("labelDetails", std::move(ld));
            }
            item.set("sortText", sort_prefix + label);
            if (needs_import && !fq.empty()) {
                json::Value edit = json::Value::object();
                parser::Range ins{{parsed_ptr->import_insert_line, 0}, {parsed_ptr->import_insert_line, 0}};
                edit.set("range", range_to_json(ins));
                edit.set("newText", "import " + fq + "\n");
                json::Array edits;
                edits.push_back(std::move(edit));
                item.set("additionalTextEdits", std::move(edits));
            }
            items.push_back(std::move(item));
        };

        if (ctx.after_dot && !ctx.qualifier.empty()) {
            std::string companion_q = ctx.qualifier + ".Companion";
            for (const auto& s : sorted_symbols_) {
                bool match = s.container == ctx.qualifier ||
                    s.container == companion_q ||
                    (s.container.size() > ctx.qualifier.size() && s.container.ends_with("." + ctx.qualifier)) ||
                    (s.container.size() > companion_q.size() && s.container.ends_with("." + companion_q));
                if (match) {
                    if (!lprefix.empty() && s.lower_name.rfind(lprefix, 0) != 0) continue;
                    add_item(s.name, s.detail, s.container, s.fq_name, s.kind, "0_", false);
                    if (items.size() >= limit) break;
                }
            }
            return make_completion_list(std::move(items));
        }

        std::vector<FlatSymbol> local_flat;
        flatten_symbols(parsed_ptr->symbols, parsed_ptr->package_name, 0, local_flat);
        for (const auto& s : local_flat) {
            if (!lprefix.empty() && s.lower_name.rfind(lprefix, 0) != 0) continue;
            add_item(s.name, s.detail, s.container.empty() ? s.package_name : s.container, s.fq_name, s.kind, "0_", false);
            if (items.size() >= limit) return make_completion_list(std::move(items));
        }

        if (!lprefix.empty()) {
            auto lo = std::lower_bound(sorted_symbols_.begin(), sorted_symbols_.end(), lprefix,
                                       [](const FlatSymbol& s, const std::string& key) {
                                           return s.lower_name < key;
                                       });
            for (auto it = lo; it != sorted_symbols_.end() && items.size() < limit; ++it) {
                if (it->lower_name.rfind(lprefix, 0) != 0) break;
                if (!it->container.empty()) continue;
                bool same_pkg = !parsed_ptr->package_name.empty() && it->package_name == parsed_ptr->package_name;
                bool already_imported = same_pkg || imported_fqs.count(it->fq_name) || wildcard_pkgs.count(it->package_name);
                bool need_imp = !already_imported && !it->package_name.empty();
                add_item(it->name, it->detail, it->package_name, it->fq_name, it->kind,
                         same_pkg ? "1_" : (already_imported ? "2_" : "3_"), need_imp);
            }
        }
        return make_completion_list(std::move(items));
    }

private:
    static constexpr uint32_t kCacheMagic = 0x4B444958;
    static constexpr uint32_t kCacheVersion = 1;

    mutable std::shared_mutex mu_;
    fs::path cache_file_;
    std::vector<IndexedFile> files_;
    std::unordered_map<std::string, uint32_t> file_id_by_path_;
    std::vector<FlatSymbol> sorted_symbols_;
    std::unordered_map<std::string, OpenDocument> open_docs_;
    bool indexed_ = false;

    static json::Value make_completion_list(json::Array items) {
        json::Value list = json::Value::object();
        list.set("isIncomplete", true);
        list.set("items", std::move(items));
        return list;
    }

    static int fuzzy_score(std::string_view name, std::string_view lower_name,
                           std::string_view query, std::string_view lq) {
        size_t qi = 0;
        int score = 0;
        bool prev_match = false;
        for (size_t ni = 0; ni < lower_name.size() && qi < lq.size(); ++ni) {
            if (lower_name[ni] == lq[qi]) {
                score += 10;
                if (ni == 0 || std::isupper(static_cast<unsigned char>(name[ni])) || name[ni - 1] == '_') {
                    score += 8;
                }
                if (prev_match) score += 5;
                if (query[qi] == name[ni]) score += 2;
                prev_match = true;
                ++qi;
            } else {
                prev_match = false;
            }
        }
        return (qi == lq.size()) ? score : 0;
    }

    static bool should_skip_dir(std::string_view name) {
        return name == ".git" || name == ".gradle" || name == ".idea" ||
               name == "node_modules" || name == "target" || name == "dist" ||
               name == "server" || name == ".vscode" || name == "build" ||
               name == "out" || name == ".cxx";
    }

    static void collect_source_files(const fs::path& root, std::vector<std::string>& out) {
        std::error_code ec;
        if (!fs::is_directory(root, ec)) return;
        fs::recursive_directory_iterator it(root, fs::directory_options::skip_permission_denied, ec);
        fs::recursive_directory_iterator end;
        while (!ec && it != end) {
            std::string fname = it->path().filename().string();
            if (it->is_directory(ec)) {
                if (should_skip_dir(fname)) {
                    it.disable_recursion_pending();
                }
            } else if (it->is_regular_file(ec)) {
                std::string full = it->path().string();
                if (is_kotlin_or_java_path(full)) {
                    out.push_back(std::move(full));
                }
            }
            it.increment(ec);
        }
    }

    template <typename T>
    static void write_pod(std::string& buf, T v) {
        buf.append(reinterpret_cast<const char*>(&v), sizeof(T));
    }

    static void write_str(std::string& buf, std::string_view s) {
        uint32_t len = static_cast<uint32_t>(s.size());
        write_pod(buf, len);
        buf.append(s.data(), s.size());
    }

    static bool save_mmap_cache(const fs::path& file, const std::vector<IndexedFile>& files) {
        std::error_code ec;
        fs::create_directories(file.parent_path(), ec);
        std::string buf;
        buf.reserve(files.size() * 256 + 64);
        write_pod(buf, kCacheMagic);
        write_pod(buf, kCacheVersion);
        write_pod(buf, static_cast<uint32_t>(files.size()));
        for (const auto& f : files) {
            write_str(buf, f.path);
            write_str(buf, f.package_name);
            write_pod(buf, f.mtime_ns);
            write_pod(buf, f.size);
            write_pod(buf, static_cast<uint8_t>(f.is_java ? 1 : 0));
            write_pod(buf, static_cast<uint32_t>(f.symbols.size()));
            for (const auto& s : f.symbols) {
                write_str(buf, s.name);
                write_str(buf, s.detail);
                write_str(buf, s.container);
                write_pod(buf, static_cast<uint32_t>(s.kind));
                write_pod(buf, s.range.start.line);
                write_pod(buf, s.range.start.col);
                write_pod(buf, s.range.end.line);
                write_pod(buf, s.range.end.col);
                write_pod(buf, s.selection_range.start.line);
                write_pod(buf, s.selection_range.start.col);
                write_pod(buf, s.selection_range.end.line);
                write_pod(buf, s.selection_range.end.col);
            }
        }
        fs::path tmp = file;
        tmp += ".tmp." + std::to_string(::getpid());
        int fd = ::open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (fd < 0) return false;
        size_t sent = 0;
        bool ok = true;
        while (sent < buf.size()) {
            ssize_t n = ::write(fd, buf.data() + sent, buf.size() - sent);
            if (n > 0) sent += static_cast<size_t>(n);
            else if (n < 0 && errno == EINTR) continue;
            else {
                ok = false;
                break;
            }
        }
        ::close(fd);
        if (!ok) {
            ::unlink(tmp.c_str());
            return false;
        }
        return ::rename(tmp.c_str(), file.c_str()) == 0;
    }

    static bool load_mmap_cache(const fs::path& file, std::unordered_map<std::string, IndexedFile>& out) {
        int fd = ::open(file.c_str(), O_RDONLY);
        if (fd < 0) return false;
        struct stat st {};
        if (::fstat(fd, &st) != 0 || st.st_size < 12) {
            ::close(fd);
            return false;
        }
        size_t sz = static_cast<size_t>(st.st_size);
        void* mapped = ::mmap(nullptr, sz, PROT_READ, MAP_PRIVATE, fd, 0);
        ::close(fd);
        if (mapped == MAP_FAILED) return false;

        const char* base = static_cast<const char*>(mapped);
        size_t pos = 0;
        auto read_pod = [&](auto& v) -> bool {
            if (pos + sizeof(v) > sz) return false;
            std::memcpy(&v, base + pos, sizeof(v));
            pos += sizeof(v);
            return true;
        };
        auto read_str = [&](std::string& s) -> bool {
            uint32_t len = 0;
            if (!read_pod(len) || pos + len > sz) return false;
            s.assign(base + pos, len);
            pos += len;
            return true;
        };

        bool ok = true;
        uint32_t magic = 0, version = 0, file_count = 0;
        if (!read_pod(magic) || !read_pod(version) || !read_pod(file_count) ||
            magic != kCacheMagic || version != kCacheVersion) {
            ok = false;
        }

        if (ok) {
            out.reserve(file_count * 2);
            for (uint32_t i = 0; i < file_count && ok; ++i) {
                IndexedFile f;
                uint8_t java_flag = 0;
                uint32_t sym_count = 0;
                if (!read_str(f.path) || !read_str(f.package_name) ||
                    !read_pod(f.mtime_ns) || !read_pod(f.size) ||
                    !read_pod(java_flag) || !read_pod(sym_count)) {
                    ok = false;
                    break;
                }
                f.is_java = (java_flag != 0);
                f.uri = path_to_uri(f.path);
                f.symbols.reserve(sym_count);
                for (uint32_t j = 0; j < sym_count && ok; ++j) {
                    FlatSymbol s;
                    uint32_t kind = 0;
                    if (!read_str(s.name) || !read_str(s.detail) || !read_str(s.container) ||
                        !read_pod(kind) ||
                        !read_pod(s.range.start.line) || !read_pod(s.range.start.col) ||
                        !read_pod(s.range.end.line) || !read_pod(s.range.end.col) ||
                        !read_pod(s.selection_range.start.line) || !read_pod(s.selection_range.start.col) ||
                        !read_pod(s.selection_range.end.line) || !read_pod(s.selection_range.end.col)) {
                        ok = false;
                        break;
                    }
                    s.kind = static_cast<parser::SymbolKind>(kind);
                    s.lower_name = to_lower_ascii(s.name);
                    s.package_name = f.package_name;
                    if (!f.package_name.empty()) {
                        s.fq_name = f.package_name + "." + (s.container.empty() ? s.name : (s.container + "." + s.name));
                    } else {
                        s.fq_name = s.container.empty() ? s.name : (s.container + "." + s.name);
                    }
                    f.symbols.push_back(std::move(s));
                }
                if (ok) out.emplace(f.path, std::move(f));
            }
        }

        ::munmap(mapped, sz);
        if (!ok) out.clear();
        return ok;
    }
};

}
