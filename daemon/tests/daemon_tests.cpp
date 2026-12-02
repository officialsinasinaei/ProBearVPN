#include "geo_bypass.hpp"
#include "ipc_server.hpp"
#include "json_mini.hpp"
#include "ovpn_engine.hpp"
#include "split_relay.hpp"

#include <chrono>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <sstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#define CHECK(cond) do { if (!(cond)) { throw std::runtime_error(std::string("CHECK failed: ") + #cond); } } while (0)
#define assert(cond) CHECK(cond)

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#endif

namespace {

void test_geo_bypass() {
    auto c = qobear::CidrPrefix::parse("192.168.1.55/24");
    assert(c.has_value());
    assert(c->format_ip() == "192.168.1.0");
    assert(c->format_netmask() == "255.255.255.0");
    assert(c->format_cidr() == "192.168.1.0/24");

    auto lan = qobear::GeoBypassRouter::build_exclusions({}, true);
    assert(lan.size() == 5);

    auto comp = qobear::GeoBypassRouter::build_complement_routes({}, true);
    assert(!comp.empty());
    // Complement routes must not contain 10.0.0.0/8.
    uint32_t ten_ip = (10u << 24) | 1u;
    for (const auto& r : comp) {
        assert(!r.contains(ten_ip));
    }
    std::cout << "[PASS] test_geo_bypass (" << comp.size() << " complement routes)\n";
}

void test_split_relay() {
    // Spin up a simple TCP echo server on 127.0.0.1:0
#ifdef _WIN32
    SOCKET srv = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(srv != INVALID_SOCKET);
#else
    int srv = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(srv >= 0);
#endif
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = 0;
    assert(::bind(srv, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);
    assert(::listen(srv, 1) == 0);
    socklen_t alen = sizeof(addr);
    assert(getsockname(srv, reinterpret_cast<sockaddr*>(&addr), &alen) == 0);
    uint16_t echo_port = ntohs(addr.sin_port);

    std::string received_by_server;
    std::thread echo_thread([&]() {
#ifdef _WIN32
        SOCKET c = accept(srv, nullptr, nullptr);
        if (c == INVALID_SOCKET) return;
#else
        int c = ::accept(srv, nullptr, nullptr);
        if (c < 0) return;
#endif
        char buf[4096];
        while (true) {
#ifdef _WIN32
            int n = recv(c, buf, sizeof(buf), 0);
#else
            int n = static_cast<int>(::recv(c, buf, sizeof(buf), 0));
#endif
            if (n <= 0) break;
            received_by_server.append(buf, static_cast<size_t>(n));
            send(c, buf, n, 0);
        }
#ifdef _WIN32
        closesocket(c);
#else
        ::close(c);
#endif
    });

    auto profile = qobear::RelayProfile::for_region("iran", true);
    assert(profile.has_value());
    profile->pause_min_ms = 0;
    profile->pause_spread_ms = 1;

    qobear::SplitBypassRelay relay({"127.0.0.1"}, echo_port, *profile);
    assert(relay.start());
    uint16_t rport = relay.local_port();
    assert(rport > 0);

#ifdef _WIN32
    SOCKET cli = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(cli != INVALID_SOCKET);
#else
    int cli = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    assert(cli >= 0);
#endif
    sockaddr_in raddr{};
    raddr.sin_family = AF_INET;
    raddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    raddr.sin_port = htons(rport);
    assert(::connect(cli, reinterpret_cast<sockaddr*>(&raddr), sizeof(raddr)) == 0);

    // Build a 2-byte length-prefixed OpenVPN reset packet + 100 bytes of TLS ClientHello payload.
    std::string payload;
    payload.push_back(0x00);
    payload.push_back(0x0E);  // 14-byte reset packet
    payload.append(14, 'R');
    payload.append(100, 'H');

    assert(send(cli, payload.data(), static_cast<int>(payload.size()), 0) == static_cast<int>(payload.size()));
#ifdef _WIN32
    shutdown(cli, SD_SEND);
#else
    shutdown(cli, SHUT_WR);
#endif

    std::string echoed;
    char rbuf[1024];
    while (echoed.size() < payload.size()) {
#ifdef _WIN32
        int n = recv(cli, rbuf, sizeof(rbuf), 0);
#else
        int n = static_cast<int>(::recv(cli, rbuf, sizeof(rbuf), 0));
#endif
        if (n <= 0) break;
        echoed.append(rbuf, static_cast<size_t>(n));
    }

#ifdef _WIN32
    closesocket(cli);
    closesocket(srv);
#else
    ::close(cli);
    ::close(srv);
#endif
    echo_thread.join();
    relay.close();

    assert(received_by_server == payload);
    assert(echoed == payload);
    std::cout << "[PASS] test_split_relay (" << payload.size() << " bytes relayed intact)\n";
}

void test_ipc_and_ovpn_eval() {
    qobear::OvpnEngine engine;
#ifdef _WIN32
    std::string endpoint = R"(\\.\pipe\qobear-vpn-test-)" + std::to_string(GetCurrentProcessId());
#else
    std::string endpoint = "/tmp/qobear-test-" + std::to_string(::getpid()) + ".sock";
#endif
    qobear::IpcServer ipc(engine, endpoint);
    assert(ipc.start());

    // Direct JSON dispatch checks
    auto ping_resp = qobear::json::parse(ipc.handle_line(R"({"id":"1","cmd":"ping"})"));
    assert(ping_resp.get_bool("ok", false));
    assert(ping_resp.get_string("id") == "1");

    auto status_resp = qobear::json::parse(ipc.handle_line(R"({"id":"2","cmd":"status"})"));
    assert(status_resp.get_bool("ok", false));
    assert(status_resp.get_string("state") == "DISCONNECTED");
    assert(status_resp.get("profile_id") != nullptr);

    auto stats_resp = qobear::json::parse(ipc.handle_line(R"({"id":"3","cmd":"stats"})"));
    assert(stats_resp.get_bool("ok", false));
    assert(stats_resp.get_int("bytes_in", -1) == 0);

    // OpenVPN 3 eval_config smoke test using a real profile if available
    namespace fs = std::filesystem;
    fs::path sample = fs::current_path() / "app" / "src" / "main" / "assets" / "profiles" /
                      "TunnelBear-Germany-TCP-connect-fix.ovpn";
    if (fs::exists(sample)) {
        std::ifstream f(sample);
        std::ostringstream ss;
        ss << f.rdbuf();
        qobear::json::Object req;
        req["id"] = "4";
        req["cmd"] = "eval";
        req["config"] = ss.str();
        std::string req_json = qobear::json::dump(qobear::json::Value(std::move(req)));
        auto eval_resp = qobear::json::parse(ipc.handle_line(req_json));
        assert(eval_resp.get_bool("ok", false));
        assert(!eval_resp.get_string("remote_host").empty());
        assert(eval_resp.get_int("remote_port") > 0);
        std::cout << "[PASS] ovpn3 eval_config -> " << eval_resp.get_string("remote_host")
                  << ":" << eval_resp.get_int("remote_port")
                  << " (" << eval_resp.get_string("remote_proto") << ")\n";
    }

    // Real Named Pipe / Unix socket round-trip
#ifdef _WIN32
    std::wstring wpath(endpoint.begin(), endpoint.end());
    HANDLE h = INVALID_HANDLE_VALUE;
    for (int attempt = 0; attempt < 50; ++attempt) {
        h = CreateFileW(wpath.c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, 0, nullptr);
        if (h != INVALID_HANDLE_VALUE) break;
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
    CHECK(h != INVALID_HANDLE_VALUE);
    std::string msg = "{\"id\":\"99\",\"cmd\":\"ping\"}\n";
    DWORD written = 0;
    CHECK(WriteFile(h, msg.data(), static_cast<DWORD>(msg.size()), &written, nullptr));
    std::string resp_str;
    char buf[1024]{};
    while (resp_str.find('\n') == std::string::npos) {
        DWORD nread = 0;
        if (!ReadFile(h, buf, sizeof(buf), &nread, nullptr) || nread == 0) break;
        resp_str.append(buf, nread);
    }
    CloseHandle(h);
    auto nl_pos = resp_str.find('\n');
    CHECK(nl_pos != std::string::npos);
    auto pipe_resp = qobear::json::parse(resp_str.substr(0, nl_pos));
    CHECK(pipe_resp.get_bool("ok", false));
    CHECK(pipe_resp.get_string("id") == "99");
#else
    int fd = ::socket(AF_UNIX, SOCK_STREAM, 0);
    assert(fd >= 0);
    sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    std::strncpy(addr.sun_path, endpoint.c_str(), sizeof(addr.sun_path) - 1);
    assert(::connect(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) == 0);
    std::string msg = "{\"id\":\"99\",\"cmd\":\"ping\"}\n";
    assert(::send(fd, msg.data(), msg.size(), 0) == static_cast<ssize_t>(msg.size()));
    char buf[1024]{};
    ssize_t nread = ::recv(fd, buf, sizeof(buf) - 1, 0);
    assert(nread > 0);
    ::close(fd);
    std::string resp_str(buf, static_cast<size_t>(nread));
    auto sock_resp = qobear::json::parse(resp_str.substr(0, resp_str.find('\n')));
    assert(sock_resp.get_bool("ok", false));
    assert(sock_resp.get_string("id") == "99");
#endif

    ipc.stop();
    std::cout << "[PASS] test_ipc_and_ovpn_eval\n";
}

void test_proton_profile() {
    namespace fs = std::filesystem;
    fs::path proton = fs::current_path() / "app" / "src" / "main" / "assets" / "proton_profiles" /
                      "nl-free-79.protonvpn.tcp.ovpn";
    CHECK(fs::exists(proton));

    std::ifstream f(proton);
    std::ostringstream ss;
    ss << f.rdbuf();
    std::string content = ss.str();

    std::string host, proto, err;
    int port = 0;
    CHECK(qobear::OvpnEngine::eval_config_only(content, host, port, proto, err));
    CHECK(proto.find("tcp") != std::string::npos);

    auto remotes = qobear::OvpnEngine::extract_remotes(content);
    CHECK(remotes.size() == 3);
    CHECK(remotes[0].host == "185.177.124.84" && remotes[0].port == 443);
    CHECK(remotes[1].host == "185.177.124.84" && remotes[1].port == 8443);
    CHECK(remotes[2].host == "185.177.124.84" && remotes[2].port == 7770);

    CHECK(qobear::OvpnEngine::normalize_username(content, "PLR4Uti9OBpvMAaN") == "PLR4Uti9OBpvMAaN+b:0");
    CHECK(qobear::OvpnEngine::normalize_username(content, "PLR4Uti9OBpvMAaN+b:0+f1") == "PLR4Uti9OBpvMAaN+b:0+f1");

    std::cout << "[PASS] test_proton_profile (eval_config + 443 -> 8443 -> 7770 priority + +b:0 username)\n";
}

}  // namespace

int main() {
#ifdef _WIN32
    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);
#endif
    try {
        test_geo_bypass();
        test_split_relay();
        test_ipc_and_ovpn_eval();
        test_proton_profile();
    } catch (const std::exception& e) {
        std::cerr << "TEST EXCEPTION: " << e.what() << std::endl;
        return 1;
    }
#ifdef _WIN32
    WSACleanup();
#endif
    std::cout << "All daemon_tests passed." << std::endl;
    return 0;
}
