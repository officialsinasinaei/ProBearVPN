#pragma once

#ifdef _WIN32

#include <atomic>
#include <cstdint>

namespace openvpn {
struct TunClientFactory;
namespace ExternalTun {
struct Config;
}
}  // namespace openvpn

namespace qobear {

struct WintunTunOptions {
    std::atomic<int64_t>* bytes_in = nullptr;
    std::atomic<int64_t>* bytes_out = nullptr;
    bool ipv6_block = true;
};

openvpn::TunClientFactory* make_wintun_tun_factory(
    const openvpn::ExternalTun::Config& conf,
    const WintunTunOptions& opts);

}  // namespace qobear

#endif
