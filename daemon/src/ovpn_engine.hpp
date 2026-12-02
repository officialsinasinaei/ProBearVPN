#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "split_relay.hpp"

namespace qobear {

struct ConnectRequest {
    std::string config;
    std::string username;
    std::string password;
    std::string region = "iran";
    std::string profile_id;
    bool dpi_bypass = true;
    bool lan_bypass = true;
    bool ipv6_block = true;
    bool dns_leak_protection = true;
    bool auto_reconnect = true;
    std::vector<std::string> dns;
    std::string assets_dir;
    std::vector<std::string> hosts;
};

struct TunnelStatus {
    std::string state = "DISCONNECTED";
    std::string server_ip;
    std::string tun_ip;
    std::string region;
    std::string profile_id;
    bool dpi_bypass = false;
    std::string error;
};

struct TunnelStats {
    int64_t bytes_in = 0;
    int64_t bytes_out = 0;
    int64_t uptime_ms = 0;
};

class OvpnEngine {
public:
    OvpnEngine();
    ~OvpnEngine();

    OvpnEngine(const OvpnEngine&) = delete;
    OvpnEngine& operator=(const OvpnEngine&) = delete;

    bool start_connect(const ConnectRequest& req, std::string& err_out);
    void request_disconnect();  // Non-blocking (<5ms) for IPC callers.
    void disconnect();          // Blocking: waits for worker thread & cleanup.

    TunnelStatus status() const;
    TunnelStats stats() const;

    // Evaluates an .ovpn profile without establishing a tunnel (used for validation & smoke tests).
    static bool eval_config_only(
        const std::string& config_content,
        std::string& out_remote_host,
        int& out_remote_port,
        std::string& out_remote_proto,
        std::string& out_err);

    // Extracts all `remote <host> [<port>]` directives, prioritizing port 443 -> 8443 -> 7770 -> others.
    static std::vector<RemoteEndpoint> extract_remotes(const std::string& config_content);

    // Appends `+b:0` to Proton OpenVPN usernames if not already present (for entry/exit circuit pinning).
    static std::string normalize_username(const std::string& config_content, const std::string& username);

private:
    class ClientImpl;

    mutable std::mutex control_mu_;
    mutable std::mutex mu_;
    TunnelStatus status_;
    std::atomic<int64_t> bytes_in_{0};
    std::atomic<int64_t> bytes_out_{0};
    std::atomic<int64_t> connected_since_ms_{0};

    std::shared_ptr<ClientImpl> active_client_;
    std::unique_ptr<SplitBypassRelay> active_relay_;
    std::thread worker_thread_;
    std::atomic<bool> stopping_{false};
    std::atomic<bool> should_stay_connected_{false};
    std::atomic<bool> current_ipv6_block_{true};

    void stop_and_join_locked(std::unique_lock<std::mutex>& lock);
    void set_state(const std::string& state, const std::string& error = {});
};

}  // namespace qobear
