#include "trap.h"

// 默认配置下每隔 64B 映射到同一组。三行依次写入会逐出第一行。
static volatile union {
  uint32_t word[4];
  uint16_t half[8];
  uint8_t byte[16];
} lines[9] __attribute__((aligned(64))) = {
  [0] = {.word = {0x12345678, 0xabcdef01, 0x87654321, 0x10203040}},
};

int main(void) {
  lines[0].byte[1] = 0xab;
  lines[0].half[3] = 0x89ab;
  lines[0].word[3] = 0x55667788;
  check(lines[0].word[0] == 0x1234ab78);
  check(lines[0].word[1] == 0x89abef01);

  lines[4].word[0] = 42;
  lines[8].word[0] = 43;
  check(lines[0].word[0] == 0x1234ab78);
  check(lines[0].word[1] == 0x89abef01);
  check(lines[0].word[2] == 0x87654321);
  check(lines[0].word[3] == 0x55667788);
  check(lines[4].word[0] == 42);
  check(lines[8].word[0] == 43);
  return 0;
}
