#pragma once

#include <cctype>
#include <charconv>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <optional>
#include <string>
#include <string_view>
#include <utility>
#include <variant>
#include <vector>

namespace koda::json {

struct Value;
using Array = std::vector<Value>;
using Object = std::vector<std::pair<std::string, Value>>;

struct Value {
    using Storage = std::variant<std::nullptr_t, bool, int64_t, double, std::string, Array, Object>;
    Storage data;

    Value() : data(nullptr) {}
    Value(std::nullptr_t) : data(nullptr) {}
    Value(bool b) : data(b) {}
    Value(int i) : data(static_cast<int64_t>(i)) {}
    Value(int64_t i) : data(i) {}
    Value(size_t i) : data(static_cast<int64_t>(i)) {}
    Value(double d) : data(d) {}
    Value(const char* s) : data(std::string(s)) {}
    Value(std::string s) : data(std::move(s)) {}
    Value(std::string_view s) : data(std::string(s)) {}
    Value(Array a) : data(std::move(a)) {}
    Value(Object o) : data(std::move(o)) {}

    bool is_null() const { return std::holds_alternative<std::nullptr_t>(data); }
    bool is_bool() const { return std::holds_alternative<bool>(data); }
    bool is_int() const { return std::holds_alternative<int64_t>(data); }
    bool is_double() const { return std::holds_alternative<double>(data); }
    bool is_number() const { return is_int() || is_double(); }
    bool is_string() const { return std::holds_alternative<std::string>(data); }
    bool is_array() const { return std::holds_alternative<Array>(data); }
    bool is_object() const { return std::holds_alternative<Object>(data); }

    bool as_bool(bool def = false) const { return is_bool() ? std::get<bool>(data) : def; }
    int64_t as_int(int64_t def = 0) const {
        if (is_int()) return std::get<int64_t>(data);
        if (is_double()) return static_cast<int64_t>(std::get<double>(data));
        return def;
    }
    const std::string& as_string() const {
        static const std::string empty;
        return is_string() ? std::get<std::string>(data) : empty;
    }
    const Array& as_array() const {
        static const Array empty;
        return is_array() ? std::get<Array>(data) : empty;
    }
    Array& as_array_mut() { return std::get<Array>(data); }
    const Object& as_object() const {
        static const Object empty;
        return is_object() ? std::get<Object>(data) : empty;
    }
    Object& as_object_mut() { return std::get<Object>(data); }

    const Value* get(std::string_view key) const {
        if (!is_object()) return nullptr;
        for (const auto& [k, v] : std::get<Object>(data)) {
            if (k == key) return &v;
        }
        return nullptr;
    }

    Value* get_mut(std::string_view key) {
        if (!is_object()) return nullptr;
        for (auto& [k, v] : std::get<Object>(data)) {
            if (k == key) return &v;
        }
        return nullptr;
    }

    void set(std::string key, Value val) {
        if (!is_object()) data = Object{};
        auto& obj = std::get<Object>(data);
        for (auto& [k, v] : obj) {
            if (k == key) {
                v = std::move(val);
                return;
            }
        }
        obj.emplace_back(std::move(key), std::move(val));
    }

    static Value object() { return Value(Object{}); }
    static Value array() { return Value(Array{}); }
};

inline void append_escaped(std::string& out, std::string_view s) {
    out.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[7];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
        }
    }
    out.push_back('"');
}

