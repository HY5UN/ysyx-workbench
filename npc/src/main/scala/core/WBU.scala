package top
import chisel3._
import chisel3.util._

// CommitQ 只记录通路，以下公共字段由 EXU / LSU 随结果返回。
class WbuResult extends Bundle {
  val ctrl     = new CtrlBundle
  val rd       = UInt(5.W)
  val gprWdata = UInt(32.W)
  val pc       = UInt(32.W)
  val inst     = UInt(32.W)
  val debug    = Option.when(Sim.enabled)(new DebugInfo)
}

class WBU extends Module {
  val io = IO(new Bundle {
    val exu = Flipped(Decoupled(new ExuToWbu))
    val lsu = Flipped(Decoupled(new LsuToWbu))
    val cq  = Flipped(Decoupled(new CommitQIO))

    val rd       = Output(UInt(5.W))
    val wen      = Output(Bool())
    val wdata    = Output(UInt(32.W))
    val csrWen   = Output(Bool())
    val csrWaddr = Output(UInt(12.W))
    val csrWdata = Output(UInt(32.W))

    val wbuRedirectPc = Input(UInt(32.W))
    val excType       = Output(ExceptionType())
    val excValid      = Output(Bool())
    val excPc         = Output(UInt(32.W))
    val mret          = Output(Bool())

    val redirectEn = Output(Bool())
    val redirectPc = Output(UInt(32.W))
  })

  val fu      = io.cq.bits.fu
  val headExu = io.cq.valid && fu === Fu.EXU
  val headLsu = io.cq.valid && fu === Fu.LSU

  io.exu.ready := headExu
  io.lsu.ready := headLsu
  io.cq.ready  := io.exu.fire || io.lsu.fire
  val commit = io.cq.fire

  val result = Wire(new WbuResult)
  when(headLsu) {
    BundleConnect(io.lsu.bits, result)
  }.otherwise {
    BundleConnect(io.exu.bits, result)
  }

  val ctrl   = result.ctrl
  val normal = commit && !ctrl.excValid

  io.wen   := normal && ctrl.regWen
  io.rd    := result.rd
  io.wdata := result.gprWdata

  io.csrWen   := normal && headExu && ctrl.csrWen
  io.csrWaddr := result.inst(31, 20)
  io.csrWdata := io.exu.bits.csrWdata

  io.excValid := commit && ctrl.excValid
  io.excType  := ctrl.excType
  io.excPc    := result.pc
  io.mret     := normal && headExu && ctrl.mret

  io.redirectEn := io.excValid || io.mret
  io.redirectPc := io.wbuRedirectPc

  // difftest: 指令提交
  Difftest.commit(commit, result.pc, result.inst, result.debug)

  // 性能计数
  Perf.acc("instrs", commit) // stable 指标, 不可删除
  Perf.seq(
    "commit",
    commit,
    Seq(
      "r"      -> (ctrl.pcit === PfmCntInstType.R),
      "i"      -> (ctrl.pcit === PfmCntInstType.I),
      "load"   -> (ctrl.pcit === PfmCntInstType.L),
      "store"  -> (ctrl.pcit === PfmCntInstType.S),
      "branch" -> (ctrl.pcit === PfmCntInstType.B),
      "upper"  -> (ctrl.pcit === PfmCntInstType.U),
      "jump"   -> (ctrl.pcit === PfmCntInstType.J),
      "csr"    -> (ctrl.pcit === PfmCntInstType.CSR),
      "sys"    -> (ctrl.pcit === PfmCntInstType.SYS)
    )
  )
  Perf.acc("wbu_redirects", io.redirectEn) // 异常 / mret 引起的冲刷
}
