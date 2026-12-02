#ifdef _WIN32

#include "wintun_client.hpp"
#include "log_ring.hpp"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>
#include <netioapi.h>

#include <client/ovpncli.hpp>
#define OPENVPN_LOG_CLASS openvpn::ClientAPI::LogReceiver
#define OPENVPN_LOG_INFO openvpn::ClientAPI::LogInfo
#include <openvpn/log/logthread.hpp>
#include <openvpn/tun/client/tunbase.hpp>
#include <openvpn/tun/extern/config.hpp>
#include <openvpn/tun/builder/capture.hpp>
#include <openvpn/tun/client/tunprop.hpp>
#include <openvpn/tun/win/nrpt.hpp>

#include <atomic>
#include <cstring>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

namespace qobear {

namespace {

// Wintun 0.14.x C ABI types
using WINTUN_ADAPTER_HANDLE = void*;
using WINTUN_SESSION_HANDLE = void*;

using FnWintunCreateAdapter = WINTUN_ADAPTER_HANDLE(WINAPI*)(LPCWSTR Name, LPCWSTR TunnelType, const GUID* RequestedGUID);
using FnWintunCloseAdapter = void(WINAPI*)(WINTUN_ADAPTER_HANDLE Adapter);
using FnWintunGetAdapterLUID = void(WINAPI*)(WINTUN_ADAPTER_HANDLE Adapter, NET_LUID* Luid);
using FnWintunStartSession = WINTUN_SESSION_HANDLE(WINAPI*)(WINTUN_ADAPTER_HANDLE Adapter, DWORD Capacity);
using FnWintunEndSession = void(WINAPI*)(WINTUN_SESSION_HANDLE Session);
using FnWintunGetReadWaitEvent = HANDLE(WINAPI*)(WINTUN_SESSION_HANDLE Session);
using FnWintunReceivePacket = BYTE*(WINAPI*)(WINTUN_SESSION_HANDLE Session, DWORD* PacketSize);
using FnWintunReleaseReceivePacket = void(WINAPI*)(WINTUN_SESSION_HANDLE Session, const BYTE* Packet);
using FnWintunAllocateSendPacket = BYTE*(WINAPI*)(WINTUN_SESSION_HANDLE Session, DWORD PacketSize);
using FnWintunSendPacket = void(WINAPI*)(WINTUN_SESSION_HANDLE Session, const BYTE* Packet);

struct WintunApi {
    HMODULE dll = nullptr;
    FnWintunCreateAdapter create_adapter = nullptr;
    FnWintunCloseAdapter close_adapter = nullptr;
    FnWintunGetAdapterLUID get_adapter_luid = nullptr;
    FnWintunStartSession start_session = nullptr;
    FnWintunEndSession end_session = nullptr;
    FnWintunGetReadWaitEvent get_read_wait_event = nullptr;
    FnWintunReceivePacket receive_packet = nullptr;
    FnWintunReleaseReceivePacket release_receive_packet = nullptr;
    FnWintunAllocateSendPacket allocate_send_packet = nullptr;
    FnWintunSendPacket send_packet = nullptr;

