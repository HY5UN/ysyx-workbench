package top

import chisel3.util.isPow2
import chisel3.util.log2Ceil

/** 微结构参数, 在 elaboration 时确定.
  *
  * 所有可调参数集中在这里定义, 默认值即当前设计点; 设计空间探索时在 Elaborate 中 构造另一组 CoreParams 即可. 参数的合法性检查写在对应的 case class 中.
  *
  * 需要写入性能数据的参数, 由使用它的模块通过 Perf.param 报告.
  */
case class ICacheParams(
  bytes:      Int = 32,
  blockBytes: Int = 16,
  ways: Int = 1) {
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
  numEntries: Int = 4,
  assoc: Int = 4) {
  def numGroups: Int = numEntries / assoc
  def indexLen:  Int = log2Ceil(numGroups)
  def tagWidth:  Int = 32 - (indexLen + 2)
}

case class CoreParams(
  icache: ICacheParams = ICacheParams(),
  btb:    BTBParams = BTBParams())
