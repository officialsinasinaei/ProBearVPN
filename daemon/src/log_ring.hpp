#pragma once

#include <algorithm>
#include <chrono>
#include <cctype>
#include <cstdint>
#include <ctime>
#include <deque>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#endif

namespace qobear {

struct LogEntry {
    int64_t seq = 0;
    int64_t ts_ms = 0;
    std::string level;
    std::string tag;
    std::string msg;
};

inline bool contains_sensitive_token(const std::string& line) {
    std::string lower = line;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    for (const char* secret : {
             "password", "passwd", "auth-user-pass", "-----", "<ca>",
             "<cert>", "<key>", "<tls", "private", "username",
             "session-id", "token"
         }) {
        if (lower.find(secret) != std::string::npos) return true;
    }
    return false;
}

class LogRing {
public:
    static LogRing& instance() {
        static LogRing inst;
        return inst;
    }

    void set_console_echo(bool enabled) {
        std::lock_guard lock(mu_);
        console_echo_ = enabled;
    }

    void enable_file_logging(const std::string& path = {}) {
        std::lock_guard lock(mu_);
        if (!path.empty()) {
            log_path_ = path;
        } else {
            log_path_ = default_log_path();
        }
        open_log_file_locked();
    }

    std::string log_path() const {
        std::lock_guard lock(mu_);
        return log_path_;
    }

    void append(const std::string& tag, const std::string& msg, const std::string& level = "INFO") {
        std::string clean = msg;
        while (!clean.empty() && (clean.back() == '\n' || clean.back() == '\r')) {
            clean.pop_back();
        }
        if (clean.empty() || contains_sensitive_token(clean)) return;
        if (clean.size() > 512) clean.resize(512);

        const auto now = std::chrono::system_clock::now();
        const int64_t now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
            now.time_since_epoch()).count();

        std::lock_guard lock(mu_);
        const int64_t seq = ++next_seq_;
        entries_.push_back(LogEntry{seq, now_ms, level, tag, clean});
        while (entries_.size() > kMaxEntries) {
            entries_.pop_front();
        }
        if (console_echo_) {
            std::cerr << "[" << level << "][" << tag << "] " << clean << '\n';
        }
        if (log_file_.is_open()) {
            std::time_t tt = std::chrono::system_clock::to_time_t(now);
            std::tm tm_buf{};
#ifdef _WIN32
            localtime_s(&tm_buf, &tt);
#else
            localtime_r(&tt, &tm_buf);
#endif
            char ts[32]{};
            std::strftime(ts, sizeof(ts), "%Y-%m-%d %H:%M:%S", &tm_buf);
            log_file_ << ts << " [" << level << "][" << tag << "] " << clean << '\n';
            log_file_.flush();
            if (log_file_.tellp() > kMaxLogFileBytes) {
                rotate_log_file_locked();
            }
        }
    }

    std::vector<LogEntry> query(int64_t since_seq, size_t limit, int64_t& out_next_seq) const {
        std::lock_guard lock(mu_);
        out_next_seq = next_seq_;
        std::vector<LogEntry> out;
        if (limit == 0) limit = 100;
        for (const auto& e : entries_) {
            if (e.seq > since_seq) {
                out.push_back(e);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

private:
    static constexpr size_t kMaxEntries = 1000;
    static constexpr std::streamoff kMaxLogFileBytes = 2 * 1024 * 1024;
    mutable std::mutex mu_;
    std::deque<LogEntry> entries_;
    int64_t next_seq_ = 0;
    bool console_echo_ = false;
    std::string log_path_;
    std::ofstream log_file_;

    static std::string default_log_path() {
#ifdef _WIN32
        char buf[MAX_PATH]{};
        DWORD len = GetEnvironmentVariableA("ProgramData", buf, MAX_PATH);
        std::filesystem::path base = (len > 0 && len < MAX_PATH)
            ? std::filesystem::path(buf)
            : std::filesystem::path("C:\\ProgramData");
        return (base / "QobearVPN" / "daemon.log").string();
#else
        return "/var/log/qobear-daemon.log";
#endif
    }

    void open_log_file_locked() {
        if (log_path_.empty()) return;
        std::error_code ec;
        std::filesystem::path p(log_path_);
        if (p.has_parent_path()) {
            std::filesystem::create_directories(p.parent_path(), ec);
        }
        log_file_.close();
        log_file_.open(p, std::ios::app);
    }

    void rotate_log_file_locked() {
        log_file_.close();
        std::error_code ec;
        std::filesystem::path p(log_path_);
        std::filesystem::path backup(log_path_ + ".1");
        std::filesystem::remove(backup, ec);
        std::filesystem::rename(p, backup, ec);
        log_file_.open(p, std::ios::app);
    }
};

}  // namespace qobear