    bool load() {
        if (dll) return true;
        dll = LoadLibraryW(L"wintun.dll");
        if (!dll) return false;

        auto sym = [&](auto& fn, const char* name) {
            fn = reinterpret_cast<std::decay_t<decltype(fn)>>(GetProcAddress(dll, name));
            return fn != nullptr;
        };
        if (!sym(create_adapter, "WintunCreateAdapter") ||
            !sym(close_adapter, "WintunCloseAdapter") ||
            !sym(get_adapter_luid, "WintunGetAdapterLUID") ||
            !sym(start_session, "WintunStartSession") ||
            !sym(end_session, "WintunEndSession") ||
            !sym(get_read_wait_event, "WintunGetReadWaitEvent") ||
            !sym(receive_packet, "WintunReceivePacket") ||
            !sym(release_receive_packet, "WintunReleaseReceivePacket") ||
            !sym(allocate_send_packet, "WintunAllocateSendPacket") ||
            !sym(send_packet, "WintunSendPacket")) {
            FreeLibrary(dll);
            dll = nullptr;
            return false;
        }
        return true;
    }
};

// Windows 10 1903+ SetInterfaceDnsSettings ABI (avoids slow netsh.exe spawning).
struct QobearDnsInterfaceSettings {
    ULONG Version;
    ULONG64 Flags;
    PWSTR Domain;
    PWSTR NameServer;
    PWSTR SearchList;
    ULONG RegistrationEnabled;
    ULONG RegisterAdapterName;
    ULONG EnableLLMNR;
    ULONG QueryAdapterName;
    PWSTR ProfileNameServer;
};
constexpr ULONG kDnsInterfaceSettingsVersion1 = 1;
constexpr ULONG64 kDnsSettingNameserver = 0x00000001ULL;
using FnSetInterfaceDnsSettings = DWORD(WINAPI*)(GUID Interface, const QobearDnsInterfaceSettings* Settings);

// Fixed deterministic GUID for QobearVPN Wintun adapter
constexpr GUID kQobearAdapterGuid = {
    0x7a2b9c41, 0x3e8d, 0x4f12, {0x9a, 0x6b, 0x1c, 0x2d, 0x3e, 0x4f, 0x50, 0x61}
};

constexpr DWORD kWintunRingCapacity = 0x400000;  // 4 MiB
constexpr size_t kReadBatchLimit = 32;

struct PacketBatch {
    std::vector<uint8_t> data;
    std::vector<uint32_t> sizes;
};

bool parse_ipv4(const std::string& ip, IN_ADDR& out) {
    return InetPtonA(AF_INET, ip.c_str(), &out) == 1;
}

bool parse_ipv6(const std::string& ip, IN6_ADDR& out) {
    return InetPtonA(AF_INET6, ip.c_str(), &out) == 1;
}

bool get_physical_default_gateway(NET_LUID& out_luid, IN_ADDR& out_gw) {
    SOCKADDR_INET dest{};
    dest.Ipv4.sin_family = AF_INET;
    dest.Ipv4.sin_addr.s_addr = 0;

    MIB_IPFORWARD_ROW2 best{};
    SOCKADDR_INET best_src{};
    DWORD err = GetBestRoute2(nullptr, 0, nullptr, &dest, 0, &best, &best_src);
    if (err != NO_ERROR) return false;
    out_luid = best.InterfaceLuid;
    out_gw = best.NextHop.Ipv4.sin_addr;
    return true;
}

void run_netsh_silent(const std::wstring& args) {
    STARTUPINFOW si{};
    si.cb = sizeof(si);
    si.dwFlags = STARTF_USESHOWWINDOW;
    si.wShowWindow = SW_HIDE;
    PROCESS_INFORMATION pi{};
    std::wstring cmd = L"netsh.exe " + args;
    if (CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, FALSE, CREATE_NO_WINDOW, nullptr, nullptr, &si, &pi)) {
        WaitForSingleObject(pi.hProcess, 3000);
        CloseHandle(pi.hProcess);
        CloseHandle(pi.hThread);
    }
}

class WintunDllClient final : public openvpn::TunClient {
public:
    WintunDllClient(
        openvpn_io::io_context& io_context,
        const openvpn::ExternalTun::Config& conf,
        const WintunTunOptions& opts,
        openvpn::TunClientParent& parent)
        : io_context_(io_context),
          conf_(conf),
          opts_(opts),
          parent_(parent),
          state_(new openvpn::TunProp::State()) {}

    ~WintunDllClient() override {
        stop();
    }

