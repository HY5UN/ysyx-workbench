#pragma once
#include "cache.h"
#include <algorithm>
#include <optional>

class Predictor {
    struct Entry { u32 target = 0; int history = 0; };
    SetTable<Entry> table;
    bool update = false;
    std::optional<Flight> branch;

    void train(const Flight &x) {
        const u32 key = x.ins.pc / 4;
        if (auto *hit = table.lookup(key)) {
            hit->history = std::clamp(hit->history + (x.taken ? 1 : -1), 0, 3);
        } else if (x.taken) {
            table.replacement(key, true) = {key, true, {x.target, 2}};
        }
    }

public:
    explicit Predictor(const Config &p) : table(p.btbEntries, p.btbWays) {}
    void observe(const Flight &x) { branch = x; }
    void redirect() { update = true; }

    // IFU.scala updates the last observed branch on the clock after a redirect.
    // The single BTB port blocks prediction during that update.
    std::optional<u32> tick(u32 pc) {
        if (update) {
            update = false;
            if (branch) train(*branch);
            branch.reset();
        } else if (auto *hit = table.lookup(pc / 4)) {
            if (hit->history >= 2) return hit->target;
        }
        return {};
    }
};

class Frontend {
    u32 pc = base;
    std::optional<Inst> fetch;
    std::optional<u32> target;
    bool refill = false;
    u64 resume = 0;

public:
    Predictor btb;
    Cache cache;
    std::optional<Inst> decode;
    u64 busy = 0, fetched = 0;
    explicit Frontend(const Config &p) : btb(p), cache(p.icache) {}

    unsigned requestWords() const { return refill ? cache.words() : 0; }
    void complete(Memory &mem) {
        if (fetch) cache.fill(mem, fetch->pc);
        refill = false;
    }
    void redirect(u32 next) {
        pc = next;
        btb.redirect();
        fetch.reset(); // outstanding burst still drains
        decode.reset();
    }
    void fence(u64 until) {
        cache.invalidate();
        resume = until;
    }

    void predict() { target = btb.tick(pc); }
    void tick(Memory &mem, u64 now, bool flush) {
        if (refill) ++busy;
        if (flush || refill || now < resume) return;
        if (fetch) {
            auto *word = cache.lookup(fetch->pc, !decode);
            if (!word) {
                cache.miss(mem, fetch->pc);
                refill = true;
                return;
            }
            if (decode) return;
            ++fetched;
            fetch->bits = *word;
            decode = fetch;
        }
        fetch = Inst{pc, 0, target.has_value()};
        pc = target.value_or(pc + 4);
    }
};
