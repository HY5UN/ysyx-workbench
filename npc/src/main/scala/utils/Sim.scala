package top

import chisel3._
import chisel3.reflect.DataMirror
import chisel3.util.experimental.BoringUtils

/** 仿真专用基础设施的公共部分 (Perf, Difftest).
  *
  * ENABLE_DPIC=0 (综合 / iverilog) 时所有仿真专用的信号、字段和模块都不生成.
  */
object Sim {
  val enabled: Boolean = sys.env.getOrElse("ENABLE_DPIC", "1") == "1"

  /** 在收集点读取子模块内部登记的信号; 同一模块内可见时直接使用 */
  def tap[T <: Data](sig: T): T =
    if (DataMirror.isVisible(sig)) sig else BoringUtils.tapAndRead(sig)
}
