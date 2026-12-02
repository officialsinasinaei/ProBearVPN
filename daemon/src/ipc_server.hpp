#pragma once

#include "ovpn_engine.hpp"

#include <atomic>
#include <string>
#include <thread>

namespace qobear {

class IpcServer {
public:
#ifdef _WIN32
    static constexpr const char* kDefaultEndpoint = R"(\\.\pipe\qobear-vpn)";
#else
    static constexpr const char* kDefaultEndpoint = "/var/run/qobear.sock";
#endif

    explicit IpcServer(OvpnEngine& engine, std::string endpoint = kDefaultEndpoint);
    ~IpcServer();

    IpcServer(const IpcServer&) = delete;
    IpcServer& operator=(const IpcServer&) = delete;

    bool start();
    void stop();
    bool is_running() const { return running_.load(); }
    const std::string& endpoint() const { return endpoint_; }

    // Exposed for unit/smoke testing of JSON-RPC command dispatch.
    std::string handle_line(const std::string& line);

private:
    OvpnEngine& engine_;
    std::string endpoint_;
    std::atomic<bool> running_{false};
    std::thread accept_thread_;

#ifndef _WIN32
    int listen_fd_ = -1;
#endif

    void accept_loop();
};

}  // namespace qobear
