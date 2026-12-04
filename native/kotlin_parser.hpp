#pragma once

#include <algorithm>
#include <cctype>
#include <cstdint>
#include <optional>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

namespace koda::parser {

enum class SymbolKind : int {
    File = 1,
    Module = 2,
    Package = 4,
    Class = 5,
    Method = 6,
    Property = 7,
    Field = 8,
    Constructor = 9,
    Enum = 10,
    Interface = 11,
    Function = 12,
    Variable = 13,
    Constant = 14,
    EnumMember = 22,
    Struct = 23,
};

struct Position {
    uint32_t line = 0;
    uint32_t col = 0;
};

struct Range {
    Position start;
    Position end;
};

struct ParsedSymbol {
    std::string name;
    std::string detail;
    std::string container;
    SymbolKind kind = SymbolKind::Class;
    Range range;
    Range selection_range;
    std::vector<ParsedSymbol> children;
};

struct ParsedImport {
    std::string fq_name;
    std::string alias;
    bool wildcard = false;
};

struct ParsedFile {
    std::string package_name;
    std::vector<ParsedImport> imports;
    std::vector<ParsedSymbol> symbols;
    uint32_t import_insert_line = 0;
};

struct CursorContext {
    std::string identifier;
    std::string prefix;
    std::string qualifier;
    bool after_dot = false;
    uint32_t ident_start_col = 0;
    uint32_t ident_end_col = 0;
};

inline bool is_ident_start(unsigned char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$' || c >= 0x80;
}

inline bool is_ident_part(unsigned char c) {
    return is_ident_start(c) || (c >= '0' && c <= '9');
}

class LineIndex {
public:
    explicit LineIndex(std::string_view text) : text_(text) {
        line_starts_.push_back(0);
        for (size_t i = 0; i < text.size(); ++i) {
            if (text[i] == '\n') line_starts_.push_back(i + 1);
        }
    }

    Position offset_to_pos(size_t offset) const {
        if (offset > text_.size()) offset = text_.size();
        auto it = std::upper_bound(line_starts_.begin(), line_starts_.end(), offset);
        size_t line = static_cast<size_t>((it - line_starts_.begin()) - 1);
        size_t start = line_starts_[line];
        uint32_t utf16_col = 0;
        for (size_t i = start; i < offset;) {
            unsigned char c = static_cast<unsigned char>(text_[i]);
            if (c < 0x80) {
                ++utf16_col;
                ++i;
            } else if ((c & 0xE0) == 0xC0) {
                ++utf16_col;
                i += 2;
            } else if ((c & 0xF0) == 0xE0) {
                ++utf16_col;
                i += 3;
            } else {
                utf16_col += 2;
                i += 4;
            }
        }
        return Position{static_cast<uint32_t>(line), utf16_col};
    }

    size_t pos_to_offset(uint32_t line, uint32_t utf16_col) const {
        if (line >= line_starts_.size()) return text_.size();
        size_t i = line_starts_[line];
        size_t line_end = (line + 1 < line_starts_.size()) ? line_starts_[line + 1] : text_.size();
        if (line_end > i && text_[line_end - 1] == '\n') --line_end;
        if (line_end > i && text_[line_end - 1] == '\r') --line_end;
        uint32_t col = 0;
        while (i < line_end && col < utf16_col) {
            unsigned char c = static_cast<unsigned char>(text_[i]);
            if (c < 0x80) {
                ++col;
                ++i;
            } else if ((c & 0xE0) == 0xC0) {
                ++col;
                i += 2;
            } else if ((c & 0xF0) == 0xE0) {
                ++col;
                i += 3;
            } else {
                col += 2;
                i += 4;
            }
        }
        return i;
    }

