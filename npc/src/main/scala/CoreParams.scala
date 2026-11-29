package top

import chisel3.util.isPow2

/** 微结构参数, 在 elaboration 时确定.
  *
  * 所有可调参数集中在这里定义, 默认值即当前设计点; 设计空间探索时在 Elaborate 中
  * 构造另一组 CoreParams 即可. 参数的合法性检查写在对应的 case class 中.
  *
  * 需要写入性能数据的参数, 由使用它的模块通过 Perf.param 报告
  * (见 npc/resource/doc/perf-interface.md).
  */
case class ICacheParams(
  bytes:      Int = 128, 
  blockBytes: Int = 16,
  ways:       Int = 2) {
  require(blockBytes >= 4 && isPow2(blockBytes), "blockBytes must be a power of 2 and at least 4")
  require(isPow2(ways), "PLRU 实现要求 ways 为 2 的幂")
  require(bytes % (blockBytes * ways) == 0, "bytes must be a multiple of blockBytes * ways")
  require(isPow2(bytes / blockBytes / ways), "number of sets must be a power of 2")

  def blocks: Int = bytes / blockBytes
  def sets:   Int = blocks / ways
}

case class CoreParams(
  icache: ICacheParams = ICacheParams())
