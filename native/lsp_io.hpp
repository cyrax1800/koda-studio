#pragma once

#include <cctype>
#include <cerrno>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <unistd.h>

namespace koda::lsp {

class LspReader {
public:
    explicit LspReader(int fd) : fd_(fd) {}

    std::optional<std::string> read_message() {
        size_t content_length = 0;
        bool has_length = false;

        for (;;) {
            auto line = read_line();
            if (!line) return std::nullopt;
            if (line->empty()) {
                if (has_length) break;
                continue;
            }
            if (line->size() >= 15) {
                bool match = true;
                constexpr std::string_view prefix = "content-length:";
                for (size_t i = 0; i < prefix.size(); ++i) {
                    if (std::tolower(static_cast<unsigned char>((*line)[i])) != prefix[i]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    const char* p = line->c_str() + prefix.size();
                    while (*p == ' ' || *p == '\t') ++p;
                    char* end = nullptr;
                    unsigned long long len = std::strtoull(p, &end, 10);
                    if (end != p) {
                        content_length = static_cast<size_t>(len);
                        has_length = true;
                    }
                }
            }
        }

        std::string body(content_length, '\0');
        size_t got = 0;
        while (got < content_length) {
            if (pos_ < len_) {
                size_t avail = len_ - pos_;
                size_t take = (content_length - got < avail) ? (content_length - got) : avail;
                std::memcpy(body.data() + got, buf_ + pos_, take);
                pos_ += take;
                got += take;
                continue;
            }
            if (!refill()) return std::nullopt;
        }
        return body;
    }

private:
    static constexpr size_t kBufSize = 65536;
    int fd_;
    char buf_[kBufSize];
    size_t pos_ = 0;
    size_t len_ = 0;

    bool refill() {
        pos_ = 0;
        len_ = 0;
        for (;;) {
            ssize_t n = ::read(fd_, buf_, kBufSize);
            if (n > 0) {
                len_ = static_cast<size_t>(n);
                return true;
            }
            if (n == 0) return false;
            if (errno == EINTR) continue;
            return false;
        }
    }

    std::optional<std::string> read_line() {
        std::string line;
        for (;;) {
            if (pos_ >= len_) {
                if (!refill()) {
                    if (line.empty()) return std::nullopt;
                    return line;
                }
            }
            char c = buf_[pos_++];
            if (c == '\n') {
                if (!line.empty() && line.back() == '\r') line.pop_back();
                return line;
            }
            line.push_back(c);
        }
    }
};

class LspWriter {
public:
    explicit LspWriter(int fd) : fd_(fd) {}

    bool write_message(std::string_view payload) {
        std::lock_guard<std::mutex> lock(mu_);
        if (fd_ < 0) return false;
        std::string frame;
        frame.reserve(payload.size() + 40);
        frame += "Content-Length: ";
        frame += std::to_string(payload.size());
        frame += "\r\n\r\n";
        frame.append(payload.data(), payload.size());
        return write_all(frame.data(), frame.size());
    }

    void close_fd() {
        std::lock_guard<std::mutex> lock(mu_);
        if (fd_ >= 0) {
            ::close(fd_);
            fd_ = -1;
        }
    }

private:
    int fd_;
    std::mutex mu_;

    bool write_all(const char* data, size_t size) {
        size_t sent = 0;
        while (sent < size) {
            ssize_t n = ::write(fd_, data + sent, size - sent);
            if (n > 0) {
                sent += static_cast<size_t>(n);
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            return false;
        }
        return true;
    }
};

}
