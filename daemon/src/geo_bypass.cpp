#include "geo_bypass.hpp"
#include "log_ring.hpp"

#include <algorithm>
#include <cctype>
#include <filesystem>
#include <fstream>
#include <memory>
#include <unordered_set>

namespace qobear {

namespace {

uint32_t mask_for_prefix(int prefix_len) {
    if (prefix_len <= 0) return 0u;
    if (prefix_len >= 32) return 0xFFFFFFFFu;
    return 0xFFFFFFFFu << (32 - prefix_len);
}

std::string ip_to_string(uint32_t ip) {
    return std::to_string((ip >> 24) & 0xFFu) + "." +
           std::to_string((ip >> 16) & 0xFFu) + "." +
           std::to_string((ip >> 8) & 0xFFu) + "." +
           std::to_string(ip & 0xFFu);
}

enum class TrieState { Included, Excluded, Mixed };

struct TrieNode {
    TrieState state = TrieState::Included;
    std::unique_ptr<TrieNode> left;
    std::unique_ptr<TrieNode> right;

    explicit TrieNode(TrieState s) : state(s) {}

    void exclude(uint32_t network, int prefix_len, int depth) {
        if (state == TrieState::Excluded) return;
        if (depth == prefix_len) {
            state = TrieState::Excluded;
            left.reset();
            right.reset();
            return;
        }
        if (state == TrieState::Included) {
            state = TrieState::Mixed;
            left = std::make_unique<TrieNode>(TrieState::Included);
            right = std::make_unique<TrieNode>(TrieState::Included);
        }
        uint32_t bit = (network >> (31 - depth)) & 1u;
        if (bit == 0u) {
            left->exclude(network, prefix_len, depth + 1);
        } else {
            right->exclude(network, prefix_len, depth + 1);
        }
        if (left && right && left->state == TrieState::Excluded && right->state == TrieState::Excluded) {
            state = TrieState::Excluded;
            left.reset();
            right.reset();
        }
    }

    void collect_included(uint32_t addr, int depth, std::vector<CidrPrefix>& out) const {
        if (state == TrieState::Included) {
            out.push_back(CidrPrefix{addr, depth});
        } else if (state == TrieState::Mixed) {
            int next_depth = depth + 1;
            if (left) left->collect_included(addr, next_depth, out);
            if (right) right->collect_included(addr | (1u << (31 - depth)), next_depth, out);
        }
    }
};

struct CidrHash {
    size_t operator()(const CidrPrefix& c) const noexcept {
        return (static_cast<size_t>(c.network) << 6) ^ static_cast<size_t>(c.prefix_len);
    }
};

std::string region_to_filename(const std::string& region_id) {
    std::string lower = region_id;
    std::transform(lower.begin(), lower.end(), lower.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    if (lower == "iran" || lower == "ir") return "ir.cidr";
    if (lower == "china" || lower == "cn") return "cn.cidr";
    if (lower == "russia" || lower == "ru") return "ru.cidr";
    return {};
}

}  // namespace

bool CidrPrefix::contains(uint32_t ip) const {
    if (prefix_len == 0) return true;
    uint32_t m = mask_for_prefix(prefix_len);
    return (ip & m) == (network & m);
}

bool CidrPrefix::overlaps(const CidrPrefix& other) const {
    int min_prefix = std::min(prefix_len, other.prefix_len);
    if (min_prefix == 0) return true;
    uint32_t m = mask_for_prefix(min_prefix);
    return (network & m) == (other.network & m);
}

std::string CidrPrefix::format_ip() const {
    return ip_to_string(network);
}

std::string CidrPrefix::format_netmask() const {
    return ip_to_string(mask_for_prefix(prefix_len));
}

std::string CidrPrefix::format_cidr() const {
    return format_ip() + "/" + std::to_string(prefix_len);
}

std::optional<CidrPrefix> CidrPrefix::parse(const std::string& cidr) {
    auto trim = [](std::string s) {
        size_t start = 0;
        while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) ++start;
        size_t end = s.size();
        while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) --end;
        return s.substr(start, end - start);
    };

    std::string t = trim(cidr);
    if (t.empty() || t[0] == '#') return std::nullopt;

    auto slash = t.find('/');
    if (slash == std::string::npos || slash == 0) return std::nullopt;

    std::string ip_part = trim(t.substr(0, slash));
    std::string prefix_part = trim(t.substr(slash + 1));
    if (prefix_part.empty()) return std::nullopt;
    for (unsigned char c : prefix_part) {
        if (!std::isdigit(c)) return std::nullopt;
    }
    int prefix_len = std::stoi(prefix_part);
    if (prefix_len < 0 || prefix_len > 32) return std::nullopt;

