#pragma once
#include <charconv>
#include <map>
#include <stdexcept>
#include <string>

struct CacheParams {
    unsigned bytes = 128, blockBytes = 16, ways = 2;

    void validate(const char *name) const {
        // All three fields have already been checked for powers of two.
        if (blockBytes < 4 || blockBytes > 1024 || ways > bytes / blockBytes)
            throw std::invalid_argument(std::string(name) +
                " requires 4..1024 bytes per block and at least one complete set");
    }
};

struct Config {
    CacheParams icache, dcache;
    unsigned btbEntries = 4, btbWays = 4;

    // The CLI, --defaults, DSE and RTL Perf.param use the same names.
    std::map<std::string, unsigned *> fields() {
        return {{"icache_bytes", &icache.bytes}, {"icache_block_bytes", &icache.blockBytes},
                {"icache_ways", &icache.ways}, {"dcache_bytes", &dcache.bytes},
                {"dcache_block_bytes", &dcache.blockBytes}, {"dcache_ways", &dcache.ways},
                {"btb_entries", &btbEntries}, {"btb_ways", &btbWays}};
    }

    void set(const std::string &arg) {
        const auto pos = arg.find('=');
        auto params = fields();
        auto it = params.find(arg.substr(0, pos));
        if (pos == std::string::npos || it == params.end())
            throw std::invalid_argument("unknown parameter: " + arg);
        const char *end = arg.data() + arg.size();
        unsigned n = 0;
        auto result = std::from_chars(arg.data() + pos + 1, end, n);
        if (result.ec != std::errc{} || result.ptr != end || !n || (n & (n - 1)))
            throw std::invalid_argument("expected a positive power of two: " + arg);
        *it->second = n;
    }

    void validate() const {
        icache.validate("ICache");
        dcache.validate("DCache");
        if (btbWays > btbEntries)
            throw std::invalid_argument("BTB ways exceed entries");
    }
};