inline void dump_to(std::string& out, const Value& v) {
    if (v.is_null()) {
        out += "null";
    } else if (v.is_bool()) {
        out += v.as_bool() ? "true" : "false";
    } else if (v.is_int()) {
        char buf[32];
        auto [ptr, ec] = std::to_chars(buf, buf + sizeof(buf), std::get<int64_t>(v.data));
        out.append(buf, static_cast<size_t>(ptr - buf));
    } else if (v.is_double()) {
        double d = std::get<double>(v.data);
        if (!std::isfinite(d)) {
            out += "null";
        } else {
            char buf[64];
            int n = std::snprintf(buf, sizeof(buf), "%.17g", d);
            out.append(buf, static_cast<size_t>(n));
        }
    } else if (v.is_string()) {
        append_escaped(out, v.as_string());
    } else if (v.is_array()) {
        out.push_back('[');
        const auto& arr = v.as_array();
        for (size_t i = 0; i < arr.size(); ++i) {
            if (i > 0) out.push_back(',');
            dump_to(out, arr[i]);
        }
        out.push_back(']');
    } else if (v.is_object()) {
        out.push_back('{');
        const auto& obj = v.as_object();
        for (size_t i = 0; i < obj.size(); ++i) {
            if (i > 0) out.push_back(',');
            append_escaped(out, obj[i].first);
            out.push_back(':');
            dump_to(out, obj[i].second);
        }
        out.push_back('}');
    }
}

inline std::string dump(const Value& v) {
    std::string out;
    out.reserve(256);
    dump_to(out, v);
    return out;
}

class Parser {
public:
    explicit Parser(std::string_view input) : s_(input), i_(0) {}

    std::optional<Value> parse() {
        skip_ws();
        auto v = parse_value();
        if (!v) return std::nullopt;
        skip_ws();
        if (i_ != s_.size()) return std::nullopt;
        return v;
    }

private:
    std::string_view s_;
    size_t i_;

    void skip_ws() {
        while (i_ < s_.size() && (s_[i_] == ' ' || s_[i_] == '\t' || s_[i_] == '\r' || s_[i_] == '\n')) {
            ++i_;
        }
    }