    void tun_start(
        const openvpn::OptionList& opt,
        openvpn::TransportClient& transcli,
        openvpn::CryptoDCSettings&) override {
        halt_.store(false);
        alive_->store(true);
        try {
            if (!api_.load()) {
                throw std::runtime_error("Failed to load wintun.dll");
            }

            const openvpn::IP::Addr server_addr = transcli.server_endpoint_addr();
            parent_.tun_pre_tun_config();

            openvpn::TunBuilderCapture::Ptr po(new openvpn::TunBuilderCapture());
            openvpn::TunProp::configure_builder(
                po.get(),
                state_.get(),
                conf_.stats.get(),
                server_addr,
                conf_.tun_prop,
                opt,
                nullptr,
                false);

            const auto* v4 = po->vpn_ipv4();
            if (!v4) {
                throw std::runtime_error("No IPv4 address pushed by server");
            }
            vpn_ip4_ = v4->address;
            if (const auto* v6 = po->vpn_ipv6()) {
                vpn_ip6_ = v6->address;
            }
            mtu_ = po->mtu > 0 ? po->mtu : 1420;

            NET_LUID phys_luid{};
            IN_ADDR phys_gw{};
            bool have_phys_gw = get_physical_default_gateway(phys_luid, phys_gw);

            adapter_ = api_.create_adapter(L"QobearVPN", L"Wintun", &kQobearAdapterGuid);
            if (!adapter_) {
                DWORD err = GetLastError();
                throw std::runtime_error("WintunCreateAdapter failed (err=" + std::to_string(err) + ")");
            }
            api_.get_adapter_luid(adapter_, &luid_);
            if (ConvertInterfaceLuidToIndex(&luid_, &if_index_) != NO_ERROR) {
                throw std::runtime_error("ConvertInterfaceLuidToIndex failed");
            }

            // Start Wintun ring session BEFORE IP/route config so the adapter is MediaConnected.
            session_ = api_.start_session(adapter_, kWintunRingCapacity);
            if (!session_) {
                throw std::runtime_error("WintunStartSession failed (err=" + std::to_string(GetLastError()) + ")");
            }

            stop_event_ = CreateEventW(nullptr, TRUE, FALSE, nullptr);
            read_wait_event_ = api_.get_read_wait_event(session_);

            // Configure MTU on Wintun interface
            MIB_IPINTERFACE_ROW if_row{};
            InitializeIpInterfaceEntry(&if_row);
            if_row.Family = AF_INET;
            if_row.InterfaceLuid = luid_;
            if (GetIpInterfaceEntry(&if_row) == NO_ERROR) {
                if_row.NlMtu = static_cast<ULONG>(mtu_);
                if_row.SitePrefixLength = 0;
                if_row.UseAutomaticMetric = FALSE;
                if_row.Metric = 5;
                SetIpInterfaceEntry(&if_row);
            }

            // Assign IPv4 address
            IN_ADDR tun_addr{};
            if (!parse_ipv4(v4->address, tun_addr)) {
                throw std::runtime_error("Invalid VPN IPv4 address: " + v4->address);
            }
            MIB_UNICASTIPADDRESS_ROW addr_row{};
            InitializeUnicastIpAddressEntry(&addr_row);
            addr_row.InterfaceLuid = luid_;
            addr_row.Address.Ipv4.sin_family = AF_INET;
            addr_row.Address.Ipv4.sin_addr = tun_addr;
            addr_row.OnLinkPrefixLength = static_cast<UINT8>(v4->prefix_length);
            addr_row.DadState = IpDadStatePreferred;
            DWORD addr_err = CreateUnicastIpAddressEntry(&addr_row);
            if (addr_err != NO_ERROR && addr_err != ERROR_OBJECT_ALREADY_EXISTS) {
                throw std::runtime_error("CreateUnicastIpAddressEntry failed (err=" + std::to_string(addr_err) + ")");
            }

            // Configure routes
            parent_.tun_pre_route_config();

            // Bypass route for VPN server endpoint via physical gateway
            if (have_phys_gw && server_addr.defined() && server_addr.version() == openvpn::IP::Addr::V4) {
                add_route_v4(phys_luid, phys_gw, server_addr.to_string(), 32, 1);
            }

            // Explicit routes from OpenVPN config / pushed options (on-link on Wintun)
            IN_ADDR zero_nh{};
            for (const auto& r : po->add_routes) {
                if (r.ipv6) continue;
                add_route_v4(luid_, zero_nh, r.address, r.prefix_length, r.metric > 0 ? r.metric : 10);
            }

            // Exclusion routes (net_gateway / GeoBypassRouter CIDRs)
            if (have_phys_gw) {
                for (const auto& r : po->exclude_routes) {
                    if (r.ipv6) continue;
                    add_route_v4(phys_luid, phys_gw, r.address, r.prefix_length, 1);
                }
            }

            // Default gateway reroute (0.0.0.0/1 + 128.0.0.0/1, on-link on Wintun)
            if (po->reroute_gw.ipv4) {
                add_route_v4(luid_, zero_nh, "0.0.0.0", 1, 5);
                add_route_v4(luid_, zero_nh, "128.0.0.0", 1, 5);
            }

            // IPv6 leak protection: capture ::/1 and 8000::/1 on-link on Wintun when ipv6_block is enabled.
            if (opts_.ipv6_block && vpn_ip6_.empty()) {
                add_route_v6(luid_, "::", 1, 5);
                add_route_v6(luid_, "8000::", 1, 5);
            }

            // Configure DNS servers on the Wintun interface
            configure_dns(*po);

            // Start Wintun packet reader thread
            read_thread_ = std::thread([this]() { read_loop(); });

            LogRing::instance().append(
                "Wintun",
                "Wintun interface QobearVPN up (ip=" + vpn_ip4_ + "/" + std::to_string(v4->prefix_length) +
                ", mtu=" + std::to_string(mtu_) + ", if=" + std::to_string(if_index_) + ")");

            parent_.tun_connected();
        } catch (const std::exception& e) {
            LogRing::instance().append("Wintun", std::string("TUN setup error: ") + e.what(), "ERROR");
            stop();
            parent_.tun_error(openvpn::Error::TUN_SETUP_FAILED, e.what());
        }
    }

