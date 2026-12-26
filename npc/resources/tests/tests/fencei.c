#include "trap.h"

// Patch one word in a cached function, then fetch the modified instruction.
static volatile uint32_t code[4] __attribute__((aligned(16))) = {
    0x00100513, // addi a0, zero, 1
    0x00008067, // jalr zero, 0(ra)
};

int main(void) {
  int (*run)(void) = (int (*)(void))code;
  check(run() == 1);
  code[0] = 0x02a00513; // addi a0, zero, 42
  asm volatile("fence.i" ::: "memory");
  check(run() == 42);
  return 0;
}
