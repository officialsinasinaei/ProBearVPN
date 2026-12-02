#include "ovpn_engine.hpp"
#include "geo_bypass.hpp"
#include "log_ring.hpp"
#include "wintun_client.hpp"

#include <openvpn/io/io.hpp>
#include <client/ovpncli.hpp>

#include <algorithm>
#include <cctype>
#include <chrono>
#include <sstream>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <netdb.h>
#include <sys/socket.h>
#endif

namespace qobear {

namespace api = openvpn::ClientAPI;

namespace {

int64_t now_epoch_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::system_clock::now().time_since_epoch()).count();
}

api::Config make_base_config(
    std::string content,
    bool dns_leak_protection,
    bool ipv6_block) {
    api::Config config;
    config.content = std::move(content);
    config.guiVersion = "QobearVPN 1.0";
    config.connTimeout = 40;
    config.clockTickMS = 1000;
    config.tunPersist = true;
    config.retryOnAuthFailed = false;
    config.compressionMode = "asym";
    config.disableClientCert = config.content.find("<cert>") == std::string::npos;
    config.wintun = true;
    config.allowLocalDnsResolvers = !dns_leak_protection;
    config.allowUnusedAddrFamilies = ipv6_block ? "no" : "yes";
    return config;
}

std::vector<std::string> resolve_ipv4(const std::string& host) {
    std::vector<std::string> ips;
    if (host.empty()) return ips;

    addrinfo hints{};
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;

    addrinfo* res = nullptr;
    if (getaddrinfo(host.c_str(), nullptr, &hints, &res) != 0 || !res) {
        return ips;
    }

    for (addrinfo* p = res; p != nullptr; p = p->ai_next) {
        if (p->ai_family == AF_INET) {
            auto* sin = reinterpret_cast<sockaddr_in*>(p->ai_addr);
            char buf[INET_ADDRSTRLEN]{};
            if (inet_ntop(AF_INET, &sin->sin_addr, buf, sizeof(buf))) {
                std::string ip(buf);
                if (std::find(ips.begin(), ips.end(), ip) == ips.end()) {
                    ips.push_back(std::move(ip));
                }
            }
        }
    }
    freeaddrinfo(res);
    return ips;
}

bool starts_with_ci(const std::string& line, const std::string& prefix) {
    if (line.size() < prefix.size()) return false;
    for (size_t i = 0; i < prefix.size(); ++i) {
        if (std::tolower(static_cast<unsigned char>(line[i])) !=
            std::tolower(static_cast<unsigned char>(prefix[i]))) {
            return false;
        }
    }
    return true;
}

std::string trim_left(const std::string& s) {
    size_t i = 0;
    while (i < s.size() && (s[i] == ' ' || s[i] == '\t')) ++i;
    return s.substr(i);
}

std::string build_effective_config(
    const ConnectRequest& req,
    uint16_t relay_port,
    const std::vector<std::string>& bypass_ips,
    const std::vector<CidrPrefix>& geo_exclusions) {
    std::istringstream in(req.config);
    std::ostringstream out;
    std::string line;
    bool in_block = false;
    bool has_keepalive = false;
    bool has_ping = false;
    bool has_ping_restart = false;
    bool has_block_outside_dns = false;

    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        std::string trimmed = trim_left(line);

        if (!trimmed.empty() && trimmed.front() == '<') {
            in_block = trimmed.find("</") != 0;
        }

        if (!in_block) {
            if (starts_with_ci(trimmed, "keepalive ")) has_keepalive = true;
            if (starts_with_ci(trimmed, "ping ")) has_ping = true;
            if (starts_with_ci(trimmed, "ping-restart ")) has_ping_restart = true;
            if (starts_with_ci(trimmed, "block-outside-dns")) has_block_outside_dns = true;
        }

        if (!in_block && relay_port > 0) {
            if (starts_with_ci(trimmed, "remote ") ||
                starts_with_ci(trimmed, "remote\t") ||
                starts_with_ci(trimmed, "proto ") ||
                starts_with_ci(trimmed, "proto\t") ||
                starts_with_ci(trimmed, "remote-random")) {
                continue;
            }
        }
        if (!in_block && !req.dns.empty() && starts_with_ci(trimmed, "dhcp-option DNS")) {
            continue;
        }
        out << line << '\n';
    }

    if (!has_keepalive && !has_ping && !has_ping_restart) {
        // Prevent ISP/NAT/DPI idle TCP teardowns (e.g., TunnelBear profiles have reneg-sec 0 and no keepalive).
        out << "keepalive 10 30\n";
    }

    if (relay_port > 0) {
        out << "proto tcp-client\n";
        out << "remote 127.0.0.1 " << relay_port << "\n";
        for (const auto& ip : bypass_ips) {
            // Ensure SplitBypassRelay upstream TCP sockets bypass the TUN adapter.
            out << "route " << ip << " 255.255.255.255 net_gateway\n";
        }
    }

    for (const auto& dns_ip : req.dns) {
        if (!dns_ip.empty()) {
            out << "dhcp-option DNS " << dns_ip << "\n";
        }
    }