    void stop() override {
        bool expected = false;
        if (!halt_.compare_exchange_strong(expected, true)) {
            return;
        }
        alive_->store(false);
        if (stop_event_) SetEvent(stop_event_);
        if (read_thread_.joinable()) {
            read_thread_.join();
        }

        // Remove added routes on physical interface (WintunCloseAdapter removes luid_ routes).
        for (const auto& row : added_routes_) {
            if (row.InterfaceLuid.Value == luid_.Value) continue;
            MIB_IPFORWARD_ROW2 r = row;
            DeleteIpForwardEntry2(&r);
        }
        added_routes_.clear();

        if (session_) {
            api_.end_session(session_);
            session_ = nullptr;
        }
        if (adapter_) {
            api_.close_adapter(adapter_);
            adapter_ = nullptr;
        }
        if (stop_event_) {
            CloseHandle(stop_event_);
            stop_event_ = nullptr;
        }
    }

    void set_disconnect() override {}

    bool tun_send(openvpn::BufferAllocated& buf) override {
        if (halt_.load() || !session_ || buf.empty()) return false;
        DWORD size = static_cast<DWORD>(buf.size());
        BYTE* pkt = api_.allocate_send_packet(session_, size);
        if (!pkt) return false;
        std::memcpy(pkt, buf.c_data(), size);
        api_.send_packet(session_, pkt);
        if (opts_.bytes_in) {
            opts_.bytes_in->fetch_add(static_cast<int64_t>(size), std::memory_order_relaxed);
        }
        uint64_t n = tx_count_.fetch_add(1) + 1;
        if (n <= 3) {
            LogRing::instance().append("Wintun", "tun_send pkt #" + std::to_string(n) + " (" + std::to_string(size) + "B)");
        }
        return true;
    }

    std::string tun_name() const override { return "QobearVPN"; }
    std::string vpn_ip4() const override { return vpn_ip4_; }
    std::string vpn_ip6() const override { return vpn_ip6_; }
    int vpn_mtu() const override { return mtu_; }
    std::uint32_t vpn_interface_index() const override { return static_cast<std::uint32_t>(if_index_); }

private:
    openvpn_io::io_context& io_context_;
    openvpn::ExternalTun::Config conf_;
    WintunTunOptions opts_;
    openvpn::TunClientParent& parent_;
    openvpn::TunProp::State::Ptr state_;

    WintunApi api_;
    WINTUN_ADAPTER_HANDLE adapter_ = nullptr;
    WINTUN_SESSION_HANDLE session_ = nullptr;
    NET_LUID luid_{};
    NET_IFINDEX if_index_ = 0;
    HANDLE read_wait_event_ = nullptr;
    HANDLE stop_event_ = nullptr;

    std::atomic<bool> halt_{true};
    std::shared_ptr<std::atomic<bool>> alive_ = std::make_shared<std::atomic<bool>>(true);
    std::atomic<uint64_t> rx_count_{0};
    std::atomic<uint64_t> tx_count_{0};
    std::thread read_thread_;
    std::vector<MIB_IPFORWARD_ROW2> added_routes_;

    std::string vpn_ip4_;
    std::string vpn_ip6_;
    int mtu_ = 1420;

