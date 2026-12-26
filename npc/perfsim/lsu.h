#pragma once
#include "cache.h"

class LSU {
    enum State { Idle, Request, Writeback, Refill, Replay, Done } state = Idle;
    u32 addr = 0;
    u64 until = 0;

    bool mmio(Flight &x, u64 now) const {
        if (addr == 0x10000000 && x.ins.store()) {
            std::putchar(x.b & 255);
            x.ready = now + 5;
            return true;
        }
        if ((addr == 0x0200bff8 || addr == 0x0200bffc) && !x.ins.store() && x.ins.f3() == 2) {
            // CLINT samples mtime on the R handshake.
            x.value = (now + 2) >> ((addr & 4) ? 32 : 0);
            x.ready = now + 3;
            return true;
        }
        return false;
    }

public:
    Cache cache;
    u64 reads = 0, writes = 0, accesses = 0, readCycles = 0, writeCycles = 0;
    explicit LSU(CacheParams p) : cache(p) {}

    unsigned requestWords() const { return state == Refill ? cache.words() : 0; }
    void complete(Memory &mem) {
        cache.fill(mem, addr);
        state = Replay;
    }
    void retire() { state = Idle; }

    void tick(Flight &x, Memory &mem, u64 now, bool allowed) {
        const Inst &ins = x.ins;
        if (state == Idle) {
            if (!allowed) return;
            u32 off = ins.store() ? (ins.f7() << 5 | (ins.bits >> 7 & 31)) : ins.bits >> 20;
            addr = x.a + sext(off, 12);
            state = Request;
            return;
        }

        // Count LSU.sReq and sResp through the response handshake.
        if (now <= x.ready) ++(ins.store() ? writeCycles : readCycles);
        if (state == Writeback && now == until) state = Refill;
        if (state != Request && state != Replay) return;
        unsigned f = ins.f3(), width = 8 << (f & 3);
        if (f > 5 || f == 3 || (ins.store() && f > 2)) ins.illegal();
        if (addr & (width / 8 - 1)) throw std::runtime_error("unaligned access");
        if (state == Request) {
            ++(ins.store() ? writes : reads);
            if (mmio(x, now)) {
                state = Done;
                return;
            }
            ++accesses;
        }
        auto *word = cache.lookup(addr, true, ins.store());
        if (!word) {
            unsigned delay = cache.miss(mem, addr);
            until = now + delay;
            state = delay ? Writeback : Refill;
            return;
        }
        unsigned shift = (addr & 3) * 8;
        u32 mask = UINT32_MAX >> (32 - width);
        if (ins.store()) {
            *word = (*word & ~(mask << shift)) | ((x.b & mask) << shift);
        } else {
            x.value = (*word >> shift) & mask;
            if (f < 4) x.value = sext(x.value, width);
        }
        x.ready = now + 1;
        state = Done;
    }
};