    uint32_t line_count() const { return static_cast<uint32_t>(line_starts_.size()); }

private:
    std::string_view text_;
    std::vector<size_t> line_starts_;
};

inline CursorContext extract_cursor_context(std::string_view text, uint32_t line, uint32_t col) {
    LineIndex idx(text);
    size_t off = idx.pos_to_offset(line, col);
    CursorContext ctx;

    size_t start = off;
    while (start > 0 && is_ident_part(static_cast<unsigned char>(text[start - 1]))) {
        --start;
    }
    size_t end = off;
    while (end < text.size() && is_ident_part(static_cast<unsigned char>(text[end]))) {
        ++end;
    }

    ctx.prefix = std::string(text.substr(start, off - start));
    ctx.identifier = std::string(text.substr(start, end - start));
    ctx.ident_start_col = idx.offset_to_pos(start).col;
    ctx.ident_end_col = idx.offset_to_pos(end).col;

    size_t probe = start;
    while (probe > 0 && (text[probe - 1] == ' ' || text[probe - 1] == '\t')) --probe;
    if (probe > 0 && text[probe - 1] == '.') {
        ctx.after_dot = true;
        size_t qend = probe - 1;
        if (qend > 0 && text[qend - 1] == '?') --qend;
        while (qend > 0 && (text[qend - 1] == ' ' || text[qend - 1] == '\t')) --qend;
        size_t qstart = qend;
        while (qstart > 0 && is_ident_part(static_cast<unsigned char>(text[qstart - 1]))) --qstart;
        if (qend > qstart) {
            ctx.qualifier = std::string(text.substr(qstart, qend - qstart));
        }
    }
    return ctx;
}

class SourceScanner {
public:
    SourceScanner(std::string_view text, bool is_java)
        : s_(text), n_(text.size()), is_java_(is_java), lines_(text) {}

    ParsedFile parse() {
        ParsedFile out;
        if (is_java_) {
            parse_java_scope(out, out.symbols, "", false);
        } else {
            parse_kotlin_scope(out, out.symbols, "", false, false);
        }
        return out;
    }

private:
    std::string_view s_;
    size_t n_;
    bool is_java_;
    LineIndex lines_;
    size_t i_ = 0;

    void skip_ws_and_comments() {
        while (i_ < n_) {
            char c = s_[i_];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                ++i_;
            } else if (c == '/' && i_ + 1 < n_ && s_[i_ + 1] == '/') {
                i_ += 2;
                while (i_ < n_ && s_[i_] != '\n') ++i_;
            } else if (c == '/' && i_ + 1 < n_ && s_[i_ + 1] == '*') {
                i_ += 2;
                int depth = 1;
                while (i_ < n_ && depth > 0) {
                    if (!is_java_ && s_[i_] == '/' && i_ + 1 < n_ && s_[i_ + 1] == '*') {
                        ++depth;
                        i_ += 2;
                    } else if (s_[i_] == '*' && i_ + 1 < n_ && s_[i_ + 1] == '/') {
                        --depth;
                        i_ += 2;
                    } else {
                        ++i_;
                    }
                }
            } else {
                break;
            }
        }
    }

    void skip_string() {
        if (!is_java_ && i_ + 2 < n_ && s_[i_] == '"' && s_[i_ + 1] == '"' && s_[i_ + 2] == '"') {
            i_ += 3;
            while (i_ < n_) {
                if (i_ + 2 < n_ && s_[i_] == '"' && s_[i_ + 1] == '"' && s_[i_ + 2] == '"') {
                    i_ += 3;
                    while (i_ < n_ && s_[i_] == '"') ++i_;
                    return;
                }
                ++i_;
            }
            return;
        }
        char q = s_[i_++];
        while (i_ < n_) {
            char c = s_[i_++];
            if (c == '\\' && i_ < n_) {
                ++i_;
            } else if (c == q) {
                return;
            }
        }
    }

    void skip_balanced(char open, char close) {
        if (i_ >= n_ || s_[i_] != open) return;
        int depth = 0;
        while (i_ < n_) {
            skip_ws_and_comments();
            if (i_ >= n_) return;
            char c = s_[i_];
            if (c == '"' || c == '\'') {
                skip_string();
            } else if (c == open) {
                ++depth;
                ++i_;
            } else if (c == close) {
                --depth;
                ++i_;
                if (depth <= 0) return;
            } else {
                ++i_;
            }
        }
    }

