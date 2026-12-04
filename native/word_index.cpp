#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <deque>
#include <fcntl.h>
#include <string>
#include <string_view>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>
#include <unordered_map>
#include <vector>

namespace {

constexpr std::array<uint8_t, 256> makeStartTable() {
    std::array<uint8_t, 256> t{};
    for (int c = 'A'; c <= 'Z'; ++c) t[c] = 1;
    for (int c = 'a'; c <= 'z'; ++c) t[c] = 1;
    t['_'] = 1;
    for (int c = 0x80; c < 256; ++c) t[c] = 2;
    return t;
}

constexpr std::array<uint8_t, 256> makePartTable() {
    std::array<uint8_t, 256> t{};
    for (int c = 'A'; c <= 'Z'; ++c) t[c] = 1;
    for (int c = 'a'; c <= 'z'; ++c) t[c] = 1;
    for (int c = '0'; c <= '9'; ++c) t[c] = 1;
    t['_'] = 1;
    for (int c = 0x80; c < 256; ++c) t[c] = 2;
    return t;
}

constexpr std::array<uint8_t, 256> makeDigitTable() {
    std::array<uint8_t, 256> t{};
    for (int c = '0'; c <= '9'; ++c) t[c] = 1;
    return t;
}

constexpr auto kStart = makeStartTable();
constexpr auto kPart = makePartTable();
constexpr auto kDigit = makeDigitTable();
constexpr size_t kMmapThreshold = 65536;
constexpr size_t kMaxWordBytes = 4096;

inline size_t decodeUtf8(const uint8_t* data, size_t len, size_t pos, uint32_t& cp) noexcept {
    const uint8_t b0 = data[pos];
    if ((b0 & 0xE0u) == 0xC0u && pos + 1 < len) {
        cp = ((b0 & 0x1Fu) << 6) | (data[pos + 1] & 0x3Fu);
        return 2;
    }
    if ((b0 & 0xF0u) == 0xE0u && pos + 2 < len) {
        cp = ((b0 & 0x0Fu) << 12) | ((data[pos + 1] & 0x3Fu) << 6) | (data[pos + 2] & 0x3Fu);
        return 3;
    }
    if ((b0 & 0xF8u) == 0xF0u && pos + 3 < len) {
        cp = ((b0 & 0x07u) << 18) | ((data[pos + 1] & 0x3Fu) << 12) |
             ((data[pos + 2] & 0x3Fu) << 6) | (data[pos + 3] & 0x3Fu);
        return 4;
    }
    cp = b0;
    return 1;
}

inline bool isUnicodeLetter(uint32_t cp) noexcept {
    if (cp >= 0x00C0u && cp <= 0x02AFu) return cp != 0x00D7u && cp != 0x00F7u;
    if (cp == 0x00AAu || cp == 0x00B5u || cp == 0x00BAu) return true;
    if (cp >= 0x0370u && cp <= 0x1FFFu) return cp != 0x037Eu && cp != 0x0387u;
    if (cp >= 0x3040u && cp <= 0xD7AFu) return true;
    if (cp >= 0xF900u && cp <= 0xFAFFu) return true;
    if (cp >= 0xFF21u && cp <= 0xFF5Au) return (cp <= 0xFF3Au) || (cp >= 0xFF41u);
    return false;
}

struct StringHash {
    using is_transparent = void;
    size_t operator()(std::string_view sv) const noexcept {
        return std::hash<std::string_view>{}(sv);
    }
    size_t operator()(const std::string& s) const noexcept {
        return std::hash<std::string_view>{}(s);
    }
};

struct StringEq {
    using is_transparent = void;
    bool operator()(std::string_view a, std::string_view b) const noexcept {
        return a == b;
    }
};

struct ThreadResult {
    std::deque<std::string> dict;
    std::unordered_map<std::string_view, uint32_t, StringHash, StringEq> lookup;
    std::vector<std::pair<size_t, std::vector<uint32_t>>> files;
    std::vector<size_t> failed;
};

inline void recordWord(
    std::string_view sv,
    ThreadResult& out,
    std::vector<uint32_t>& fileWords,
    std::vector<uint32_t>& seenStamp,
    uint32_t currentStamp
) {
    if (sv.size() > kMaxWordBytes) return;
    auto it = out.lookup.find(sv);
    uint32_t id;
    if (it != out.lookup.end()) {
        id = it->second;
    } else {
        id = static_cast<uint32_t>(out.dict.size());
        out.dict.emplace_back(sv.data(), sv.size());
        out.lookup.emplace(std::string_view(out.dict.back()), id);
        seenStamp.push_back(0);
    }
    if (seenStamp[id] != currentStamp) {
        seenStamp[id] = currentStamp;
        fileWords.push_back(id);
    }
}

void scanBuffer(
    const uint8_t* data,
    size_t len,
    ThreadResult& out,
    std::vector<uint32_t>& fileWords,
    std::vector<uint32_t>& seenStamp,
    uint32_t currentStamp
) {
    fileWords.clear();
    size_t i = 0;
    while (i < len) {
        const uint8_t b = data[i];
        const uint8_t startKind = kStart[b];
        if (startKind == 1) {
            const size_t start = i++;
            while (i < len) {
                const uint8_t pk = kPart[data[i]];
                if (pk == 1) {
                    ++i;
                } else if (pk == 2) {
                    uint32_t cp = 0;
                    const size_t adv = decodeUtf8(data, len, i, cp);
                    if (isUnicodeLetter(cp)) {
                        i += adv;
                    } else {
                        break;
                    }
                } else {
                    break;
                }
            }
            recordWord(std::string_view(reinterpret_cast<const char*>(data + start), i - start), out, fileWords, seenStamp, currentStamp);
        } else if (startKind == 2) {
            uint32_t cp = 0;
            const size_t adv = decodeUtf8(data, len, i, cp);
            if (isUnicodeLetter(cp)) {
                const size_t start = i;
                i += adv;
                while (i < len) {
                    const uint8_t pk = kPart[data[i]];
                    if (pk == 1) {
                        ++i;
                    } else if (pk == 2) {
                        uint32_t nextCp = 0;
                        const size_t nextAdv = decodeUtf8(data, len, i, nextCp);
                        if (isUnicodeLetter(nextCp)) {
                            i += nextAdv;
                        } else {
                            break;
                        }
                    } else {
                        break;
                    }
                }
                recordWord(std::string_view(reinterpret_cast<const char*>(data + start), i - start), out, fileWords, seenStamp, currentStamp);
            } else {
                i += adv;
            }
        } else if (kDigit[b] != 0) {
            ++i;
            while (i < len) {
                const uint8_t pk = kPart[data[i]];
                if (pk == 1) {
                    ++i;
                } else if (pk == 2) {
                    uint32_t cp = 0;
                    const size_t adv = decodeUtf8(data, len, i, cp);
                    if (isUnicodeLetter(cp)) {
                        i += adv;
                    } else {
                        break;
                    }
                } else {
                    break;
                }
            }
        } else {
            ++i;
        }
    }
}

bool readFileAndScan(
    const std::string& path,
    ThreadResult& out,
    std::vector<uint8_t>& scratch,
    std::vector<uint32_t>& fileWords,
    std::vector<uint32_t>& seenStamp,
    uint32_t currentStamp
) {
    const int fd = ::open(path.c_str(), O_RDONLY);
    if (fd < 0) return false;

    struct stat st {};
    if (::fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        ::close(fd);
        return false;
    }

    const size_t size = static_cast<size_t>(st.st_size);
    if (size == 0) {
        ::close(fd);
        fileWords.clear();
        return true;
    }

    if (size >= kMmapThreshold) {
        void* mapped = ::mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0);
        ::close(fd);
        if (mapped == MAP_FAILED) return false;
#ifdef MADV_SEQUENTIAL
        ::madvise(mapped, size, MADV_SEQUENTIAL);
#endif
        scanBuffer(static_cast<const uint8_t*>(mapped), size, out, fileWords, seenStamp, currentStamp);
        ::munmap(mapped, size);
        return true;
    }