    void add_route_v4(NET_LUID luid, IN_ADDR next_hop, const std::string& dest_ip, int prefix_len, int metric) {
        IN_ADDR dest{};
        if (!parse_ipv4(dest_ip, dest)) return;

        MIB_IPFORWARD_ROW2 row{};
        InitializeIpForwardEntry(&row);
        row.InterfaceLuid = luid;
        row.DestinationPrefix.Prefix.Ipv4.sin_family = AF_INET;
        row.DestinationPrefix.Prefix.Ipv4.sin_addr = dest;
        row.DestinationPrefix.PrefixLength = static_cast<UINT8>(prefix_len);
        row.NextHop.Ipv4.sin_family = AF_INET;
        row.NextHop.Ipv4.sin_addr = next_hop;
        row.Metric = static_cast<ULONG>(metric);
        row.Protocol = static_cast<NL_ROUTE_PROTOCOL>(MIB_IPPROTO_NETMGMT);

        DWORD err = CreateIpForwardEntry2(&row);
        if (err == NO_ERROR || err == ERROR_OBJECT_ALREADY_EXISTS) {
            added_routes_.push_back(row);
        } else {
            LogRing::instance().append(
                "Wintun",
                "CreateIpForwardEntry2 failed for " + dest_ip + "/" + std::to_string(prefix_len) +
                " (err=" + std::to_string(err) + ")",
                "WARN");
        }
    }

    void add_route_v6(NET_LUID luid, const std::string& dest_ip, int prefix_len, int metric) {
        IN6_ADDR dest{};
        if (!parse_ipv6(dest_ip, dest)) return;

        MIB_IPFORWARD_ROW2 row{};
        InitializeIpForwardEntry(&row);
        row.InterfaceLuid = luid;
        row.DestinationPrefix.Prefix.Ipv6.sin6_family = AF_INET6;
        row.DestinationPrefix.Prefix.Ipv6.sin6_addr = dest;
        row.DestinationPrefix.PrefixLength = static_cast<UINT8>(prefix_len);
        row.NextHop.Ipv6.sin6_family = AF_INET6;
        row.Metric = static_cast<ULONG>(metric);
        row.Protocol = static_cast<NL_ROUTE_PROTOCOL>(MIB_IPPROTO_NETMGMT);

        DWORD err = CreateIpForwardEntry2(&row);
        if (err == NO_ERROR || err == ERROR_OBJECT_ALREADY_EXISTS) {
            added_routes_.push_back(row);
        }
    }

    void configure_dns(const openvpn::TunBuilderCapture& po) {
        std::vector<std::string> dns_v4;
        for (const auto& [prio, srv] : po.dns_options.servers) {
            (void)prio;
            for (const auto& addr : srv.addresses) {
                IN_ADDR tmp{};
                if (parse_ipv4(addr.address, tmp)) {
                    dns_v4.push_back(addr.address);
                }
            }
        }
        if (dns_v4.empty()) return;

        // Fast path: SetInterfaceDnsSettings via iphlpapi.dll (zero process spawns).
        if (HMODULE iphlp = GetModuleHandleW(L"iphlpapi.dll")) {
            auto set_dns = reinterpret_cast<FnSetInterfaceDnsSettings>(
                GetProcAddress(iphlp, "SetInterfaceDnsSettings"));
            GUID if_guid{};
            if (set_dns && ConvertInterfaceLuidToGuid(&luid_, &if_guid) == NO_ERROR) {
                std::string joined;
                for (size_t i = 0; i < dns_v4.size(); ++i) {
                    if (i > 0) joined.push_back(',');
                    joined += dns_v4[i];
                }
                std::wstring wjoined(joined.begin(), joined.end());
                QobearDnsInterfaceSettings settings{};
                settings.Version = kDnsInterfaceSettingsVersion1;
                settings.Flags = kDnsSettingNameserver;
                settings.NameServer = wjoined.data();
                if (set_dns(if_guid, &settings) == NO_ERROR) {
                    return;
                }
            }
        }

        // Fallback for older Windows builds
        std::wstring if_str = std::to_wstring(if_index_);
        std::wstring first(dns_v4[0].begin(), dns_v4[0].end());
        run_netsh_silent(L"interface ipv4 set dnsservers name=" + if_str + L" source=static address=" + first + L" validate=no");
        for (size_t i = 1; i < dns_v4.size(); ++i) {
            std::wstring next_ip(dns_v4[i].begin(), dns_v4[i].end());
            run_netsh_silent(L"interface ipv4 add dnsservers name=" + if_str + L" address=" + next_ip +
                             L" index=" + std::to_wstring(i + 1) + L" validate=no");
        }
    }