    uint32_t addr = 0;
    int octet_count = 0;
    size_t pos = 0;
    while (pos <= ip_part.size()) {
        auto dot = ip_part.find('.', pos);
        std::string oct = (dot == std::string::npos)
            ? ip_part.substr(pos)
            : ip_part.substr(pos, dot - pos);
        if (oct.empty() || oct.size() > 3) return std::nullopt;
        for (unsigned char c : oct) {
            if (!std::isdigit(c)) return std::nullopt;
        }
        int val = std::stoi(oct);
        if (val < 0 || val > 255) return std::nullopt;
        addr = (addr << 8) | static_cast<uint32_t>(val);
        ++octet_count;
        if (dot == std::string::npos) break;
        pos = dot + 1;
    }
    if (octet_count != 4) return std::nullopt;

    uint32_t m = mask_for_prefix(prefix_len);
    return CidrPrefix{addr & m, prefix_len};
}

const std::vector<CidrPrefix>& GeoBypassRouter::lan_ipv4_cidrs() {
    static const std::vector<CidrPrefix> cidrs = [] {
        std::vector<CidrPrefix> v;
        for (const char* s : {"10.0.0.0/8", "100.64.0.0/10", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16"}) {
            if (auto c = CidrPrefix::parse(s)) v.push_back(*c);
        }
        return v;
    }();
    return cidrs;
}

std::vector<CidrPrefix> GeoBypassRouter::load_country_cidrs(
    const std::string& region_id,
    const std::string& assets_dir) {
    std::string filename = region_to_filename(region_id);
    if (filename.empty()) return {};

    namespace fs = std::filesystem;
    std::vector<fs::path> candidates;
    if (!assets_dir.empty()) {
        candidates.push_back(fs::path(assets_dir) / "geoip" / filename);
        candidates.push_back(fs::path(assets_dir) / filename);
    }
    candidates.push_back(fs::current_path() / "geoip" / filename);
    candidates.push_back(fs::current_path() / "app" / "src" / "main" / "assets" / "geoip" / filename);

    for (const auto& p : candidates) {
        std::error_code ec;
        if (fs::exists(p, ec) && fs::is_regular_file(p, ec)) {
            std::ifstream in(p);
            if (!in) continue;
            std::vector<CidrPrefix> out;
            std::string line;
            while (std::getline(in, line)) {
                if (auto c = CidrPrefix::parse(line)) {
                    out.push_back(*c);
                }
            }
            LogRing::instance().append("GeoBypass", "Loaded " + std::to_string(out.size()) + " CIDRs from " + p.string());
            return out;
        }
    }

    LogRing::instance().append("GeoBypass", "No CIDR file found for region: " + region_id, "WARN");
    return {};
}

std::vector<CidrPrefix> GeoBypassRouter::build_exclusions(
    const std::vector<CidrPrefix>& country_cidrs,
    bool lan_bypass,
    size_t cap) {
    std::vector<CidrPrefix> out;
    std::unordered_set<CidrPrefix, CidrHash> seen;

    auto add = [&](const CidrPrefix& c) {
        if (out.size() >= cap) return;
        if (seen.insert(c).second) {
            out.push_back(c);
        }
    };

    if (lan_bypass) {
        for (const auto& c : lan_ipv4_cidrs()) add(c);
    }
    for (const auto& c : country_cidrs) add(c);
    return out;
}

std::vector<CidrPrefix> GeoBypassRouter::build_complement_routes(
    const std::vector<CidrPrefix>& country_cidrs,
    bool lan_bypass,
    size_t max_output_routes) {
    auto exclusions = build_exclusions(country_cidrs, lan_bypass, 512);
    if (exclusions.empty()) {
        return {CidrPrefix{0, 0}};
    }

    TrieNode trie(TrieState::Included);
    std::vector<CidrPrefix> last_safe{CidrPrefix{0, 0}};

    for (const auto& cidr : exclusions) {
        trie.exclude(cidr.network, cidr.prefix_len, 0);
        std::vector<CidrPrefix> candidate;
        trie.collect_included(0, 0, candidate);
        if (candidate.size() <= max_output_routes) {
            last_safe = std::move(candidate);
        } else {
            return last_safe.empty() ? std::vector<CidrPrefix>{CidrPrefix{0, 0}} : last_safe;
        }
    }
    return last_safe;
}

}  // namespace qobear
