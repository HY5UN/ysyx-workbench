#pragma once
#include <cstdint>
#include <vector>

// Key = line number for a cache, word PC for the BTB. Tree bits point to the
// next victim. As in PLRU.scala, replacement does not search for an invalid way.
template<class T>
class SetTable {
    struct Slot {
        uint32_t key = 0;
        bool valid = false;
        T value{};
    };
    unsigned ways, sets;
    std::vector<Slot> slots;
    std::vector<uint8_t> bits;

    unsigned victim(unsigned set) const {
        unsigned node = 0;
        while (node < ways - 1)
            node = 2 * node + 1 + bits[set * (ways - 1) + node];
        return node - (ways - 1);
    }
    void touch(unsigned set, unsigned way) {
        unsigned node = 0;
        for (unsigned mask = ways / 2; mask; mask >>= 1) {
            bool right = way & mask;
            bits[set * (ways - 1) + node] = !right;
            node = 2 * node + 1 + right;
        }
    }

public:
    SetTable(unsigned entries, unsigned ways)
        : ways(ways), sets(entries / ways), slots(entries), bits(entries - sets) {}

    T *lookup(uint32_t key, bool update = true) {
        unsigned set = key % sets;
        for (unsigned w = 0; w < ways; ++w) {
            auto &slot = slots[set * ways + w];
            if (slot.valid && slot.key == key) {
                if (update) touch(set, w);
                return &slot.value;
            }
        }
        return nullptr;
    }

    // A blocking cache cannot change its victim between eviction and refill.
    Slot &replacement(uint32_t key, bool update = false) {
        unsigned set = key % sets;
        unsigned way = victim(set);
        if (update) touch(set, way);
        return slots[set * ways + way];
    }
    void invalidate() {
        for (auto &slot : slots) slot.valid = false;
    }
    template<class F> void scan(F visit) {
        for (auto &slot : slots)
            if (slot.valid) visit(slot.key, slot.value);
    }
};
