#pragma once
#include "rv32.h"
#include <fstream>
#include <vector>

constexpr u32 base = 0x80000000;

class Memory {
    std::vector<u32> ram;

public:
    explicit Memory(const char *path) : ram((64 << 20) / sizeof(u32)) {
        std::ifstream file(path, std::ios::binary | std::ios::ate);
        auto size = file.tellg();
        if (size <= 0 || size > std::streamoff(ram.size() * sizeof(u32)) ||
            !file.seekg(0).read(reinterpret_cast<char *>(ram.data()), size))
            throw std::runtime_error("invalid image");
    }
    u32 *block(u32 addr, unsigned words) {
        unsigned index = (addr - base) / 4;
        if (index >= ram.size() || words > ram.size() - index)
            throw std::runtime_error("address outside NPC RAM");
        return ram.data() + index;
    }
};

// One read burst at a time. Switching the arbiter owner costs a cycle.
class ReadBus {
public:
    enum Owner { None, IFU, LSU };

    // Zero words means no request. Sample both ports before advancing the CPU.
    Owner tick(unsigned iWords, unsigned dWords) {
        if (!remaining) {
            if (!iWords && !dWords) return None;
            const Owner next = iWords ? IFU : LSU;
            // Once the arbiter starts switching it cannot reconsider the grant.
            unsigned switchCycles = owner != next;
            owner = next;
            remaining = switchCycles + 2 + 2 * (owner == IFU ? iWords : dWords);
        }
        return --remaining == 0 ? owner : None;
    }

private:
    Owner owner = IFU;
    unsigned remaining = 0;
};
