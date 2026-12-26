#pragma once
#include <cstdint>
#include <cstdio>
#include <stdexcept>

using u32 = uint32_t;
using i32 = int32_t;
using u64 = uint64_t;

inline u32 sext(u32 x, unsigned bits) {
    return i32(x << (32 - bits)) >> (32 - bits);
}

// Decode only identifies operands and the target unit. No architectural state here.
struct Inst {
    u32 pc = 0, bits = 0;
    bool predicted = false;
    u32 op() const { return bits & 127; }
    u32 f3() const { return bits >> 12 & 7; }
    u32 f7() const { return bits >> 25; }
    bool mem() const { return op() == 3 || op() == 0x23; }
    bool store() const { return op() == 0x23; }
    bool mdu() const { return op() == 0x33 && f7() == 1; }
    bool fencei() const { return op() == 0x0f && f3() == 1; }
    unsigned rd() const {
        return store() || op() == 0x63 || op() == 0x0f ? 0 : bits >> 7 & 31;
    }
    unsigned rs1() const {
        return mem() || op() == 0x33 || op() == 0x13 || op() == 0x63 || op() == 0x67
               ? bits >> 15 & 31 : 0;
    }
    unsigned rs2() const {
        return store() || op() == 0x33 || op() == 0x63 ? bits >> 20 & 31 : 0;
    }
    [[noreturn]] void illegal() const {
        std::fprintf(stderr, "Unsupported instruction %08x at %08x\n", bits, pc);
        throw std::runtime_error("illegal instruction");
    }
};

struct Flight {
    Inst ins;
    u32 a, b;
    u64 start;
    u64 ready = UINT64_MAX;
    u32 value = 0, target = 0;
    bool taken = false;

    u32 muldiv() const {
        // Widen signed division to handle INT_MIN / -1 without host overflow.
        const int64_t x = i32(a), y = i32(b);
        switch (ins.f3()) {
        case 0: return a * b;
        case 1: return u64(x * y) >> 32;
        case 2: return u64(x * b) >> 32;
        case 3: return (u64(a) * b) >> 32;
        case 4: return b ? u32(x / y) : UINT32_MAX;
        case 5: return b ? a / b : UINT32_MAX;
        case 6: return b ? u32(x % y) : a;
        default: return b ? a % b : a;
        }
    }

    // Called in EXU, once per dynamic instruction. Only commit writes the GPRs.
    void execute() {
        const u32 i = ins.bits, pc = ins.pc, f = ins.f3();
        const u32 imm = sext(i >> 20, 12);
        ready = start;
        target = pc + 4;
        switch (ins.op()) {
        case 0x37: value = i & ~4095u; return;
        case 0x17: value = pc + (i & ~4095u); return;
        case 0x6f:
            value = pc + 4;
            target = pc + sext((i >> 31 << 20) | (i & 0xff000) |
                               (i >> 9 & 0x800) | (i >> 20 & 0x7fe), 21);
            return;
        case 0x67:
            if (f) ins.illegal();
            value = pc + 4;
            target = (a + imm) & ~1u;
            return;
        case 0x63:
            target = pc + sext((i >> 31 << 12) | (i << 4 & 0x800) |
                               (i >> 20 & 0x7e0) | (i >> 7 & 0x1e), 13);
            switch (f) {
            case 0: taken = a == b; return;
            case 1: taken = a != b; return;
            case 4: taken = i32(a) < i32(b); return;
            case 5: taken = i32(a) >= i32(b); return;
            case 6: taken = a < b; return;
            case 7: taken = a >= b; return;
            default: ins.illegal();
            }
        case 0x13: case 0x33: {
            if (ins.mdu()) {
                ready += f < 4 ? 1 : 33;
                value = muldiv();
                return;
            }
            bool reg = ins.op() == 0x33;
            bool alt = ins.f7() == 32 && (f == 5 || (reg && f == 0));
            if ((reg || f == 1 || f == 5) && ins.f7() && !alt) ins.illegal();
            u32 rhs = reg ? b : imm;
            switch (f) {
            case 0: value = alt ? a - rhs : a + rhs; break;
            case 1: value = a << (rhs & 31); break;
            case 2: value = i32(a) < i32(rhs); break;
            case 3: value = a < rhs; break;
            case 4: value = a ^ rhs; break;
            case 5: value = alt ? i32(a) >> (rhs & 31) : a >> (rhs & 31); break;
            case 6: value = a | rhs; break;
            case 7: value = a & rhs; break;
            }
            return;
        }
        default:
            if (i != 0x00100073 && !ins.fencei()) ins.illegal();
        }
    }
};
