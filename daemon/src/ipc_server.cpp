#include "ipc_server.hpp"
#include "json_mini.hpp"
#include "log_ring.hpp"

#include <sstream>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <sddl.h>
#else
#include <cerrno>
#include <cstring>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
#endif

namespace qobear {

namespace {

std::string platform_name() {
#ifdef _WIN32
    return "windows";
#elif defined(__APPLE__)
    return "macos";
#else
    return "linux";
#endif
}

#ifdef _WIN32
std::wstring utf8_to_wide(const std::string& s) {
    if (s.empty()) return {};
    int len = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (len <= 0) return {};
    std::wstring out(static_cast<size_t>(len), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), len);
    return out;
}

void serve_pipe_client(HANDLE pipe, IpcServer* server) {
    std::string buffer;
    char chunk[4096];
    DWORD bytes_read = 0;

    while (server->is_running()) {
        BOOL ok = ReadFile(pipe, chunk, sizeof(chunk), &bytes_read, nullptr);
        if (!ok || bytes_read == 0) break;
        buffer.append(chunk, bytes_read);

        size_t nl = std::string::npos;
        while ((nl = buffer.find('\n')) != std::string::npos) {
            std::string line = buffer.substr(0, nl);
            buffer.erase(0, nl + 1);
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty()) continue;

            std::string resp = server->handle_line(line) + "\n";
            DWORD written = 0;
            if (!WriteFile(pipe, resp.data(), static_cast<DWORD>(resp.size()), &written, nullptr)) {
                FlushFileBuffers(pipe);
                DisconnectNamedPipe(pipe);
                CloseHandle(pipe);
                return;
            }
        }
    }

    FlushFileBuffers(pipe);
    DisconnectNamedPipe(pipe);
    CloseHandle(pipe);
}
#else
void serve_unix_client(int fd, IpcServer* server) {
    std::string buffer;
    char chunk[4096];

    while (server->is_running()) {
        ssize_t n = ::recv(fd, chunk, sizeof(chunk), 0);
        if (n <= 0) break;
        buffer.append(chunk, static_cast<size_t>(n));

        size_t nl = std::string::npos;
        while ((nl = buffer.find('\n')) != std::string::npos) {
            std::string line = buffer.substr(0, nl);
            buffer.erase(0, nl + 1);
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty()) continue;

            std::string resp = server->handle_line(line) + "\n";
            size_t sent = 0;
            while (sent < resp.size()) {
                ssize_t w = ::send(fd, resp.data() + sent, resp.size() - sent, 0);
                if (w <= 0) {
                    ::close(fd);
                    return;
                }
                sent += static_cast<size_t>(w);
            }
        }
    }
    ::close(fd);
}
#endif

}  // namespace

IpcServer::IpcServer(OvpnEngine& engine, std::string endpoint)
    : engine_(engine), endpoint_(std::move(endpoint)) {}

IpcServer::~IpcServer() {
    stop();
}