#ifdef _WIN32
    if (req.dns_leak_protection && !has_block_outside_dns) {
        out << "block-outside-dns\n";
    }
#endif

    for (const auto& cidr : geo_exclusions) {
        out << "route " << cidr.format_ip() << ' ' << cidr.format_netmask() << " net_gateway\n";
    }

    return out.str();
}

}  // namespace

class OvpnEngine::ClientImpl final : public api::OpenVPNClient {
public:
    explicit ClientImpl(OvpnEngine* owner) : owner_(owner) {}

    std::atomic<bool> cancelled{false};

    bool tun_builder_new() override { return true; }
    int tun_builder_establish() override { return -1; }
#ifdef _WIN32
    openvpn::TunClientFactory* new_tun_factory(
        const openvpn::ExternalTun::Config& conf,
        const openvpn::OptionList&) override {
        WintunTunOptions opts;
        if (owner_) {
            opts.bytes_in = &owner_->bytes_in_;
            opts.bytes_out = &owner_->bytes_out_;
            opts.ipv6_block = owner_->current_ipv6_block_.load();
        }
        return make_wintun_tun_factory(conf, opts);
    }
#endif
    bool socket_protect(openvpn_io::detail::socket_type, std::string, bool) override { return true; }
    bool pause_on_connection_timeout() override { return false; }
    void external_pki_cert_request(api::ExternalPKICertRequest& r) override { r.error = true; }
    void external_pki_sign_request(api::ExternalPKISignRequest& r) override { r.error = true; }
    void acc_event(const api::AppCustomControlMessageEvent&) override {}

    void event(const api::Event& ev) override {
        LogRing::instance().append("ovpn3", "Event: " + ev.name + (ev.info.empty() ? "" : " (" + ev.info + ")"),
                                   (ev.error || ev.fatal) ? "ERROR" : "INFO");
        if (!owner_) return;
        if (ev.name == "CONNECTED") {
            std::lock_guard lock(owner_->mu_);
            owner_->status_.state = "CONNECTED";
            owner_->status_.error.clear();
            auto info = connection_info();
            if (!info.serverIp.empty()) owner_->status_.server_ip = info.serverIp;
            if (!info.vpnIp4.empty()) owner_->status_.tun_ip = info.vpnIp4;
            else if (!info.vpnIp6.empty()) owner_->status_.tun_ip = info.vpnIp6;
            owner_->connected_since_ms_.store(now_epoch_ms());
        } else if (ev.name == "RECONNECTING") {
            owner_->set_state("RECONNECTING");
        } else if (ev.name == "DISCONNECTED") {
            owner_->connected_since_ms_.store(0);
            if (!owner_->should_stay_connected_.load()) {
                owner_->set_state("DISCONNECTED");
            }
        } else if (ev.name == "AUTH_FAILED") {
            owner_->connected_since_ms_.store(0);
            owner_->should_stay_connected_.store(false);
            owner_->set_state("ERROR", "AUTH_FAILED");
        } else if (ev.error || ev.fatal) {
            if (!owner_->should_stay_connected_.load()) {
                owner_->set_state("ERROR", ev.info.empty() ? ev.name : ev.info);
            }
        }
    }

    void log(const api::LogInfo& info) override {
        LogRing::instance().append("ovpn3", info.text, "INFO");
    }

    void connect_pre_run() override {
        if (cancelled.load()) stop();
    }

