package top

import chisel3._
import chisel3.reflect.DataMirror
import chisel3.util.experimental.BoringUtils

import scala.collection.mutable.ListBuffer

/** 仿真用性能计数器 (参考香山 XSPerfAccumulate)
  *
  * 在任意模块中一行声明, 无需修改顶层或 C++:
  * {{{
  *   Perf.acc("lsu_reads", rFire)                       // 条件为真时 +1
  *   Perf.add("fetch_bytes", Mux(fire, n, 0.U))          // 按数值累加
  *   Perf.seq("commit", valid, Seq("load" -> isLoad))    // 生成 commit_load 等一组计数器
  *   Perf.param("icache_bytes", p.bytes)                // 报告一个微结构参数 (常量, 不产生硬件)
  * }}}
  *
  * 约定:
  *  - 名字为 snake_case 并带模块前缀, 重名在 elaboration 时报错
  *  - 不能在 when 块内调用, 条件直接写在参数里
  *  - 计数器只在性能计数窗口内累加; 窗口和保留计数器 cycles 由 collect 生成,
  *    instrs (提交指令数) 必须由某个模块声明
  *  - 一个计数的语义改变时改用新名字, 见 npc/resource/doc/perf-interface.md
  *  - 参数与计数器的名字空间相互独立, 参数名同样不随 Scala 字段名变化
  *
  * ENABLE_DPIC=0 (综合 / iverilog) 时所有调用为空操作, 不产生任何硬件.
  */
object Perf {
  val enabled: Boolean = sys.env.getOrElse("ENABLE_DPIC", "1") == "1"

  private val namePattern = "[a-z][a-z0-9_]*"
  private val reserved    = Set("cycles")
  private val entries     = ListBuffer.empty[(String, UInt)]
  private val params      = ListBuffer.empty[(String, BigInt)]

  def acc(name: String, cond: Bool): Unit = add(name, cond.asUInt)

  def add(name: String, inc: UInt): Unit = if (enabled) {
    require(name.matches(namePattern), s"perf counter '$name' must match $namePattern")
    require(!reserved.contains(name), s"perf counter '$name' is reserved")
    require(!entries.exists(_._1 == name), s"duplicate perf counter '$name'")
    val sig = WireDefault(inc).suggestName(s"perf_$name")
    entries += ((name, sig))
  }

  def param(name: String, value: BigInt): Unit = if (enabled) {
    require(name.matches(namePattern), s"perf param '$name' must match $namePattern")
    require(!params.exists(_._1 == name), s"duplicate perf param '$name'")
    require(value >= 0 && value.bitLength <= 64, s"perf param '$name' = $value does not fit in uint64")
    params += ((name, value))
  }

  def seq(prefix: String, valid: Bool, conds: Seq[(String, Bool)]): Unit =
    conds.foreach { case (name, cond) => acc(s"${prefix}_$name", valid && cond) }

  /** 在顶层所有子模块实例化之后调用一次.
    *
    * @param begin 性能计数窗口开始条件, 窗口一旦开启保持到仿真结束
    * @param dump  为真时把全部计数器通过 DPI-C perf_report(name, value) 报告给仿真器,
    *              全部参数通过 perf_param(name, value) 报告
    */
  def collect(begin: Bool, dump: Bool): Unit = if (enabled) {
    require(entries.exists(_._1 == "instrs"), "perf counter 'instrs' must be declared")

    val window = RegInit(false.B)
    when(begin) { window := true.B }
    val active = window || begin

    def counter(name: String, inc: UInt): (String, UInt) = {
      val cnt = RegInit(0.U(64.W)).suggestName(s"perf_cnt_$name")
      when(active) { cnt := cnt + inc }
      (name, cnt)
    }
    def tap(sig: UInt): UInt =
      if (DataMirror.isVisible(sig)) sig else BoringUtils.tapAndRead(sig)

    val counters = counter("cycles", 1.U) +: entries.toSeq.map { case (name, sig) => counter(name, tap(sig)) }
    val consts   = params.toSeq
    entries.clear()
    params.clear()

    val dumper = Module(new ysyx_26010036_PerfDump(counters.map(_._1), consts))
    dumper.io.dump := dump
    dumper.io.cnt  := VecInit(counters.map(_._2))
  }
}

class ysyx_26010036_PerfDump(names: Seq[String], params: Seq[(String, BigInt)]) extends ExtModule {
  val io = IO(new Bundle {
    val dump = Input(Bool())
    val cnt  = Input(Vec(names.size, UInt(64.W)))
  })

  private val ports = names.indices.map(i => s"    input [63:0] io_cnt_$i")
  private val calls = names.zipWithIndex.map { case (name, i) => s"""      perf_report("$name", io_cnt_$i);""" } ++
    params.map { case (name, value) => s"""      perf_param("$name", 64'd$value);""" }

  setInline(
    "ysyx_26010036_PerfDump.v",
    (Seq(
      "module ysyx_26010036_PerfDump (",
      ("    input        io_dump" +: ports).mkString(",\n"),
      ");",
      "  import \"DPI-C\" function void perf_report(input string name, input longint value);",
      "  import \"DPI-C\" function void perf_param(input string name, input longint value);",
      "",
      "  always @(*) begin",
      "    if (io_dump) begin"
    ) ++ calls ++ Seq(
      "    end",
      "  end",
      "endmodule",
      ""
    )).mkString("\n")
  )
}
