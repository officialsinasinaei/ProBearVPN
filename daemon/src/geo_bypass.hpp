#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

namespace qobear {

struct CidrPrefix {
    uint32_t network = 0;
    int prefix_len = 0;

    bool operator==(const CidrPrefix& other) const = default;

    bool contains(uint32_t ip) const;
    bool overlaps(const CidrPrefix& other) const;
    std::string format_cidr() const;
    std::string format_ip() const;
    std::string format_netmask() const;

    static std::optional<CidrPrefix> parse(const std::string& cidr);
};

class GeoBypassRouter {
public:
    static constexpr size_t kMaxExclusions = 1280;
    static constexpr size_t kMaxComplementRoutes = 768;

    static const std::vector<CidrPrefix>& lan_ipv4_cidrs();

    // Resolves `geoip/<region>.cidr` under `assets_dir` (e.g., "iran" -> "ir.cidr").
    static std::vector<CidrPrefix> load_country_cidrs(
        const std::string& region_id,
        const std::string& assets_dir);

    static std::vector<CidrPrefix> build_exclusions(
        const std::vector<CidrPrefix>& country_cidrs,
        bool lan_bypass,
        size_t cap = kMaxExclusions);

    // Exact binary-trie complement of (country_cidrs + LAN) subtracted from 0.0.0.0/0.
    static std::vector<CidrPrefix> build_complement_routes(
        const std::vector<CidrPrefix>& country_cidrs,
        bool lan_bypass,
        size_t max_output_routes = kMaxComplementRoutes);
};

}  // namespace qobear