    void clock_tick() override {
        if (cancelled.load()) {
            stop();
            return;
        }
#ifndef _WIN32
        if (!owner_) return;
        auto st = tun_stats();
        owner_->bytes_in_.store(static_cast<int64_t>(st.bytesIn));
        owner_->bytes_out_.store(static_cast<int64_t>(st.bytesOut));
#endif
    }

private:
    OvpnEngine* owner_;
};

OvpnEngine::OvpnEngine() = default;

OvpnEngine::~OvpnEngine() {
    disconnect();
}

void OvpnEngine::set_state(const std::string& state, const std::string& error) {
    std::lock_guard lock(mu_);
    status_.state = state;
    if (!error.empty()) status_.error = error;
}

std::vector<RemoteEndpoint> OvpnEngine::extract_remotes(const std::string& config_content) {
    std::vector<RemoteEndpoint> out;
    std::istringstream in(config_content);
    std::string line;
    bool in_block = false;

    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        std::string trimmed = trim_left(line);
        if (trimmed.empty() || trimmed[0] == '#' || trimmed[0] == ';') continue;
        if (trimmed.front() == '<') {
            in_block = trimmed.find("</") != 0;
            continue;
        }
        if (in_block || !starts_with_ci(trimmed, "remote ")) continue;

        std::istringstream ls(trimmed);
        std::string kw, host, port_tok;
        ls >> kw >> host >> port_tok;
        if (host.empty()) continue;

        uint16_t port = 1194;
        if (!port_tok.empty()) {
            try {
                int p = std::stoi(port_tok);
                if (p > 0 && p <= 65535) port = static_cast<uint16_t>(p);
            } catch (...) {
            }
        }
        RemoteEndpoint ep{host, port};
        if (std::find(out.begin(), out.end(), ep) == out.end()) {
            out.push_back(std::move(ep));
        }
    }

    auto port_rank = [](uint16_t p) -> int {
        if (p == 443) return 0;
        if (p == 8443) return 1;
        if (p == 7770) return 2;
        return 3;
    };
    std::stable_sort(out.begin(), out.end(), [&](const RemoteEndpoint& a, const RemoteEndpoint& b) {
        return port_rank(a.port) < port_rank(b.port);
    });
    return out;
}

std::string OvpnEngine::normalize_username(const std::string& config_content, const std::string& username) {
    if (username.empty()) return username;
    const bool is_proton = config_content.find("<tls-crypt>") != std::string::npos &&
                           (config_content.find("Proton") != std::string::npos ||
                            config_content.find("protonvpn") != std::string::npos);
    if (is_proton && username.find("+b:") == std::string::npos) {
        return username + "+b:0";
    }
    return username;
}

bool OvpnEngine::eval_config_only(
    const std::string& config_content,
    std::string& out_remote_host,
    int& out_remote_port,
    std::string& out_remote_proto,
    std::string& out_err) {
    try {
        ClientImpl client(nullptr);
        auto res = client.eval_config(make_base_config(config_content, true, true));
        if (res.error) {
            out_err = res.message.empty() ? "PROFILE_UNSUPPORTED" : res.message;
            return false;
        }
        out_remote_host = res.remoteHost;
        out_remote_port = 0;
        if (!res.remotePort.empty()) {
            try {
                out_remote_port = std::stoi(res.remotePort);
            } catch (...) {
                out_remote_port = 443;
            }
        }
        out_remote_proto = res.remoteProto;
        return true;
    } catch (const std::exception& e) {
        out_err = e.what();
        return false;
    }
}

void OvpnEngine::stop_and_join_locked(std::unique_lock<std::mutex>& lock) {
    stopping_.store(true);
    auto client = active_client_;
    if (client) {
        client->cancelled.store(true);
        client->stop();
    }
    if (active_relay_) {
        active_relay_->close();
    }
    std::thread t = std::move(worker_thread_);
    lock.unlock();
    if (t.joinable()) {
        t.join();
    }
    lock.lock();
    active_client_.reset();
    active_relay_.reset();
    bytes_in_.store(0);
    bytes_out_.store(0);
    connected_since_ms_.store(0);
    stopping_.store(false);
}

