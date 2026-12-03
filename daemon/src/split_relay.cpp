#include "split_relay.hpp"
#include "log_ring.hpp"

#include <algorithm>
#include <chrono>
#include <cctype>
#include <cstring>
#include <random>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <mstcpip.h>
#else
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#endif

namespace qobear {

namespace {

constexpr int kMaxConcurrentClients = 4;
constexpr int kConnectMs = 8000;
constexpr int kFailoverConnectMs = 4000;
constexpr int64_t kHandshakeBytes = 2048;
constexpr int kOpenWindow = 16 * 1024 * 1024;

void set_tcp_nodelay(
#ifdef _WIN32
    SOCKET s
#else
    int s
#endif
) {
    int one = 1;
    setsockopt(s, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&one), sizeof(one));
}

void enable_tcp_keepalive(
#ifdef _WIN32
    SOCKET s
#else
    int s
#endif
) {
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_KEEPALIVE, reinterpret_cast<const char*>(&one), sizeof(one));
#ifdef _WIN32
    tcp_keepalive ka{};
    ka.onoff = 1;
    ka.keepalivetime = 20000;     // 20s idle before first probe
    ka.keepaliveinterval = 10000; // 10s between probes
    DWORD bytes = 0;
    WSAIoctl(s, SIO_KEEPALIVE_VALS, &ka, sizeof(ka), nullptr, 0, &bytes, nullptr, nullptr);
#elif defined(__APPLE__)
    int idle = 20;
    int intvl = 10;
    int cnt = 3;
    setsockopt(s, IPPROTO_TCP, TCP_KEEPALIVE, &idle, sizeof(idle));
    setsockopt(s, IPPROTO_TCP, TCP_KEEPINTVL, &intvl, sizeof(intvl));
    setsockopt(s, IPPROTO_TCP, TCP_KEEPCNT, &cnt, sizeof(cnt));
#elif defined(__linux__)
    int idle = 20;
    int intvl = 10;
    int cnt = 3;
    setsockopt(s, IPPROTO_TCP, TCP_KEEPIDLE, &idle, sizeof(idle));
    setsockopt(s, IPPROTO_TCP, TCP_KEEPINTVL, &intvl, sizeof(intvl));
    setsockopt(s, IPPROTO_TCP, TCP_KEEPCNT, &cnt, sizeof(cnt));
#endif
}

bool set_nonblocking(
#ifdef _WIN32
    SOCKET s,
#else
    int s,
#endif
    bool nb) {
#ifdef _WIN32
    u_long mode = nb ? 1 : 0;
    return ioctlsocket(s, FIONBIO, &mode) == 0;
#else
    int flags = fcntl(s, F_GETFL, 0);
    if (flags < 0) return false;
    return fcntl(s, F_SETFL, nb ? (flags | O_NONBLOCK) : (flags & ~O_NONBLOCK)) == 0;
#endif
}

