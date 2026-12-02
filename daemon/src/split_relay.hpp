#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <unordered_set>
#include <vector>

namespace qobear {

struct RelayProfile {
    int split_bytes = 6 * 1024;
    int min_piece = 3;
    int max_piece = 29;
    int pause_min_ms = 2;
    int pause_spread_ms = 6;
    int clamp_window = 1024;
    int64_t unclamp_bytes = 12 * 1024;
    int64_t unclamp_ms = 20000;

    static std::optional<RelayProfile> for_region(const std::string& region_id, bool dpi_bypass_enabled);
};

struct RemoteEndpoint {
    std::string host;
    uint16_t port = 443;

    bool operator==(const RemoteEndpoint& other) const = default;
};

class SplitBypassRelay {
public:
    SplitBypassRelay(std::vector<std::string> hosts, uint16_t port, RelayProfile profile);
    SplitBypassRelay(std::vector<RemoteEndpoint> endpoints, RelayProfile profile);
    ~SplitBypassRelay();

    SplitBypassRelay(const SplitBypassRelay&) = delete;
    SplitBypassRelay& operator=(const SplitBypassRelay&) = delete;

    bool start();
    void signal_stop();  // Non-blocking: closes sockets to unblock threads immediately.
    void close();        // Blocking: signal_stop() + joins accept thread and workers.

    uint16_t local_port() const { return local_port_; }
    bool is_running() const { return !closed_.load(); }

private:
#ifdef _WIN32
    using SocketHandle = uintptr_t;
    static constexpr SocketHandle kInvalidSocket = static_cast<SocketHandle>(~uintptr_t(0));
#else
    using SocketHandle = int;
    static constexpr SocketHandle kInvalidSocket = -1;
#endif

    struct Trace {
        std::atomic<int64_t> up_bytes{0};
        std::atomic<int64_t> down_bytes{0};
    };

    std::vector<RemoteEndpoint> endpoints_;
    RelayProfile profile_;

    SocketHandle listen_sock_ = kInvalidSocket;
    uint16_t local_port_ = 0;

    std::atomic<bool> closed_{true};
    std::atomic<int> active_clients_{0};

    std::mutex index_mu_;
    size_t next_index_ = 0;

    std::mutex sockets_mu_;
    std::unordered_set<SocketHandle> open_sockets_;

    std::mutex workers_mu_;
    std::condition_variable workers_cv_;
    int active_workers_ = 0;

    std::thread accept_thread_;
    std::atomic<bool> logged_clamp_warning_{false};

    bool register_socket(SocketHandle s);
    void release_socket(SocketHandle s);
    static void close_socket_raw(SocketHandle s);

    void accept_loop();
    void serve_client(SocketHandle client);
    SocketHandle connect_upstream(RemoteEndpoint& out_ep);
    void skip_endpoint(const RemoteEndpoint& ep);

    void forward_split(SocketHandle client, SocketHandle upstream, Trace& trace);
    void pump_downstream(SocketHandle upstream, SocketHandle client, Trace& trace);
    bool clamp_window(SocketHandle s, int bytes);
};

}  // namespace qobear