    std::pair<std::string_view, size_t> read_ident() {
        skip_ws_and_comments();
        if (i_ >= n_) return {{}, i_};
        if (!is_java_ && s_[i_] == '`') {
            size_t start = i_;
            ++i_;
            while (i_ < n_ && s_[i_] != '`' && s_[i_] != '\n') ++i_;
            std::string_view name = s_.substr(start + 1, i_ - (start + 1));
            if (i_ < n_ && s_[i_] == '`') ++i_;
            return {name, start};
        }
        if (!is_ident_start(static_cast<unsigned char>(s_[i_]))) return {{}, i_};
        size_t start = i_;
        ++i_;
        while (i_ < n_ && is_ident_part(static_cast<unsigned char>(s_[i_]))) ++i_;
        return {s_.substr(start, i_ - start), start};
    }

    std::string read_qualified_name() {
        std::string res;
        for (;;) {
            auto [id, _] = read_ident();
            if (id.empty()) break;
            if (!res.empty()) res.push_back('.');
            res.append(id.data(), id.size());
            skip_ws_and_comments();
            if (i_ < n_ && s_[i_] == '.') {
                ++i_;
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '*') {
                    res += ".*";
                    ++i_;
                    break;
                }
            } else {
                break;
            }
        }
        return res;
    }

    void skip_annotation() {
        ++i_;
        (void)read_ident();
        skip_ws_and_comments();
        if (i_ < n_ && s_[i_] == ':') {
            ++i_;
            skip_ws_and_comments();
            if (i_ < n_ && s_[i_] == '[') {
                skip_balanced('[', ']');
                return;
            }
            read_ident();
        }
        for (;;) {
            skip_ws_and_comments();
            if (i_ < n_ && s_[i_] == '.') {
                ++i_;
                read_ident();
            } else {
                break;
            }
        }
        skip_ws_and_comments();
        if (i_ < n_ && s_[i_] == '<') skip_balanced('<', '>');
        skip_ws_and_comments();
        if (i_ < n_ && s_[i_] == '(') skip_balanced('(', ')');
    }

    std::string clean_slice(size_t start, size_t end, size_t max_len = 80) const {
        std::string out;
        bool prev_ws = false;
        for (size_t k = start; k < end && k < n_; ++k) {
            char c = s_[k];
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                if (!prev_ws && !out.empty()) {
                    out.push_back(' ');
                    prev_ws = true;
                }
            } else {
                out.push_back(c);
                prev_ws = false;
            }
            if (out.size() >= max_len) break;
        }
        while (!out.empty() && out.back() == ' ') out.pop_back();
        return out;
    }

    static bool is_kotlin_modifier(std::string_view w) {
        return w == "public" || w == "private" || w == "protected" || w == "internal" ||
               w == "open" || w == "final" || w == "abstract" || w == "sealed" ||
               w == "data" || w == "inner" || w == "inline" || w == "noinline" ||
               w == "crossinline" || w == "reified" || w == "override" || w == "suspend" ||
               w == "tailrec" || w == "operator" || w == "infix" || w == "external" ||
               w == "expect" || w == "actual" || w == "lateinit" || w == "const" ||
               w == "vararg" || w == "value" || w == "annotation" || w == "enum" ||
               w == "companion" || w == "fun";
    }

    void skip_to_kotlin_decl_end() {
        while (i_ < n_) {
            size_t line_before = lines_.offset_to_pos(i_).line;
            skip_ws_and_comments();
            if (i_ >= n_) return;
            char c = s_[i_];
            if (lines_.offset_to_pos(i_).line > line_before && c != '{' && c != '=' && c != ':' && c != ',') {
                return;
            }
            if (c == ';') {
                ++i_;
                return;
            }
            if (c == '{') {
                skip_balanced('{', '}');
                return;
            }
            if (c == '}') return;
            if (c == '(') {
                skip_balanced('(', ')');
                continue;
            }
            if (c == '[') {
                skip_balanced('[', ']');
                continue;
            }
            if (c == '"' || c == '\'') {
                skip_string();
                continue;
            }
            if (c == '=') {
                ++i_;
                int paren = 0, bracket = 0;
                while (i_ < n_) {
                    char ec = s_[i_];
                    if (ec == '\n' && paren == 0 && bracket == 0) {
                        size_t save = i_;
                        skip_ws_and_comments();
                        if (i_ < n_ && (s_[i_] == '.' || s_[i_] == '?' || s_[i_] == '+' || s_[i_] == '-' || s_[i_] == ':' || s_[i_] == '{')) {
                            continue;
                        }
                        i_ = save;
                        return;
                    }
                    if (ec == '/' && i_ + 1 < n_ && (s_[i_ + 1] == '/' || s_[i_ + 1] == '*')) {
                        skip_ws_and_comments();
                        continue;
                    }
                    if (ec == '"' || ec == '\'') {
                        skip_string();
                    } else if (ec == '{') {
                        skip_balanced('{', '}');
                    } else if (ec == '(') {
                        ++paren;
                        ++i_;
                    } else if (ec == ')') {
                        if (paren > 0) --paren;
                        ++i_;
                    } else if (ec == '[') {
                        ++bracket;
                        ++i_;
                    } else if (ec == ']') {
                        if (bracket > 0) --bracket;
                        ++i_;
                    } else if (ec == ';' && paren == 0 && bracket == 0) {
                        ++i_;
                        return;
                    } else if (ec == '}' && paren == 0 && bracket == 0) {
                        return;
                    } else {
                        ++i_;
                    }
                }
                return;
            }
            ++i_;
        }
    }

    void parse_kotlin_scope(ParsedFile& file, std::vector<ParsedSymbol>& target,
                            const std::string& container, bool inside_type, bool is_enum) {
        bool parsed_enum_entries = !is_enum;
        while (i_ < n_) {
            skip_ws_and_comments();
            if (i_ >= n_) break;
            char c = s_[i_];
            if (c == '}') {
                if (inside_type) ++i_;
                break;
            }
            if (c == ';') {
                ++i_;
                parsed_enum_entries = true;
                continue;
            }
            if (c == '@') {
                skip_annotation();
                continue;
            }
            if (c == '"' || c == '\'') {
                skip_string();
                continue;
            }
            if (c == '{') {
                skip_balanced('{', '}');
                continue;
            }
            if (c == '(') {
                skip_balanced('(', ')');
                continue;
            }

            size_t decl_start = i_;
            bool is_enum_mod = false;
            bool is_companion = false;
            bool is_const = false;
            bool is_fun_interface = false;

            auto [word, word_off] = read_ident();
            if (word.empty()) {
                ++i_;
                continue;
            }

            if (!inside_type && word == "package") {
                file.package_name = read_qualified_name();
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ';') ++i_;
                file.import_insert_line = lines_.offset_to_pos(i_).line + 1;
                continue;
            }
            if (!inside_type && word == "import") {
                std::string fq = read_qualified_name();
                ParsedImport imp;
                if (fq.size() >= 2 && fq.substr(fq.size() - 2) == ".*") {
                    imp.wildcard = true;
                    imp.fq_name = fq.substr(0, fq.size() - 2);
                } else {
                    imp.fq_name = fq;
                }
                size_t save = i_;
                auto [maybe_as, _] = read_ident();
                if (maybe_as == "as") {
                    auto [al, __] = read_ident();
                    imp.alias = std::string(al);
                } else {
                    i_ = save;
                }
                if (!imp.fq_name.empty()) file.imports.push_back(std::move(imp));
                file.import_insert_line = lines_.offset_to_pos(i_).line + 1;
                continue;
            }

            if (!parsed_enum_entries && is_enum && !is_kotlin_modifier(word) &&
                word != "class" && word != "interface" && word != "object" &&
                word != "val" && word != "var" && word != "constructor" && word != "init") {
                ParsedSymbol sym;
                sym.name = std::string(word);
                sym.container = container;
                sym.kind = SymbolKind::EnumMember;
                sym.selection_range = Range{lines_.offset_to_pos(word_off), lines_.offset_to_pos(word_off + word.size())};
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '(') skip_balanced('(', ')');
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '{') skip_balanced('{', '}');
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                target.push_back(std::move(sym));
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ',') ++i_;
                else if (i_ < n_ && s_[i_] == ';') {
                    ++i_;
                    parsed_enum_entries = true;
                }
                continue;
            }

            while (is_kotlin_modifier(word)) {
                if (word == "enum") is_enum_mod = true;
                else if (word == "companion") is_companion = true;
                else if (word == "const") is_const = true;
                else if (word == "fun") {
                    size_t save = i_;
                    auto [next_w, _] = read_ident();
                    if (next_w == "interface") {
                        is_fun_interface = true;
                        word = next_w;
                        break;
                    }
                    i_ = save;
                    break;
                }
                skip_ws_and_comments();
                while (i_ < n_ && s_[i_] == '@') {
                    skip_annotation();
                    skip_ws_and_comments();
                }
                auto [next_w, next_off] = read_ident();
                if (next_w.empty()) break;
                word = next_w;
                word_off = next_off;
            }

            if (word == "class" || word == "interface" || word == "object") {
                auto [name, name_off] = read_ident();
                std::string sym_name;
                size_t sel_start = word_off;
                size_t sel_len = word.size();
                if (!name.empty() && name != "{" && name != ":") {
                    sym_name = std::string(name);
                    sel_start = name_off;
                    sel_len = name.size();
                } else if (is_companion && word == "object") {
                    sym_name = "Companion";
                } else {
                    continue;
                }

                ParsedSymbol sym;
                sym.name = sym_name;
                sym.container = container;
                if (word == "interface" || is_fun_interface) sym.kind = SymbolKind::Interface;
                else if (is_enum_mod) sym.kind = SymbolKind::Enum;
                else if (word == "object") sym.kind = SymbolKind::Module;
                else sym.kind = SymbolKind::Class;
                sym.selection_range = Range{lines_.offset_to_pos(sel_start), lines_.offset_to_pos(sel_start + sel_len)};

                std::string next_container = container.empty() ? sym_name : (container + "." + sym_name);

                size_t header_end = i_;
                while (i_ < n_) {
                    size_t line_before = lines_.offset_to_pos(i_).line;
                    size_t before_ws = i_;
                    skip_ws_and_comments();
                    if (i_ >= n_) break;
                    char hc = s_[i_];
                    if (lines_.offset_to_pos(i_).line > line_before) {
                        bool continues = (hc == '{' || hc == ':' || hc == ',' || hc == '(');
                        if (!continues) {
                            size_t wsave = i_;
                            auto [kw, _] = read_ident();
                            i_ = wsave;
                            if (kw == "where" || kw == "constructor") continues = true;
                        }
                        if (!continues) {
                            i_ = before_ws;
                            break;
                        }
                    }
                    if (hc == '{') {
                        ++i_;
                        parse_kotlin_scope(file, sym.children, next_container, true, is_enum_mod);
                        header_end = i_;
                        break;
                    }
                    if (hc == '<') {
                        skip_balanced('<', '>');
                        header_end = i_;
                    } else if (hc == '(') {
                        size_t p_start = i_;
                        skip_balanced('(', ')');
                        extract_ctor_properties(p_start, i_, sym.children, next_container);
                        header_end = i_;
                    } else if (hc == '@') {
                        skip_annotation();
                        header_end = i_;
                    } else if (hc == '"' || hc == '\'') {
                        skip_string();
                        header_end = i_;
                    } else if (hc == ';' || hc == '}') {
                        if (hc == ';') ++i_;
                        header_end = i_;
                        break;
                    } else {
                        ++i_;
                        header_end = i_;
                    }
                }
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(header_end)};
                target.push_back(std::move(sym));
                continue;
            }

            if (word == "fun") {
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '<') skip_balanced('<', '>');
                skip_ws_and_comments();
                auto [name, name_off] = read_ident();
                if (name.empty()) {
                    skip_to_kotlin_decl_end();
                    continue;
                }
                for (;;) {
                    skip_ws_and_comments();
                    if (i_ < n_ && s_[i_] == '<') {
                        skip_balanced('<', '>');
                        skip_ws_and_comments();
                    }
                    if (i_ < n_ && s_[i_] == '?') {
                        ++i_;
                        skip_ws_and_comments();
                    }
                    if (i_ < n_ && s_[i_] == '.') {
                        ++i_;
                        auto [next_n, next_off] = read_ident();
                        if (!next_n.empty()) {
                            name = next_n;
                            name_off = next_off;
                        }
                    } else {
                        break;
                    }
                }
                size_t sig_start = i_;
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '(') skip_balanced('(', ')');
                size_t sig_end = i_;
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ':') {
                    ++i_;
                    while (i_ < n_ && s_[i_] != '{' && s_[i_] != '=' && s_[i_] != '\n' && s_[i_] != ';') {
                        if (s_[i_] == '<') skip_balanced('<', '>');
                        else if (s_[i_] == '(') skip_balanced('(', ')');
                        else ++i_;
                    }
                    sig_end = i_;
                }
                skip_to_kotlin_decl_end();
                ParsedSymbol sym;
                sym.name = std::string(name);
                sym.detail = clean_slice(sig_start, sig_end, 72);
                sym.container = container;
                sym.kind = inside_type ? SymbolKind::Method : SymbolKind::Function;
                sym.selection_range = Range{lines_.offset_to_pos(name_off), lines_.offset_to_pos(name_off + name.size())};
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                target.push_back(std::move(sym));
                continue;
            }

            if (word == "val" || word == "var") {
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '<') skip_balanced('<', '>');
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '(') {
                    skip_balanced('(', ')');
                    skip_to_kotlin_decl_end();
                    continue;
                }
                auto [name, name_off] = read_ident();
                if (name.empty()) {
                    skip_to_kotlin_decl_end();
                    continue;
                }
                for (;;) {
                    skip_ws_and_comments();
                    if (i_ < n_ && s_[i_] == '<') {
                        skip_balanced('<', '>');
                        skip_ws_and_comments();
                    }
                    if (i_ < n_ && s_[i_] == '?') {
                        ++i_;
                        skip_ws_and_comments();
                    }
                    if (i_ < n_ && s_[i_] == '.') {
                        ++i_;
                        auto [next_n, next_off] = read_ident();
                        if (!next_n.empty()) {
                            name = next_n;
                            name_off = next_off;
                        }
                    } else {
                        break;
                    }
                }
                std::string detail;
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ':') {
                    size_t tstart = i_;
                    ++i_;
                    while (i_ < n_ && s_[i_] != '=' && s_[i_] != '\n' && s_[i_] != ';' && s_[i_] != '{') {
                        if (s_[i_] == '<') skip_balanced('<', '>');
                        else if (s_[i_] == '(') skip_balanced('(', ')');
                        else ++i_;
                    }
                    detail = clean_slice(tstart, i_, 48);
                }
                skip_to_kotlin_decl_end();
                ParsedSymbol sym;
                sym.name = std::string(name);
                sym.detail = std::move(detail);
                sym.container = container;
                sym.kind = is_const ? SymbolKind::Constant : SymbolKind::Property;
                sym.selection_range = Range{lines_.offset_to_pos(name_off), lines_.offset_to_pos(name_off + name.size())};
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                target.push_back(std::move(sym));
                continue;
            }

            if (word == "typealias") {
                auto [name, name_off] = read_ident();
                if (!name.empty()) {
                    skip_to_kotlin_decl_end();
                    ParsedSymbol sym;
                    sym.name = std::string(name);
                    sym.container = container;
                    sym.kind = SymbolKind::Struct;
                    sym.selection_range = Range{lines_.offset_to_pos(name_off), lines_.offset_to_pos(name_off + name.size())};
                    sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                    target.push_back(std::move(sym));
                }
                continue;
            }

            if (word == "constructor" && inside_type) {
                skip_ws_and_comments();
                size_t sig_start = i_;
                if (i_ < n_ && s_[i_] == '(') skip_balanced('(', ')');
                size_t sig_end = i_;
                skip_to_kotlin_decl_end();
                ParsedSymbol sym;
                sym.name = "constructor";
                sym.detail = clean_slice(sig_start, sig_end, 64);
                sym.container = container;
                sym.kind = SymbolKind::Constructor;
                sym.selection_range = Range{lines_.offset_to_pos(word_off), lines_.offset_to_pos(word_off + word.size())};
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                target.push_back(std::move(sym));
                continue;
            }

            if (word == "init" && inside_type) {
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == '{') skip_balanced('{', '}');
                continue;
            }
        }
    }

    void extract_ctor_properties(size_t p_start, size_t p_end, std::vector<ParsedSymbol>& out, const std::string& container) {
        size_t save = i_;
        size_t orig_n = n_;
        i_ = p_start + 1;
        n_ = (p_end > 0) ? p_end - 1 : p_end;
        while (i_ < n_) {
            skip_ws_and_comments();
            if (i_ >= n_) break;
            if (s_[i_] == '@') {
                skip_annotation();
                continue;
            }
            if (s_[i_] == '(') {
                skip_balanced('(', ')');
                continue;
            }
            if (s_[i_] == '<') {
                skip_balanced('<', '>');
                continue;
            }
            if (s_[i_] == '"' || s_[i_] == '\'') {
                skip_string();
                continue;
            }
            auto [w, woff] = read_ident();
            if (w == "val" || w == "var") {
                auto [name, noff] = read_ident();
                if (!name.empty()) {
                    ParsedSymbol sym;
                    sym.name = std::string(name);
                    sym.container = container;
                    sym.kind = SymbolKind::Property;
                    sym.selection_range = Range{lines_.offset_to_pos(noff), lines_.offset_to_pos(noff + name.size())};
                    sym.range = Range{lines_.offset_to_pos(woff), lines_.offset_to_pos(noff + name.size())};
                    out.push_back(std::move(sym));
                }
            } else if (w.empty()) {
                ++i_;
            }
        }
        n_ = orig_n;
        i_ = save;
    }

    static bool is_java_modifier(std::string_view w) {
        return w == "public" || w == "private" || w == "protected" || w == "static" ||
               w == "final" || w == "abstract" || w == "synchronized" || w == "native" ||
               w == "strictfp" || w == "transient" || w == "volatile" || w == "default" ||
               w == "sealed" || w == "non-sealed";
    }

    void parse_java_scope(ParsedFile& file, std::vector<ParsedSymbol>& target,
                          const std::string& container, bool inside_type) {
        while (i_ < n_) {
            skip_ws_and_comments();
            if (i_ >= n_) break;
            char c = s_[i_];
            if (c == '}') {
                if (inside_type) ++i_;
                break;
            }
            if (c == ';') {
                ++i_;
                continue;
            }
            if (c == '@') {
                size_t save = i_;
                ++i_;
                auto [w, _] = read_ident();
                if (w == "interface") {
                    i_ = save + 1;
                } else {
                    i_ = save;
                    skip_annotation();
                    continue;
                }
            }
            if (c == '"' || c == '\'') {
                skip_string();
                continue;
            }
            if (c == '{') {
                skip_balanced('{', '}');
                continue;
            }
            if (c == '(') {
                skip_balanced('(', ')');
                continue;
            }

            size_t decl_start = i_;
            auto [word, word_off] = read_ident();
            if (word.empty()) {
                ++i_;
                continue;
            }
            if (!inside_type && word == "package") {
                file.package_name = read_qualified_name();
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ';') ++i_;
                file.import_insert_line = lines_.offset_to_pos(i_).line + 1;
                continue;
            }
            if (!inside_type && word == "import") {
                size_t save = i_;
                auto [maybe_static, _] = read_ident();
                if (maybe_static != "static") i_ = save;
                std::string fq = read_qualified_name();
                ParsedImport imp;
                if (fq.size() >= 2 && fq.substr(fq.size() - 2) == ".*") {
                    imp.wildcard = true;
                    imp.fq_name = fq.substr(0, fq.size() - 2);
                } else {
                    imp.fq_name = fq;
                }
                if (!imp.fq_name.empty()) file.imports.push_back(std::move(imp));
                skip_ws_and_comments();
                if (i_ < n_ && s_[i_] == ';') ++i_;
                file.import_insert_line = lines_.offset_to_pos(i_).line + 1;
                continue;
            }

            while (is_java_modifier(word)) {
                skip_ws_and_comments();
                while (i_ < n_ && s_[i_] == '@') {
                    size_t save = i_;
                    ++i_;
                    auto [aw, _] = read_ident();
                    if (aw == "interface") {
                        i_ = save + 1;
                        break;
                    }
                    i_ = save;
                    skip_annotation();
                    skip_ws_and_comments();
                }
                if (i_ < n_ && s_[i_] == '<') skip_balanced('<', '>');
                auto [nw, noff] = read_ident();
                if (nw.empty()) break;
                word = nw;
                word_off = noff;
            }

            if (word == "class" || word == "interface" || word == "enum" || word == "record") {
                auto [name, name_off] = read_ident();
                if (name.empty()) continue;
                ParsedSymbol sym;
                sym.name = std::string(name);
                sym.container = container;
                if (word == "interface") sym.kind = SymbolKind::Interface;
                else if (word == "enum") sym.kind = SymbolKind::Enum;
                else sym.kind = SymbolKind::Class;
                sym.selection_range = Range{lines_.offset_to_pos(name_off), lines_.offset_to_pos(name_off + name.size())};
                std::string next_container = container.empty() ? sym.name : (container + "." + sym.name);
                while (i_ < n_) {
                    skip_ws_and_comments();
                    if (i_ >= n_) break;
                    if (s_[i_] == '{') {
                        ++i_;
                        parse_java_scope(file, sym.children, next_container, true);
                        break;
                    }
                    if (s_[i_] == '<') skip_balanced('<', '>');
                    else if (s_[i_] == '(') skip_balanced('(', ')');
                    else if (s_[i_] == ';') {
                        ++i_;
                        break;
                    } else ++i_;
                }
                sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                target.push_back(std::move(sym));
                continue;
            }

            if (inside_type) {
                std::string_view prev_ident = word;
                size_t prev_off = word_off;
                while (i_ < n_) {
                    skip_ws_and_comments();
                    if (i_ >= n_) break;
                    char hc = s_[i_];
                    if (hc == '<') {
                        skip_balanced('<', '>');
                    } else if (hc == '[') {
                        skip_balanced('[', ']');
                    } else if (hc == '.') {
                        ++i_;
                        auto [id, off] = read_ident();
                        if (!id.empty()) {
                            prev_ident = id;
                            prev_off = off;
                        }
                    } else if (hc == '(') {
                        size_t sig_start = i_;
                        skip_balanced('(', ')');
                        size_t sig_end = i_;
                        while (i_ < n_) {
                            skip_ws_and_comments();
                            if (i_ >= n_) break;
                            if (s_[i_] == '{') {
                                skip_balanced('{', '}');
                                break;
                            }
                            if (s_[i_] == ';') {
                                ++i_;
                                break;
                            }
                            ++i_;
                        }
                        if (prev_ident != "if" && prev_ident != "for" && prev_ident != "while" &&
                            prev_ident != "switch" && prev_ident != "catch" && prev_ident != "return") {
                            ParsedSymbol sym;
                            sym.name = std::string(prev_ident);
                            sym.detail = clean_slice(sig_start, sig_end, 72);
                            sym.container = container;
                            sym.kind = SymbolKind::Method;
                            sym.selection_range = Range{lines_.offset_to_pos(prev_off), lines_.offset_to_pos(prev_off + prev_ident.size())};
                            sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                            target.push_back(std::move(sym));
                        }
                        break;
                    } else if (hc == '=' || hc == ';') {
                        if (hc == '=') {
                            while (i_ < n_ && s_[i_] != ';') {
                                if (s_[i_] == '{') skip_balanced('{', '}');
                                else if (s_[i_] == '"' || s_[i_] == '\'') skip_string();
                                else ++i_;
                            }
                        }
                        if (i_ < n_ && s_[i_] == ';') ++i_;
                        if (!prev_ident.empty() && prev_ident != word) {
                            ParsedSymbol sym;
                            sym.name = std::string(prev_ident);
                            sym.container = container;
                            sym.kind = SymbolKind::Field;
                            sym.selection_range = Range{lines_.offset_to_pos(prev_off), lines_.offset_to_pos(prev_off + prev_ident.size())};
                            sym.range = Range{lines_.offset_to_pos(decl_start), lines_.offset_to_pos(i_)};
                            target.push_back(std::move(sym));
                        }
                        break;
                    } else if (hc == '{' || hc == '}') {
                        break;
                    } else {
                        auto [id, off] = read_ident();
                        if (!id.empty()) {
                            prev_ident = id;
                            prev_off = off;
                        } else {
                            ++i_;
                        }
                    }
                }
            }
        }
    }
};

inline ParsedFile parse_source(std::string_view text, bool is_java) {
    return SourceScanner(text, is_java).parse();
}

}