bool OvpnEngine::start_connect(const ConnectRequest& req, std::string& err_out) {
    std::lock_guard<std::mutex> ctrl_lock(control_mu_);
    std::string remote_host;
    int remote_port = 0;
    std::string remote_proto;
    if (!eval_config_only(req.config, remote_host, remote_port, remote_proto, err_out)) {
        return false;
    }

    std::unique_lock<std::mutex> lock(mu_);
    stop_and_join_locked(lock);

    status_ = TunnelStatus{};
    status_.state = "CONNECTING";
    status_.region = req.region;
    status_.profile_id = req.profile_id;
    status_.dpi_bypass = req.dpi_bypass;
    current_ipv6_block_.store(req.ipv6_block);

    // Pre-resolve upstream IPs before TUN comes up, preserving 443 -> 8443 -> 7770 priority.
    std::vector<RemoteEndpoint> parsed_remotes = extract_remotes(req.config);
    if (parsed_remotes.empty() && !remote_host.empty() && remote_port > 0) {
        parsed_remotes.push_back(RemoteEndpoint{remote_host, static_cast<uint16_t>(remote_port)});
    }

    std::vector<RemoteEndpoint> relay_endpoints;
    std::vector<std::string> resolved_ips;
    auto add_ip = [&](const std::string& ip) {
        if (std::find(resolved_ips.begin(), resolved_ips.end(), ip) == resolved_ips.end()) {
            resolved_ips.push_back(ip);
        }
    };

    if (!req.hosts.empty()) {
        for (const auto& h : req.hosts) add_ip(h);
        for (const auto& ep : parsed_remotes) {
            for (const auto& h : req.hosts) {
                RemoteEndpoint cand{h, ep.port};
                if (std::find(relay_endpoints.begin(), relay_endpoints.end(), cand) == relay_endpoints.end()) {
                    relay_endpoints.push_back(std::move(cand));
                }
            }
        }
    } else {
        for (const auto& ep : parsed_remotes) {
            auto ips = resolve_ipv4(ep.host);
            if (ips.empty()) ips.push_back(ep.host);
            for (const auto& ip : ips) {
                add_ip(ip);
                RemoteEndpoint cand{ip, ep.port};
                if (std::find(relay_endpoints.begin(), relay_endpoints.end(), cand) == relay_endpoints.end()) {
                    relay_endpoints.push_back(std::move(cand));
                }
            }
        }
    }

    auto country_cidrs = GeoBypassRouter::load_country_cidrs(req.region, req.assets_dir);
    auto geo_exclusions = GeoBypassRouter::build_exclusions(country_cidrs, req.lan_bypass);

    uint16_t relay_port = 0;
    auto relay_profile = RelayProfile::for_region(req.region, req.dpi_bypass);
    const bool is_tcp = starts_with_ci(remote_proto, "tcp");
    if (relay_profile.has_value() && is_tcp && !relay_endpoints.empty()) {
        auto relay = std::make_unique<SplitBypassRelay>(relay_endpoints, *relay_profile);
        if (relay->start()) {
            relay_port = relay->local_port();
            active_relay_ = std::move(relay);
        } else {
            LogRing::instance().append("OvpnEngine", "SplitBypassRelay failed to bind; falling back to direct TCP", "WARN");
        }
    }

    std::string effective_config = build_effective_config(req, relay_port, resolved_ips, geo_exclusions);
    std::string effective_username = normalize_username(req.config, req.username);

    should_stay_connected_.store(true);

    worker_thread_ = std::thread([this, req, effective_config, effective_username]() {
        int backoff_ms = 2000;
        while (should_stay_connected_.load()) {
            auto client = std::make_shared<ClientImpl>(this);
            {
                std::lock_guard lk(mu_);
                if (!should_stay_connected_.load()) break;
                active_client_ = client;
            }

            const int64_t attempt_start_ms = now_epoch_ms();
            LogRing::instance().append("OvpnEngine", "Starting OpenVPN 3 session (region=" + req.region + ")");
            bool auth_failed = false;
            std::string last_err;

            try {
                auto cfg = make_base_config(effective_config, req.dns_leak_protection, req.ipv6_block);
                auto eval = client->eval_config(cfg);
                if (eval.error) {
                    last_err = eval.message.empty() ? "PROFILE_UNSUPPORTED" : eval.message;
                    LogRing::instance().append("OvpnEngine", "eval_config failed: " + last_err, "ERROR");
                    set_state("ERROR", last_err);
                    should_stay_connected_.store(false);
                    break;
                }
                if (!effective_username.empty() || !req.password.empty()) {
                    api::ProvideCreds creds;
                    creds.username = effective_username;
                    creds.password = req.password;
                    auto cred_status = client->provide_creds(creds);
                    if (cred_status.error) {
                        set_state("ERROR", "CREDENTIALS_REJECTED");
                        should_stay_connected_.store(false);
                        break;
                    }
                }
                if (!client->cancelled.load() && should_stay_connected_.load()) {
                    auto res = client->connect();
                    if (res.error && !client->cancelled.load()) {
                        last_err = res.message.empty() ? "CONNECTION_FAILED" : res.message;
                        if (last_err.find("AUTH_FAILED") != std::string::npos) {
                            auth_failed = true;
                        }
                    }
                }
            } catch (const std::exception& e) {
                last_err = e.what();
            } catch (...) {
                last_err = "UNKNOWN_CORE_EXCEPTION";
            }

            {
                std::lock_guard lk(mu_);
                if (active_client_ == client) {
                    active_client_.reset();
                }
            }
            connected_since_ms_.store(0);

            if (!should_stay_connected_.load() || client->cancelled.load()) {
                {
                    std::lock_guard lk(mu_);
                    if (active_relay_) {
                        active_relay_->close();
                        active_relay_.reset();
                    }
                    bytes_in_.store(0);
                    bytes_out_.store(0);
                    status_.server_ip.clear();
                    status_.tun_ip.clear();
                    status_.error.clear();
                    status_.state = "DISCONNECTED";
                }
                LogRing::instance().append("OvpnEngine", "Disconnected");
                break;
            }
            if (auth_failed) {
                set_state("ERROR", "AUTH_FAILED");
                should_stay_connected_.store(false);
                break;
            }
            if (!req.auto_reconnect) {
                set_state("ERROR", last_err.empty() ? "CONNECTION_FAILED" : last_err);
                should_stay_connected_.store(false);
                break;
            }

            const int64_t session_ms = now_epoch_ms() - attempt_start_ms;
            if (session_ms >= 30000) {
                backoff_ms = 2000;
            }

            set_state("RECONNECTING", last_err);
            LogRing::instance().append(
                "OvpnEngine",
                "Transient transport error (" + (last_err.empty() ? "disconnected" : last_err) +
                "), auto-reconnecting in " + std::to_string(backoff_ms / 1000) + "s...",
                "WARN");

            for (int slept = 0; slept < backoff_ms && should_stay_connected_.load(); slept += 200) {
                std::this_thread::sleep_for(std::chrono::milliseconds(200));
            }
            backoff_ms = std::min(backoff_ms * 2, 15000);
        }
    });

    return true;
}