std::string IpcServer::handle_line(const std::string& line) {
    json::Object resp;
    std::string req_id;

    try {
        json::Value req = json::parse(line);
        if (!req.is_object()) {
            resp["ok"] = false;
            resp["error"] = "Request must be a JSON object";
            return json::dump(json::Value(std::move(resp)));
        }

        if (auto* id_val = req.get("id")) {
            if (id_val->is_string()) {
                req_id = id_val->as_string();
                resp["id"] = req_id;
            } else if (id_val->is_int()) {
                resp["id"] = id_val->as_int();
            }
        }

        std::string cmd = req.get_string("cmd");
        if (cmd == "ping") {
            resp["ok"] = true;
            resp["version"] = "1.0.0";
            resp["platform"] = platform_name();
        } else if (cmd == "eval") {
            std::string config = req.get_string("config");
            std::string host, proto, err;
            int port = 0;
            if (OvpnEngine::eval_config_only(config, host, port, proto, err)) {
                resp["ok"] = true;
                resp["remote_host"] = host;
                resp["remote_port"] = port;
                resp["remote_proto"] = proto;
            } else {
                resp["ok"] = false;
                resp["error"] = err;
            }
        } else if (cmd == "connect") {
            ConnectRequest creq;
            creq.config = req.get_string("config");
            creq.username = req.get_string("username");
            creq.password = req.get_string("password");
            creq.region = req.get_string("region", "iran");
            creq.profile_id = req.get_string("profile_id");
            creq.dpi_bypass = req.get_bool("dpi_bypass", true);
            creq.lan_bypass = req.get_bool("lan_bypass", true);
            creq.ipv6_block = req.get_bool("ipv6_block", true);
            creq.dns_leak_protection = req.get_bool("dns_leak_protection", true);
            creq.auto_reconnect = req.get_bool("auto_reconnect", true);
            creq.assets_dir = req.get_string("assets_dir");

            if (auto* dns_val = req.get("dns"); dns_val && dns_val->is_array()) {
                for (const auto& item : dns_val->as_array()) {
                    if (item.is_string()) creq.dns.push_back(item.as_string());
                }
            }
            if (auto* hosts_val = req.get("hosts"); hosts_val && hosts_val->is_array()) {
                for (const auto& item : hosts_val->as_array()) {
                    if (item.is_string()) creq.hosts.push_back(item.as_string());
                }
            }

            std::string err;
            if (engine_.start_connect(creq, err)) {
                resp["ok"] = true;
                resp["state"] = "CONNECTING";
            } else {
                resp["ok"] = false;
                resp["error"] = err;
            }
        } else if (cmd == "disconnect") {
            engine_.request_disconnect();
            resp["ok"] = true;
            resp["state"] = engine_.status().state;
        } else if (cmd == "status") {
            TunnelStatus st = engine_.status();
            resp["ok"] = true;
            resp["state"] = st.state;
            resp["server_ip"] = st.server_ip;
            resp["tun_ip"] = st.tun_ip;
            resp["region"] = st.region;
            resp["profile_id"] = st.profile_id;
            resp["dpi_bypass"] = st.dpi_bypass;
            resp["error"] = st.error;
        } else if (cmd == "stats") {
            TunnelStats st = engine_.stats();
            resp["ok"] = true;
            resp["bytes_in"] = st.bytes_in;
            resp["bytes_out"] = st.bytes_out;
            resp["uptime_ms"] = st.uptime_ms;
        } else if (cmd == "logs") {
            int64_t since = req.get_int("since", 0);
            int64_t limit = req.get_int("limit", 100);
            if (limit <= 0) limit = 100;
            if (limit > 500) limit = 500;
            int64_t next_seq = 0;
            auto entries = LogRing::instance().query(since, static_cast<size_t>(limit), next_seq);
            json::Array arr;
            arr.reserve(entries.size());
            for (const auto& e : entries) {
                json::Object item;
                item["seq"] = e.seq;
                item["ts_ms"] = e.ts_ms;
                item["level"] = e.level;
                item["tag"] = e.tag;
                item["msg"] = e.msg;
                arr.push_back(json::Value(std::move(item)));
            }
            resp["ok"] = true;
            resp["next_seq"] = next_seq;
            resp["entries"] = std::move(arr);
        } else {
            resp["ok"] = false;
            resp["error"] = "Unknown command: " + cmd;
        }
    } catch (const std::exception& e) {
        resp["ok"] = false;
        resp["error"] = std::string("Invalid JSON: ") + e.what();
    } catch (...) {
        resp["ok"] = false;
        resp["error"] = "Internal IPC error";
    }

    return json::dump(json::Value(std::move(resp)));
}

