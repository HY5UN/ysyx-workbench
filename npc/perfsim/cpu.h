#pragma once
#include "frontend.h"
#include "lsu.h"

class CPU {
    Memory mem;
    Frontend front;
    LSU lsu;
    ReadBus bus;
    u32 reg[32]{};
    // In-order queue. At most one instruction occupies each of EXU and LSU.
    Flight q[2]{};
    int count = 0;
    u64 cycles = 0, instrs = 0, branches = 0, mispredicts = 0, redirects = 0;

    bool operand(unsigned r, u32 &value) const {
        for (int i = count - 1; i >= 0 && r; --i) {
            if (q[i].ins.rd() == r) {
                value = q[i].value;
                return q[i].ready <= cycles;
            }
        }
        value = reg[r];
        return true;
    }
    void issue() {
        if (!front.decode || count == 2) return;
        if (count && q[0].ins.mem() == front.decode->mem()) return;
        u32 a, b;
        if (!operand(front.decode->rs1(), a) || !operand(front.decode->rs2(), b)) return;
        q[count++] = {*front.decode, a, b, cycles + 1};
        front.decode.reset();
    }
    bool commit() {
        Flight x = q[0];
        if (--count) q[0] = q[1];
        ++instrs;
        if (x.ins.rd()) reg[x.ins.rd()] = x.value;
        if (x.ins.mem()) lsu.retire();
        if (x.ins.op() == 0x63) {
            ++branches;
            front.btb.observe(x);
            if (x.taken == x.ins.predicted) return false;
            ++mispredicts;
            if (!x.taken) x.target = x.ins.pc + 4;
        } else if (x.ins.fencei()) {
            front.fence(cycles + 1 + lsu.cache.clean(mem));
        } else if (x.ins.op() != 0x6f && x.ins.op() != 0x67) {
            return false;
        }
        ++redirects;
        count = 0;
        front.redirect(x.target);
        return true;
    }

    void execute() {
        for (int i = 0; i < count; ++i) {
            Flight &x = q[i];
            if (x.ins.mem()) lsu.tick(x, mem, cycles, i == 0 || q[0].ins.mdu());
            else if (x.start == cycles) x.execute();
        }
    }

public:
    CPU(const char *path, const Config &p) : mem(path), front(p), lsu(p.dcache) {}

    void run() {
        for (; cycles < 1000000000; ++cycles) {
            // Sample requests and BTB before this clock's misses and redirects.
            auto done = bus.tick(front.requestWords(), lsu.requestWords());
            front.predict();
            execute();

            bool flush = false;
            if (count && q[0].ready <= cycles) {
                // Perf.collect samples just before the ebreak edge.
                if (q[0].ins.bits == 0x00100073) {
                    if (reg[10]) throw std::runtime_error("bad trap");
                    return;
                }
                flush = commit();
            }
            if (!flush) issue();
            front.tick(mem, cycles, flush);
            // Refilled lines become visible next cycle.
            if (done == ReadBus::IFU) front.complete(mem);
            if (done == ReadBus::LSU) lsu.complete(mem);
        }
        throw std::runtime_error("cycle limit reached");
    }

    std::map<std::string, u64> counters() const {
        return {{"cycles", cycles}, {"instrs", instrs}, {"ifu_fetched", front.fetched},
                {"icache_misses", front.cache.misses}, {"icache_refill_cycles", front.busy},
                {"bp_branches", branches}, {"bp_mispredicts", mispredicts},
                {"exu_redirects", redirects}, {"lsu_reads", lsu.reads}, {"lsu_writes", lsu.writes},
                {"lsu_read_cycles", lsu.readCycles}, {"lsu_write_cycles", lsu.writeCycles},
                {"dcache_accesses", lsu.accesses}, {"dcache_misses", lsu.cache.misses},
                {"dcache_writebacks", lsu.cache.writebacks}};
    }
};