void OvpnEngine::request_disconnect() {
    should_stay_connected_.store(false);
    std::lock_guard<std::mutex> lock(mu_);
    if (status_.state == "DISCONNECTED" && !active_client_ && !active_relay_) {
        return;
    }
    status_.state = "DISCONNECTING";
    if (active_client_) {
        active_client_->cancelled.store(true);
        active_client_->stop();
    }
    if (active_relay_) {
        active_relay_->signal_stop();
    }
    if (!worker_thread_.joinable()) {
        status_.state = "DISCONNECTED";
        status_.server_ip.clear();
        status_.tun_ip.clear();
        status_.error.clear();
    }
    LogRing::instance().append("OvpnEngine", "Disconnect requested");
}

void OvpnEngine::disconnect() {
    std::lock_guard<std::mutex> ctrl_lock(control_mu_);
    should_stay_connected_.store(false);
    std::unique_lock<std::mutex> lock(mu_);
    if (status_.state == "DISCONNECTED" && !active_client_ && !active_relay_) {
        return;
    }
    status_.state = "DISCONNECTING";
    stop_and_join_locked(lock);
    status_.state = "DISCONNECTED";
    status_.server_ip.clear();
    status_.tun_ip.clear();
    status_.profile_id.clear();
    status_.error.clear();
    LogRing::instance().append("OvpnEngine", "Disconnected");
}

TunnelStatus OvpnEngine::status() const {
    std::lock_guard lock(mu_);
    return status_;
}

TunnelStats OvpnEngine::stats() const {
    TunnelStats s;
    s.bytes_in = bytes_in_.load();
    s.bytes_out = bytes_out_.load();
    int64_t since = connected_since_ms_.load();
    if (since > 0) {
        s.uptime_ms = std::max<int64_t>(0, now_epoch_ms() - since);
    }
    return s;
}

}  // namespace qobear
