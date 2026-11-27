package top

import chisel3._
import chisel3.util._

/** 随指令在流水线中传递的调试信息, 只用于 difftest / trace, 硬件功能不得使用.
  *
  * 流水线 Bundle 中以 `val debug = Option.when(Sim.enabled)(new DebugInfo)` 出现,
  * 由 BundleConnect 逐级传递; 需要填写的级在 BundleConnect 之后用 `debug.foreach` 覆盖.
  * 新增字段时同步修改 ysyx_26010036_Difftest 中的 dpic_commit 与 C++ 侧签名.
  */
class DebugInfo extends Bundle {
  val tag       = UInt(8.W) // IFU 取指序号, 用于报错时定位
  val memAddr   = UInt(32.W)
  val memRdata  = UInt(32.W)
  val memWdata  = UInt(32.W)
  val memRValid = Bool()
  val memWValid = Bool()
}

class CommitInfo extends Bundle {
  val valid = Bool()
  val pc    = UInt(32.W)
  val inst  = UInt(32.W)
  val debug = new DebugInfo
}

/** difftest 信号登记 (参考香山 DifftestModule).
  *
  * 各模块在内部登记, 不需要为调试增加端口:
  * {{{
  *   Difftest.commit(valid, pc, inst, debug)   // WBU: 指令提交
  *   Difftest.gpr(regFile)                     // RegFile: 通用寄存器
  *   Difftest.csr(Seq(mepc, mstatus, ...))     // CSRFile: 顺序即 C++ 侧 csr[] 下标
  * }}}
  * 顶层在所有子模块实例化之后调用一次 collect.
  *
  * 与 Perf 不同, difftest 没有窗口: 从复位后第一条提交的指令开始, 每次提交都报告.
  */
object Difftest {
  private var commitSig: Option[CommitInfo] = None
  private var gprSig:    Option[Vec[UInt]]  = None
  private var csrSig:    Option[Vec[UInt]]  = None

  def commit(valid: Bool, pc: UInt, inst: UInt, debug: Option[DebugInfo]): Unit = if (Sim.enabled) {
    require(commitSig.isEmpty, "Difftest.commit declared twice")
    val c = Wire(new CommitInfo).suggestName("difftest_commit")
    c.valid := valid
    c.pc    := pc
    c.inst  := inst
    c.debug := debug.get
    commitSig = Some(c)
  }

  def gpr(regs: Vec[UInt]): Unit = if (Sim.enabled) {
    require(gprSig.isEmpty, "Difftest.gpr declared twice")
    gprSig = Some(WireDefault(regs).suggestName("difftest_gpr"))
  }

  def csr(regs: Seq[UInt]): Unit = if (Sim.enabled) {
    require(csrSig.isEmpty, "Difftest.csr declared twice")
    csrSig = Some(WireDefault(VecInit(regs)).suggestName("difftest_csr"))
  }

  /** @param ebreak 为真时结束仿真 (组合逻辑, 当拍报告) */
  def collect(ebreak: Bool): Unit = if (Sim.enabled) {
    val c   = Sim.tap(commitSig.getOrElse(throw new IllegalStateException("Difftest.commit not declared")))
    val gpr = Sim.tap(gprSig.getOrElse(throw new IllegalStateException("Difftest.gpr not declared")))
    val csr = Sim.tap(csrSig.getOrElse(throw new IllegalStateException("Difftest.csr not declared")))
    commitSig = None
    gprSig    = None
    csrSig    = None

    val dt = Module(new ysyx_26010036_Difftest(gpr.length, csr.length))
    dt.io.ebreak   := ebreak
    dt.io.ebreakPc := c.pc
    // 提交信息延迟一拍: 寄存器在提交那拍的时钟沿写入, 下一拍读到的 GPR / CSR 即执行后的状态
    dt.io.step  := RegNext(c.valid, false.B)
    dt.io.pc    := RegEnable(c.pc, c.valid)
    dt.io.inst  := RegEnable(c.inst, c.valid)
    dt.io.debug := RegEnable(c.debug, c.valid)
    dt.io.gpr   := gpr
    dt.io.csr   := csr
  }
}

class ysyx_26010036_Difftest(nGpr: Int, nCsr: Int) extends ExtModule {
  val io = IO(new Bundle {
    val ebreak   = Input(Bool())
    val ebreakPc = Input(UInt(32.W))
    val step     = Input(Bool())
    val pc       = Input(UInt(32.W))
    val inst     = Input(UInt(32.W))
    val debug    = Input(new DebugInfo)
    val gpr      = Input(Vec(nGpr, UInt(32.W)))
    val csr      = Input(Vec(nCsr, UInt(32.W)))
  })

  private def port(name: String, width: Int): String = {
    val range = if (width == 1) "" else s"[${width - 1}:0]"
    "    input " + range.padTo(7, ' ') + name
  }

  private val ports =
    Seq(port("io_ebreak", 1), port("io_ebreakPc", 32), port("io_step", 1), port("io_pc", 32), port("io_inst", 32)) ++
      new DebugInfo().elements.toSeq.map { case (n, d) => port(s"io_debug_$n", d.getWidth) } ++
      (0 until nGpr).map(i => port(s"io_gpr_$i", 32)) ++
      (0 until nCsr).map(i => port(s"io_csr_$i", 32))

  private val regCalls =
    (0 until nGpr).map(i => s"      dpic_gpr($i, io_gpr_$i);") ++
      (0 until nCsr).map(i => s"      dpic_csr($i, io_csr_$i);")

  setInline(
    "ysyx_26010036_Difftest.v",
    (Seq(
      "module ysyx_26010036_Difftest (",
      ports.mkString(",\n"),
      ");",
      "  import \"DPI-C\" function void dpic_ebreak(input int pc);",
      "  import \"DPI-C\" function void dpic_gpr(input int idx, input int value);",
      "  import \"DPI-C\" function void dpic_csr(input int idx, input int value);",
      "  import \"DPI-C\" function void dpic_commit(",
      "    input int pc, input int inst, input byte tag,",
      "    input int mem_addr, input int mem_rdata, input int mem_wdata,",
      "    input bit mem_rvalid, input bit mem_wvalid);",
      "  import \"DPI-C\" function void dpic_inst_finish();",
      "",
      "  always @(*) begin",
      "    if (io_ebreak) dpic_ebreak(io_ebreakPc);",
      "    if (io_step) begin"
    ) ++ regCalls ++ Seq(
      "      dpic_commit(io_pc, io_inst, io_debug_tag,",
      "                  io_debug_memAddr, io_debug_memRdata, io_debug_memWdata,",
      "                  io_debug_memRValid, io_debug_memWValid);",
      "      dpic_inst_finish();",
      "    end",
      "  end",
      "endmodule",
      ""
    )).mkString("\n")
  )
}
