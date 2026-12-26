package top

import chisel3.util.isPow2
import chisel3.util.log2Ceil
import firtoolresolver.shaded.coursier.core.Repository.Complete.CompletingOrgException
import addition.prefixadder.PrefixSum
import addition.prefixadder.common.BrentKungSum

object CoreConsts {
  val XLEN = 32
}

case class ICacheParams(
  bytes:      Int = 128,
  blockBytes: Int = 16,
  ways: Int = 2) {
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

case class DCacheParameters(
  bytes:      Int = 128,
  blockBytes: Int = 16,
  ways:       Int = 2) {
  require(blockBytes >= 4 && isPow2(blockBytes), "blockBytes must be a power of 2 and at least 4")
  require(wordsPerBlock <= 256, "a DCache line must fit in one AXI4 INCR burst")
  require(ways > 0 && isPow2(ways), "ways must be a positive power of 2")
  require(bytes > 0 && bytes % blockBytes == 0, "bytes must be a positive multiple of blockBytes")
  require(blocks % ways == 0, "number of blocks must be a multiple of ways")
  require(isPow2(sets), "number of sets must be a power of 2")

  def blocks:        Int = bytes / blockBytes
  def sets:          Int = blocks / ways
  def wordsPerBlock: Int = blockBytes / 4
  def offsetLen:     Int = log2Ceil(blockBytes)
  def indexLen:      Int = log2Ceil(sets)
  def tagWidth:      Int = CoreConsts.XLEN - offsetLen - indexLen
}

case class BTBParams(
  numEntries: Int = 4,
  assoc: Int = 4) {
  def numGroups: Int = numEntries / assoc
  def indexLen:  Int = log2Ceil(numGroups)
  def tagWidth:  Int = 32 - (indexLen + 2)
}

case class MDUParams(
  radixLog2:  Int = 2,
  sumUpAdder: PrefixSum = BrentKungSum,
  pipeAt: Seq[Int] = Seq(2)) {
  def mulWidth = CoreConsts.XLEN + 1
  def mulTreeDepth: Int = radixLog2 match {
    case 2     => 4
    case 3 | 4 => 3
  }

  require(Seq(2, 3, 4).contains(radixLog2), "radixLog2 只支持 2/3/4")
  require(pipeAt.forall(d => d >= 0 && d < mulTreeDepth), s"pipeAt 的每个元素必须在 [0, $mulTreeDepth) 内，当前为 $pipeAt")
  require(pipeAt.distinct.size == pipeAt.size, s"pipeAt 有重复元素：$pipeAt")

  def nStages = pipeAt.size
}

case class CoreParams(
  xlen:   Int = CoreConsts.XLEN,
  icache: ICacheParams = ICacheParams(),
  btb:    BTBParams = BTBParams(),
  mdu:    MDUParams = MDUParams(),
  dcache: DCacheParameters = DCacheParameters())