bool IpcServer::start() {
    if (running_.load()) return true;

#ifndef _WIN32
    ::unlink(endpoint_.c_str());
    int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        LogRing::instance().append("IPC", "Failed to create Unix socket", "ERROR");
        return false;
    }
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    if (endpoint_.size() >= sizeof(addr.sun_path)) {
        ::close(fd);
        return false;
    }
    std::strncpy(addr.sun_path, endpoint_.c_str(), sizeof(addr.sun_path) - 1);
    if (::bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
        ::listen(fd, 8) != 0) {
        LogRing::instance().append("IPC", "Failed to bind/listen Unix socket: " + endpoint_, "ERROR");
        ::close(fd);
        return false;
    }
    ::chmod(endpoint_.c_str(), 0666);
    listen_fd_ = fd;
#endif

    running_.store(true);
    accept_thread_ = std::thread([this]() { accept_loop(); });
    LogRing::instance().append("IPC", "Listening on " + endpoint_);
    return true;
}

void IpcServer::stop() {
    bool expected = true;
    if (!running_.compare_exchange_strong(expected, false)) {
        return;
    }

#ifdef _WIN32
    // Unblock ConnectNamedPipe by opening a dummy connection to the pipe.
    std::wstring wpath = utf8_to_wide(endpoint_);
    HANDLE wake = CreateFileW(wpath.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, 0, nullptr);
    if (wake != INVALID_HANDLE_VALUE) {
        CloseHandle(wake);
    }
#else
    if (listen_fd_ >= 0) {
        ::shutdown(listen_fd_, SHUT_RDWR);
        ::close(listen_fd_);
        listen_fd_ = -1;
    }
    ::unlink(endpoint_.c_str());
#endif

    if (accept_thread_.joinable()) {
        accept_thread_.join();
    }
}

void IpcServer::accept_loop() {
#ifdef _WIN32
    std::wstring wpath = utf8_to_wide(endpoint_);
    // Allow LocalSystem (SY), Built-in Admins (BA), and Authenticated Users (AU) to connect.
    PSECURITY_DESCRIPTOR sd = nullptr;
    SECURITY_ATTRIBUTES sa{};
    sa.nLength = sizeof(sa);
    sa.bInheritHandle = FALSE;
    if (ConvertStringSecurityDescriptorToSecurityDescriptorW(
            L"D:(A;;GA;;;SY)(A;;GA;;;BA)(A;;GRGW;;;AU)",
            SDDL_REVISION_1, &sd, nullptr)) {
        sa.lpSecurityDescriptor = sd;
    }

    while (running_.load()) {
        HANDLE pipe = CreateNamedPipeW(
            wpath.c_str(),
            PIPE_ACCESS_DUPLEX,
            PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT,
            PIPE_UNLIMITED_INSTANCES,
            65536,
            65536,
            0,
            sd ? &sa : nullptr);

        if (pipe == INVALID_HANDLE_VALUE) {
            LogRing::instance().append("IPC", "CreateNamedPipeW failed", "ERROR");
            break;
        }

        BOOL connected = ConnectNamedPipe(pipe, nullptr)
            ? TRUE
            : (GetLastError() == ERROR_PIPE_CONNECTED);

        if (!running_.load()) {
            CloseHandle(pipe);
            break;
        }
        if (connected) {
            try {
                std::thread([pipe, this]() {
                    try {
                        serve_pipe_client(pipe, this);
                    } catch (...) {
                        CloseHandle(pipe);
                    }
                }).detach();
            } catch (...) {
                CloseHandle(pipe);
            }
        } else {
            CloseHandle(pipe);
        }
    }

    if (sd) LocalFree(sd);
#else
    while (running_.load()) {
        int fd = listen_fd_;
        if (fd < 0) break;
        pollfd pfd{fd, POLLIN, 0};
        int pr = ::poll(&pfd, 1, 150);
        if (pr == 0 || (pr < 0 && errno == EINTR)) {
            continue;
        }
        if (pr < 0) break;
        int client = ::accept(fd, nullptr, nullptr);
        if (client < 0) {
            if (!running_.load()) break;
            continue;
        }
        std::thread([client, this]() { serve_unix_client(client, this); }).detach();
    }
#endif
}

}  // namespace qobear