    static void append_utf8(std::string& out, uint32_t cp) {
        if (cp <= 0x7F) {
            out.push_back(static_cast<char>(cp));
        } else if (cp <= 0x7FF) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp <= 0xFFFF) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }

    std::optional<uint16_t> parse_hex4() {
        if (i_ + 4 > s_.size()) return std::nullopt;
        uint16_t val = 0;
        for (int k = 0; k < 4; ++k) {
            char c = s_[i_++];
            val <<= 4;
            if (c >= '0' && c <= '9') val |= static_cast<uint16_t>(c - '0');
            else if (c >= 'a' && c <= 'f') val |= static_cast<uint16_t>(10 + c - 'a');
            else if (c >= 'A' && c <= 'F') val |= static_cast<uint16_t>(10 + c - 'A');
            else return std::nullopt;
        }
        return val;
    }

    std::optional<std::string> parse_string() {
        if (i_ >= s_.size() || s_[i_] != '"') return std::nullopt;
        ++i_;
        std::string out;
        while (i_ < s_.size()) {
            char c = s_[i_++];
            if (c == '"') return out;
            if (c == '\\') {
                if (i_ >= s_.size()) return std::nullopt;
                char e = s_[i_++];
                switch (e) {
                    case '"': out.push_back('"'); break;
                    case '\\': out.push_back('\\'); break;
                    case '/': out.push_back('/'); break;
                    case 'b': out.push_back('\b'); break;
                    case 'f': out.push_back('\f'); break;
                    case 'n': out.push_back('\n'); break;
                    case 'r': out.push_back('\r'); break;
                    case 't': out.push_back('\t'); break;
                    case 'u': {
                        auto u1 = parse_hex4();
                        if (!u1) return std::nullopt;
                        uint32_t cp = *u1;
                        if (cp >= 0xD800 && cp <= 0xDBFF) {
                            if (i_ + 2 <= s_.size() && s_[i_] == '\\' && s_[i_ + 1] == 'u') {
                                i_ += 2;
                                auto u2 = parse_hex4();
                                if (!u2 || *u2 < 0xDC00 || *u2 > 0xDFFF) return std::nullopt;
                                cp = 0x10000 + (((cp - 0xD800) << 10) | (*u2 - 0xDC00));
                            }
                        }
                        append_utf8(out, cp);
                        break;
                    }
                    default:
                        return std::nullopt;
                }
            } else {
                out.push_back(c);
            }
        }
        return std::nullopt;
    }

    std::optional<Value> parse_number() {
        size_t start = i_;
        if (i_ < s_.size() && s_[i_] == '-') ++i_;
        if (i_ >= s_.size() || !std::isdigit(static_cast<unsigned char>(s_[i_]))) return std::nullopt;
        while (i_ < s_.size() && std::isdigit(static_cast<unsigned char>(s_[i_]))) ++i_;
        bool is_float = false;
        if (i_ < s_.size() && s_[i_] == '.') {
            is_float = true;
            ++i_;
            if (i_ >= s_.size() || !std::isdigit(static_cast<unsigned char>(s_[i_]))) return std::nullopt;
            while (i_ < s_.size() && std::isdigit(static_cast<unsigned char>(s_[i_]))) ++i_;
        }
        if (i_ < s_.size() && (s_[i_] == 'e' || s_[i_] == 'E')) {
            is_float = true;
            ++i_;
            if (i_ < s_.size() && (s_[i_] == '+' || s_[i_] == '-')) ++i_;
            if (i_ >= s_.size() || !std::isdigit(static_cast<unsigned char>(s_[i_]))) return std::nullopt;
            while (i_ < s_.size() && std::isdigit(static_cast<unsigned char>(s_[i_]))) ++i_;
        }
        std::string_view token = s_.substr(start, i_ - start);
        if (!is_float) {
            int64_t iv = 0;
            auto [ptr, ec] = std::from_chars(token.data(), token.data() + token.size(), iv);
            if (ec == std::errc{} && ptr == token.data() + token.size()) return Value(iv);
        }
        std::string tmp(token);
        char* end = nullptr;
        double dv = std::strtod(tmp.c_str(), &end);
        if (end != tmp.c_str() + tmp.size()) return std::nullopt;
        return Value(dv);
    }

    std::optional<Value> parse_array() {
        ++i_;
        Array arr;
        skip_ws();
        if (i_ < s_.size() && s_[i_] == ']') {
            ++i_;
            return Value(std::move(arr));
        }
        for (;;) {
            skip_ws();
            auto elem = parse_value();
            if (!elem) return std::nullopt;
            arr.push_back(std::move(*elem));
            skip_ws();
            if (i_ >= s_.size()) return std::nullopt;
            if (s_[i_] == ']') {
                ++i_;
                return Value(std::move(arr));
            }
            if (s_[i_] != ',') return std::nullopt;
            ++i_;
        }
    }

    std::optional<Value> parse_object() {
        ++i_;
        Object obj;
        skip_ws();
        if (i_ < s_.size() && s_[i_] == '}') {
            ++i_;
            return Value(std::move(obj));
        }
        for (;;) {
            skip_ws();
            auto key = parse_string();
            if (!key) return std::nullopt;
            skip_ws();
            if (i_ >= s_.size() || s_[i_] != ':') return std::nullopt;
            ++i_;
            skip_ws();
            auto val = parse_value();
            if (!val) return std::nullopt;
            obj.emplace_back(std::move(*key), std::move(*val));
            skip_ws();
            if (i_ >= s_.size()) return std::nullopt;
            if (s_[i_] == '}') {
                ++i_;
                return Value(std::move(obj));
            }
            if (s_[i_] != ',') return std::nullopt;
            ++i_;
        }
    }

    std::optional<Value> parse_value() {
        if (i_ >= s_.size()) return std::nullopt;
        char c = s_[i_];
        if (c == '{') return parse_object();
        if (c == '[') return parse_array();
        if (c == '"') {
            auto str = parse_string();
            if (!str) return std::nullopt;
            return Value(std::move(*str));
        }
        if (c == 't' && s_.substr(i_, 4) == "true") {
            i_ += 4;
            return Value(true);
        }
        if (c == 'f' && s_.substr(i_, 5) == "false") {
            i_ += 5;
            return Value(false);
        }
        if (c == 'n' && s_.substr(i_, 4) == "null") {
            i_ += 4;
            return Value(nullptr);
        }
        if (c == '-' || std::isdigit(static_cast<unsigned char>(c))) {
            return parse_number();
        }
        return std::nullopt;
    }
};

inline std::optional<Value> parse(std::string_view input) {
    return Parser(input).parse();
}

}