bool send_all(
#ifdef _WIN32
    SOCKET s,
#else
    int s,
#endif
    const char* data,
    size_t len) {
    size_t sent = 0;
    while (sent < len) {
        int n = static_cast<int>(send(s, data + sent, static_cast<int>(len - sent), 0));
        if (n < 0) {
#ifndef _WIN32
            if (errno == EINTR) continue;
#endif
            return false;
        }
        if (n == 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

void shutdown_write(
#ifdef _WIN32
    SOCKET s
#else
    int s
#endif
) {
#ifdef _WIN32
    shutdown(s, SD_SEND);
#else
    shutdown(s, SHUT_WR);
#endif
}

}  // namespace

std::optional<RelayProfile> RelayProfile::for_region(const std::string& region_id, bool dpi_bypass_enabled) {
    if (!dpi_bypass_enabled) return std::nullopt;
    std::string lower = region_id;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    if (lower == "iran" || lower == "ir") {
        return RelayProfile{6 * 1024, 3, 29, 2, 6, 1024, 12 * 1024, 20000};
    }
    if (lower == "russia" || lower == "ru") {
        return RelayProfile{6 * 1024, 4, 32, 2, 6, 1024, 12 * 1024, 20000};
    }
    // China & Global (when dpi_bypass_enabled) use China's aggressive split profile.
    return RelayProfile{8 * 1024, 2, 19, 3, 9, 768, 16 * 1024, 22000};
}

SplitBypassRelay::SplitBypassRelay(std::vector<std::string> hosts, uint16_t port, RelayProfile profile)
    : profile_(profile) {
    endpoints_.reserve(hosts.size());
    for (auto& h : hosts) {
        endpoints_.push_back(RemoteEndpoint{std::move(h), port});
    }
}

SplitBypassRelay::SplitBypassRelay(std::vector<RemoteEndpoint> endpoints, RelayProfile profile)
    : endpoints_(std::move(endpoints)), profile_(profile) {}

SplitBypassRelay::~SplitBypassRelay() {
    close();
}

void SplitBypassRelay::close_socket_raw(SocketHandle s) {
    if (s == kInvalidSocket) return;
#ifdef _WIN32
    closesocket(static_cast<SOCKET>(s));
#else
    ::shutdown(s, SHUT_RDWR);
    ::close(s);
#endif
}

bool SplitBypassRelay::register_socket(SocketHandle s) {
    std::lock_guard lock(sockets_mu_);
    if (closed_.load()) {
        close_socket_raw(s);
        return false;
    }
    open_sockets_.insert(s);
    return true;
}

void SplitBypassRelay::release_socket(SocketHandle s) {
    if (s == kInvalidSocket) return;
    {
        std::lock_guard lock(sockets_mu_);
        open_sockets_.erase(s);
    }
    close_socket_raw(s);
}

bool SplitBypassRelay::start() {
    if (endpoints_.empty()) return false;
    for (const auto& ep : endpoints_) {
        if (ep.host.empty() || ep.port == 0) return false;
    }

#ifdef _WIN32
    SOCKET raw = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (raw == INVALID_SOCKET) return false;
#else
    int raw = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (raw < 0) return false;
#endif
    int reuse = 1;
    setsockopt(raw, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;

    if (::bind(raw, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) != 0 ||
        ::listen(raw, 8) != 0) {
        close_socket_raw(static_cast<SocketHandle>(raw));
        return false;
    }

    sockaddr_in bound{};
    socklen_t len = sizeof(bound);
    if (getsockname(raw, reinterpret_cast<sockaddr*>(&bound), &len) != 0) {
        close_socket_raw(static_cast<SocketHandle>(raw));
        return false;
    }

    listen_sock_ = static_cast<SocketHandle>(raw);
    local_port_ = ntohs(bound.sin_port);
    closed_.store(false);

    accept_thread_ = std::thread([this]() { accept_loop(); });
    LogRing::instance().append("SplitRelay", "Listening on 127.0.0.1:" + std::to_string(local_port_));
    return true;
}

void SplitBypassRelay::signal_stop() {
    bool expected = false;
    if (!closed_.compare_exchange_strong(expected, true)) {
        return;
    }

    SocketHandle ls = listen_sock_;
    listen_sock_ = kInvalidSocket;
    close_socket_raw(ls);

    {
        std::lock_guard lock(sockets_mu_);
        for (SocketHandle s : open_sockets_) {
            close_socket_raw(s);
        }
        open_sockets_.clear();
    }
}

void SplitBypassRelay::close() {
    signal_stop();

    if (accept_thread_.joinable()) {
        accept_thread_.join();
    }

    std::unique_lock<std::mutex> wlock(workers_mu_);
    workers_cv_.wait_for(wlock, std::chrono::seconds(3), [this]() {
        return active_workers_ == 0;
    });
}

void SplitBypassRelay::accept_loop() {
    while (!closed_.load()) {
        sockaddr_in peer{};
        socklen_t peer_len = sizeof(peer);
#ifdef _WIN32
        SOCKET client = accept(static_cast<SOCKET>(listen_sock_), reinterpret_cast<sockaddr*>(&peer), &peer_len);
        if (client == INVALID_SOCKET) {
            if (!closed_.load()) {
                LogRing::instance().append("SplitRelay", "Relay accept halted", "ERROR");
            }
            break;
        }
#else
        int ls = listen_sock_;
        if (ls < 0) break;
        pollfd pfd{ls, POLLIN, 0};
        int pr = ::poll(&pfd, 1, 150);
        if (pr == 0 || (pr < 0 && errno == EINTR)) {
            continue;
        }
        if (pr < 0) {
            if (!closed_.load()) {
                LogRing::instance().append("SplitRelay", "Relay poll halted", "ERROR");
            }
            break;
        }
        int client = ::accept(ls, reinterpret_cast<sockaddr*>(&peer), &peer_len);
        if (client < 0) {
            if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
            if (!closed_.load()) {
                LogRing::instance().append("SplitRelay", "Relay accept halted", "ERROR");
            }
            break;
        }
#endif
        int cur = active_clients_.load();
        if (cur >= kMaxConcurrentClients) {
            close_socket_raw(static_cast<SocketHandle>(client));
            continue;
        }
        active_clients_.fetch_add(1);
        {
            std::lock_guard wlock(workers_mu_);
            ++active_workers_;
        }
        try {
            std::thread([this, c = static_cast<SocketHandle>(client)]() {
                try {
                    serve_client(c);
                } catch (...) {
                }
                active_clients_.fetch_sub(1);
                {
                    std::lock_guard wlock(workers_mu_);
                    --active_workers_;
                }
                workers_cv_.notify_all();
            }).detach();
        } catch (...) {
            close_socket_raw(static_cast<SocketHandle>(client));
            active_clients_.fetch_sub(1);
            {
                std::lock_guard wlock(workers_mu_);
                --active_workers_;
            }
            workers_cv_.notify_all();
        }
    }
}

SplitBypassRelay::SocketHandle SplitBypassRelay::connect_upstream(RemoteEndpoint& out_ep) {
    size_t start = 0;
    {
        std::lock_guard lock(index_mu_);
        start = next_index_;
    }

    const int timeout_ms = (endpoints_.size() > 1) ? kFailoverConnectMs : kConnectMs;

    for (size_t i = 0; i < endpoints_.size(); ++i) {
        if (closed_.load()) break;
        const size_t idx = (start + i) % endpoints_.size();
        const RemoteEndpoint& ep = endpoints_[idx];
        const std::string port_str = std::to_string(ep.port);

        addrinfo hints{};
        hints.ai_family = AF_UNSPEC;
        hints.ai_socktype = SOCK_STREAM;
        hints.ai_protocol = IPPROTO_TCP;

        addrinfo* res = nullptr;
        if (getaddrinfo(ep.host.c_str(), port_str.c_str(), &hints, &res) != 0 || !res) {
            continue;
        }

        SocketHandle connected = kInvalidSocket;
        for (addrinfo* p = res; p != nullptr; p = p->ai_next) {
            if (closed_.load()) break;
#ifdef _WIN32
            SOCKET raw = socket(p->ai_family, p->ai_socktype, p->ai_protocol);
            if (raw == INVALID_SOCKET) continue;
#else
            int raw = ::socket(p->ai_family, p->ai_socktype, p->ai_protocol);
            if (raw < 0) continue;
#endif
            SocketHandle sh = static_cast<SocketHandle>(raw);
            if (!register_socket(sh)) {
                break;
            }
            set_tcp_nodelay(raw);
            set_nonblocking(raw, true);

            int rc = ::connect(raw, p->ai_addr, static_cast<int>(p->ai_addrlen));
            bool ok = (rc == 0);
            if (!ok) {
#ifdef _WIN32
                int err = WSAGetLastError();
                if (err == WSAEWOULDBLOCK || err == WSAEINPROGRESS) {
                    WSAPOLLFD pfd{};
                    pfd.fd = raw;
                    pfd.events = POLLOUT;
                    if (WSAPoll(&pfd, 1, timeout_ms) > 0 && (pfd.revents & POLLOUT)) {
                        int so_err = 0;
                        int optlen = sizeof(so_err);
                        if (getsockopt(raw, SOL_SOCKET, SO_ERROR, reinterpret_cast<char*>(&so_err), &optlen) == 0 && so_err == 0) {
                            ok = true;
                        }
                    }
                }
#else
                if (errno == EINPROGRESS) {
                    pollfd pfd{};
                    pfd.fd = raw;
                    pfd.events = POLLOUT;
                    if (::poll(&pfd, 1, timeout_ms) > 0 && (pfd.revents & POLLOUT)) {
                        int so_err = 0;
                        socklen_t optlen = sizeof(so_err);
                        if (getsockopt(raw, SOL_SOCKET, SO_ERROR, &so_err, &optlen) == 0 && so_err == 0) {
                            ok = true;
                        }
                    }
                }
#endif
            }

            if (ok) {
                set_nonblocking(raw, false);
                enable_tcp_keepalive(raw);
                connected = sh;
                break;
            }
            release_socket(sh);
        }
        freeaddrinfo(res);

        if (connected != kInvalidSocket) {
            {
                std::lock_guard lock(index_mu_);
                next_index_ = idx;
            }
            out_ep = ep;
            return connected;
        }
    }
    return kInvalidSocket;
}

void SplitBypassRelay::skip_endpoint(const RemoteEndpoint& ep) {
    std::lock_guard lock(index_mu_);
    if (endpoints_.size() > 1 && endpoints_[next_index_] == ep) {
        next_index_ = (next_index_ + 1) % endpoints_.size();
        LogRing::instance().append(
            "SplitRelay",
            "No handshake reply from " + ep.host + ":" + std::to_string(ep.port) +
            ", rotating to " + endpoints_[next_index_].host + ":" + std::to_string(endpoints_[next_index_].port));
    }
}

void SplitBypassRelay::serve_client(SocketHandle client) {
    if (!register_socket(client)) return;
#ifdef _WIN32
    set_tcp_nodelay(static_cast<SOCKET>(client));
#else
    set_tcp_nodelay(client);
#endif

    RemoteEndpoint ep;
    SocketHandle upstream = connect_upstream(ep);
    if (upstream == kInvalidSocket) {
        if (!closed_.load()) {
            LogRing::instance().append("SplitRelay", "Relay upstream unavailable", "ERROR");
        }
        release_socket(client);
        return;
    }

    LogRing::instance().append("SplitRelay", "Relay connected -> " + ep.host + ":" + std::to_string(ep.port));

    auto trace = std::make_shared<Trace>();
    const bool clamped = clamp_window(upstream, profile_.clamp_window);
    std::thread unclamp_thread;
    if (clamped) {
        auto t0 = std::chrono::steady_clock::now();
        unclamp_thread = std::thread([this, upstream, trace, t0]() {
            while (!closed_.load() && trace->down_bytes.load() < profile_.unclamp_bytes) {
                auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                    std::chrono::steady_clock::now() - t0).count();
                if (elapsed >= profile_.unclamp_ms) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(100));
            }
            if (!closed_.load()) {
                clamp_window(upstream, kOpenWindow);
            }
        });
    }

    std::thread down_thread([this, upstream, client, trace, ep]() {
        pump_downstream(upstream, client, *trace);
        if (trace->down_bytes.load() < kHandshakeBytes) {
            skip_endpoint(ep);
        }
#ifdef _WIN32
        shutdown_write(static_cast<SOCKET>(client));
#else
        shutdown_write(client);
#endif
    });

    forward_split(client, upstream, *trace);
    if (trace->down_bytes.load() < kHandshakeBytes) {
        skip_endpoint(ep);
    }
#ifdef _WIN32
    shutdown_write(static_cast<SOCKET>(upstream));
#else
    shutdown_write(upstream);
#endif

    if (down_thread.joinable()) down_thread.join();
    if (unclamp_thread.joinable()) unclamp_thread.join();

    release_socket(upstream);
    release_socket(client);
}

void SplitBypassRelay::forward_split(SocketHandle client, SocketHandle upstream, Trace& trace) {
    std::random_device rd;
    std::mt19937 rng(rd());
    char buf[16 * 1024];

    int budget = profile_.split_bytes;
    bool first = true;
    int len_prefix_remaining = 2;

    while (!closed_.load()) {
#ifdef _WIN32
        int n = recv(static_cast<SOCKET>(client), buf, sizeof(buf), 0);
#else
        int n = static_cast<int>(::recv(client, buf, sizeof(buf), 0));
        if (n < 0 && errno == EINTR) continue;
#endif
        if (n <= 0) return;
        trace.up_bytes.fetch_add(n);
        int offset = 0;

        // Send only the 2-byte OpenVPN-over-TCP length prefix intact, then fragment the
        // tls-crypt reset packet + TLS ClientHello payload to defeat Iran DPI inspection.
        if (len_prefix_remaining > 0) {
            int hdr = std::min(len_prefix_remaining, n);
            if (!send_all(upstream, buf, static_cast<size_t>(hdr))) return;
            len_prefix_remaining -= hdr;
            offset = hdr;
            if (offset >= n) continue;
        }

        if (budget <= 0) {
            if (!send_all(upstream, buf + offset, static_cast<size_t>(n - offset))) return;
            continue;
        }

        int spread = std::max(1, profile_.max_piece - profile_.min_piece + 1);
        std::uniform_int_distribution<int> piece_dist(0, spread - 1);
        int pause_spread = std::max(1, profile_.pause_spread_ms);
        std::uniform_int_distribution<int> pause_dist(0, pause_spread - 1);

        while (offset < n) {
            int piece_size = first ? 1 : (profile_.min_piece + piece_dist(rng));
            first = false;
            int end = std::min(n, offset + piece_size);
            if (!send_all(upstream, buf + offset, static_cast<size_t>(end - offset))) return;
            budget -= (end - offset);
            offset = end;
            if (budget <= 0) {
                if (offset < n) {
                    if (!send_all(upstream, buf + offset, static_cast<size_t>(n - offset))) return;
                }
                break;
            }
            if (offset < n) {
                int delay = profile_.pause_min_ms + pause_dist(rng);
                if (delay > 0) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(delay));
                }
            }
        }
    }
}

void SplitBypassRelay::pump_downstream(SocketHandle upstream, SocketHandle client, Trace& trace) {
    char buf[32 * 1024];
    while (!closed_.load()) {
#ifdef _WIN32
        int n = recv(static_cast<SOCKET>(upstream), buf, sizeof(buf), 0);
#else
        int n = static_cast<int>(::recv(upstream, buf, sizeof(buf), 0));
        if (n < 0 && errno == EINTR) continue;
#endif
        if (n <= 0) return;
        trace.down_bytes.fetch_add(n);
        if (!send_all(client, buf, static_cast<size_t>(n))) return;
    }
}

bool SplitBypassRelay::clamp_window(SocketHandle s, int bytes) {
#ifdef __linux__
    if (setsockopt(s, IPPROTO_TCP, TCP_WINDOW_CLAMP, &bytes, sizeof(bytes)) == 0) {
        return true;
    }
    bool expected = false;
    if (logged_clamp_warning_.compare_exchange_strong(expected, true)) {
        LogRing::instance().append("SplitRelay", "TCP window clamp unavailable on this platform");
    }
#else
    (void)s;
    (void)bytes;
#endif
    return false;
}

}  // namespace qobear