    scratch.resize(size);
    size_t total = 0;
    while (total < size) {
        const ssize_t n = ::read(fd, scratch.data() + total, size - total);
        if (n <= 0) break;
        total += static_cast<size_t>(n);
    }
    ::close(fd);
    scanBuffer(scratch.data(), total, out, fileWords, seenStamp, currentStamp);
    return true;
}

inline void appendU32(std::vector<uint8_t>& buf, uint32_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 16) & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 24) & 0xFFu));
}

inline void appendI32(std::vector<uint8_t>& buf, int32_t v) {
    appendU32(buf, static_cast<uint32_t>(v));
}

inline void appendU16(std::vector<uint8_t>& buf, uint16_t v) {
    buf.push_back(static_cast<uint8_t>(v & 0xFFu));
    buf.push_back(static_cast<uint8_t>((v >> 8) & 0xFFu));
}

}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_kotlinlsp_index_NativeWordIndex_scanFilesPacked(
    JNIEnv* env,
    jclass,
    jobjectArray jpaths
) {
    if (jpaths == nullptr) return nullptr;
    const jsize count = env->GetArrayLength(jpaths);
    if (count == 0) {
        std::vector<uint8_t> empty;
        appendI32(empty, 0);
        appendI32(empty, 0);
        jbyteArray arr = env->NewByteArray(static_cast<jsize>(empty.size()));
        if (arr != nullptr) {
            env->SetByteArrayRegion(arr, 0, static_cast<jsize>(empty.size()), reinterpret_cast<const jbyte*>(empty.data()));
        }
        return arr;
    }

    std::vector<std::string> paths;
    paths.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(jpaths, i));
        if (jstr == nullptr) {
            paths.emplace_back();
            continue;
        }
        const char* chars = env->GetStringUTFChars(jstr, nullptr);
        if (chars != nullptr) {
            paths.emplace_back(chars);
            env->ReleaseStringUTFChars(jstr, chars);
        } else {
            paths.emplace_back();
        }
        env->DeleteLocalRef(jstr);
    }

    const unsigned hw = std::max(1u, std::thread::hardware_concurrency());
    const size_t numThreads = std::min<size_t>(hw, std::min<size_t>(paths.size(), 16));

    std::vector<ThreadResult> results(numThreads);
    std::atomic<size_t> nextIndex{0};

    auto workerFn = [&](size_t tid) {
        ThreadResult& res = results[tid];
        res.lookup.reserve(8192);
        std::vector<uint8_t> scratch;
        scratch.reserve(kMmapThreshold);
        std::vector<uint32_t> fileWords;
        fileWords.reserve(256);
        std::vector<uint32_t> seenStamp;
        seenStamp.reserve(4096);
        uint32_t stamp = 0;

        while (true) {
            const size_t idx = nextIndex.fetch_add(1, std::memory_order_relaxed);
            if (idx >= paths.size()) break;
            ++stamp;
            if (paths[idx].empty() || !readFileAndScan(paths[idx], res, scratch, fileWords, seenStamp, stamp)) {
                res.failed.push_back(idx);
            } else {
                res.files.emplace_back(idx, fileWords);
            }
        }
    };

    if (numThreads <= 1) {
        workerFn(0);
    } else {
        std::vector<std::thread> threads;
        threads.reserve(numThreads);
        for (size_t t = 0; t < numThreads; ++t) {
            threads.emplace_back(workerFn, t);
        }
        for (auto& th : threads) th.join();
    }

    std::vector<std::string_view> globalDict;
    std::unordered_map<std::string_view, uint32_t, StringHash, StringEq> globalLookup;
    size_t totalWordsHint = 0;
    for (const auto& r : results) totalWordsHint += r.dict.size();
    globalDict.reserve(totalWordsHint);
    globalLookup.reserve(totalWordsHint * 2);

    std::vector<std::vector<uint32_t>> remap(numThreads);
    for (size_t t = 0; t < numThreads; ++t) {
        const auto& localDict = results[t].dict;
        auto& map = remap[t];
        map.resize(localDict.size());
        for (size_t i = 0; i < localDict.size(); ++i) {
            std::string_view sv(localDict[i]);
            auto [it, inserted] = globalLookup.emplace(sv, static_cast<uint32_t>(globalDict.size()));
            if (inserted) {
                globalDict.push_back(sv);
            }
            map[i] = it->second;
        }
    }

    std::vector<int32_t> fileStatus(paths.size(), -1);
    std::vector<const std::vector<uint32_t>*> fileWordPtrs(paths.size(), nullptr);
    std::vector<size_t> fileThreadOwner(paths.size(), 0);
    size_t totalFileWordRefs = 0;
    for (size_t t = 0; t < numThreads; ++t) {
        for (const auto& [idx, words] : results[t].files) {
            fileStatus[idx] = static_cast<int32_t>(words.size());
            fileWordPtrs[idx] = &words;
            fileThreadOwner[idx] = t;
            totalFileWordRefs += words.size();
        }
    }

    size_t dictBytes = 0;
    for (const auto& sv : globalDict) dictBytes += 2 + sv.size();

    std::vector<uint8_t> packed;
    packed.reserve(8 + dictBytes + paths.size() * 4 + totalFileWordRefs * 4);

    appendI32(packed, static_cast<int32_t>(globalDict.size()));
    for (const auto& sv : globalDict) {
        appendU16(packed, static_cast<uint16_t>(sv.size()));
        packed.insert(packed.end(), reinterpret_cast<const uint8_t*>(sv.data()), reinterpret_cast<const uint8_t*>(sv.data()) + sv.size());
    }

    appendI32(packed, static_cast<int32_t>(paths.size()));
    for (size_t idx = 0; idx < paths.size(); ++idx) {
        const int32_t n = fileStatus[idx];
        appendI32(packed, n);
        if (n > 0) {
            const auto& words = *fileWordPtrs[idx];
            const auto& map = remap[fileThreadOwner[idx]];
            for (uint32_t localId : words) {
                appendU32(packed, map[localId]);
            }
        }
    }

    jbyteArray out = env->NewByteArray(static_cast<jsize>(packed.size()));
    if (out != nullptr && !packed.empty()) {
        env->SetByteArrayRegion(out, 0, static_cast<jsize>(packed.size()), reinterpret_cast<const jbyte*>(packed.data()));
    }
    return out;
}