    void read_loop() {
        try {
            HANDLE handles[2] = {read_wait_event_, stop_event_};
            LogRing::instance().append("Wintun", "read_loop started");
            while (!halt_.load()) {
                auto batch = std::make_shared<PacketBatch>();
                batch->sizes.reserve(kReadBatchLimit);

                bool fatal_err = false;
                while (batch->sizes.size() < kReadBatchLimit && !halt_.load()) {
                    DWORD pkt_size = 0;
                    BYTE* pkt = api_.receive_packet(session_, &pkt_size);
                    if (!pkt) {
                        DWORD err = GetLastError();
                        if (err != ERROR_NO_MORE_ITEMS) {
                            LogRing::instance().append("Wintun", "read_loop receive_packet err=" + std::to_string(err), "WARN");
                            fatal_err = true;
                        }
                        break;
                    }
                    if (pkt_size > 0 && !halt_.load()) {
                        size_t prev = batch->data.size();
                        batch->data.resize(prev + pkt_size);
                        std::memcpy(batch->data.data() + prev, pkt, pkt_size);
                        batch->sizes.push_back(pkt_size);

                        if (opts_.bytes_out) {
                            opts_.bytes_out->fetch_add(static_cast<int64_t>(pkt_size), std::memory_order_relaxed);
                        }
                        uint64_t n = rx_count_.fetch_add(1) + 1;
                        if (n <= 3) {
                            LogRing::instance().append("Wintun", "read_loop pkt #" + std::to_string(n) + " (" + std::to_string(pkt_size) + "B)");
                        }
                    }
                    api_.release_receive_packet(session_, pkt);
                }

                const bool batch_full = (batch->sizes.size() == kReadBatchLimit);

                if (!batch->sizes.empty() && !halt_.load()) {
                    auto alive = alive_;
                    openvpn_io::post(io_context_, [this, alive = std::move(alive), batch = std::move(batch)]() {
                        if (!alive->load() || halt_.load()) return;
                        size_t offset = 0;
                        for (uint32_t sz : batch->sizes) {
                            openvpn::BufferAllocated buf;
                            conf_.frame->prepare(openvpn::Frame::READ_TUN, buf);
                            buf.write(batch->data.data() + offset, sz);
                            offset += sz;
                            parent_.tun_recv(buf);
                        }
                    });
                }

                if (fatal_err) break;
                if (batch_full) continue;

                DWORD wait = WaitForMultipleObjects(2, handles, FALSE, INFINITE);
                if (wait != WAIT_OBJECT_0) {
                    if (!halt_.load()) {
                        LogRing::instance().append("Wintun", "read_loop wait=" + std::to_string(wait) + " err=" + std::to_string(GetLastError()), "WARN");
                    }
                    break;
                }
            }
        } catch (...) {
            LogRing::instance().append("Wintun", "read_loop caught unexpected exception", "ERROR");
        }
    }
};

class WintunTunFactory final : public openvpn::TunClientFactory {
public:
    WintunTunFactory(const openvpn::ExternalTun::Config& conf, const WintunTunOptions& opts)
        : conf_(conf), opts_(opts) {}

    openvpn::TunClient::Ptr new_tun_client_obj(
        openvpn_io::io_context& io_context,
        openvpn::TunClientParent& parent,
        openvpn::TransportClient*) override {
        return openvpn::TunClient::Ptr(new WintunDllClient(io_context, conf_, opts_, parent));
    }

    bool supports_epoch_data() override { return true; }
    bool layer_2_supported() const override { return false; }

private:
    openvpn::ExternalTun::Config conf_;
    WintunTunOptions opts_;
};

}  // namespace

openvpn::TunClientFactory* make_wintun_tun_factory(
    const openvpn::ExternalTun::Config& conf,
    const WintunTunOptions& opts) {
    return new WintunTunFactory(conf, opts);
}

}  // namespace qobear

#endif
