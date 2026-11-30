package top

import chisel3.util.isPow2
import chisel3.util.log2Ceil

case class ICacheParams(
  bytes:      Int = 8192,
  blockBytes: Int = 64,
  ways: Int = 8) {
  require(blockBytes >= 4 && isPow2(blockBytes), "blockBytes must be a power of 2 and at least 4")
  require(isPow2(ways), "PLRU 实现要求 ways 为 2 的幂")
  require(bytes % (blockBytes * ways) == 0, "bytes must be a multiple of blockBytes * ways")
  require(isPow2(bytes / blockBytes / ways), "number of sets must be a power of 2")

  def blocks:        Int = bytes / blockBytes
  def sets:          Int = blocks / ways
  def wordsPerBlock: Int = blockBytes / 4
  def offsetLen:     Int = log2Ceil(blockBytes)
  def indexLen:      Int = log2Ceil(sets)
}

case class BTBParams(
  numEntries: Int = 32,
  assoc: Int = 8) {
  def numGroups: Int = numEntries / assoc
  def indexLen:  Int = log2Ceil(numGroups)
  def tagWidth:  Int = 32 - (indexLen + 2)
}

case class CoreParams(
  icache: ICacheParams = ICacheParams(),
  btb:    BTBParams = BTBParams())
