#pragma once
#include "config.h"
#include "memory.h"
#include "table.h"
#include <algorithm>

class Cache {
    struct Line {
        bool dirty = false;
        std::vector<u32> data;
    };
    CacheParams params;
    SetTable<Line> lines;

    unsigned writeback(Memory &mem, u32 key, Line &line) {
        if (!line.dirty) return 0;
        std::copy(line.data.begin(), line.data.end(), mem.block(key * params.blockBytes, words()));
        line.dirty = false;
        ++writebacks;
        return words() + 3; // mockSoC: route + AW + one W per word + B
    }

public:
    u64 misses = 0, writebacks = 0;
    explicit Cache(CacheParams p) : params(p), lines(p.bytes / p.blockBytes, p.ways) {}
    unsigned words() const { return params.blockBytes / 4; }

    u32 *lookup(u32 addr, bool touch, bool store = false) {
        auto *line = lines.lookup(addr / params.blockBytes, touch);
        if (!line) return nullptr;
        if (store) line->dirty = true;
        return &line->data[addr / 4 % words()];
    }

    unsigned miss(Memory &mem, u32 addr) {
        ++misses;
        auto &slot = lines.replacement(addr / params.blockBytes);
        unsigned delay = slot.valid ? writeback(mem, slot.key, slot.value) : 0;
        slot.valid = false;
        return delay;
    }

    void fill(Memory &mem, u32 addr) {
        u32 key = addr / params.blockBytes;
        auto &slot = lines.replacement(key);
        const auto *src = mem.block(key * params.blockBytes, words());
        slot.value.data.assign(src, src + words());
        slot.value.dirty = false;
        slot.key = key;
        slot.valid = true;
        // The replayed access, not the fill itself, updates PLRU.
    }

    void invalidate() { lines.invalidate(); }
    u64 clean(Memory &mem) {
        u64 delay = params.bytes / params.blockBytes; // scan one slot per clock
        lines.scan([&](u32 key, Line &line) { delay += writeback(mem, key, line); });
        return delay;
    }
};
