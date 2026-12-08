package top

import chisel3._
import chisel3.util._

class IDU2EXU extends ICA2IDU {
  val rd       = UInt(5.W)
  val imm      = UInt(32.W)
  // val pc4 = UInt(32.W)
  val gprWdata = UInt(32.W)

  val ctrl   = new CtrlBundle
  val rdata1 = UInt(32.W)
  val rdata2 = UInt(32.W)
  val op1    = UInt(32.W)
  val op2    = UInt(32.W)

}
class IDU extends Module {
  val io = IO(new Bundle {
    val in       = Flipped(Decoupled(new ICA2IDU))
    val out      = Decoupled(new IDU2EXU)
    val rs1      = Output(UInt(5.W))
    val rs2      = Output(UInt(5.W))
    val rdata1   = Input(UInt(32.W))
    val rdata2   = Input(UInt(32.W))
    val csrRdata = Input(UInt(32.W))

    val raw = new RAWIO
  })
  BundleConnect(io.in.bits, io.out.bits)

  val inst = io.in.bits.inst

  val rd  = inst(11, 7)
  val rs1 = inst(19, 15)
  val rs2 = inst(24, 20)

  val immI = inst(31, 20).asSInt.pad(32).asUInt
  val immS = Cat(inst(31, 25), inst(11, 7)).asSInt.pad(32).asUInt
  val immB = Cat(inst(31), inst(7), inst(30, 25), inst(11, 8), 0.U(1.W)).asSInt.pad(32).asUInt
  val immU = Cat(inst(31, 12), 0.U(12.W)).asSInt.pad(32).asUInt
  val immJ = Cat(inst(31), inst(19, 12), inst(20), inst(30, 21), 0.U(1.W)).asSInt.pad(32).asUInt

  val decodeTable = (
    RV32IDecode.table ++
      ZicsrDecode.table ++
      ZifenceiDecode.table ++
      PrivDecode.table ++
      RV32MDecode.table
  ).map { case (pat, c) => pat -> c.toList }.toArray

  val defaultCtrl = Ctrl(excValid = true.B, excType = ExceptionType.IllegalInstruction).toList
  val ctrlSignals = ListLookup(inst, defaultCtrl, decodeTable)

  val ctrl = Wire(new CtrlBundle)
  (ctrl.getElements.zip(ctrlSignals.reverse)).foreach { case (port, sig) =>
    port := sig.asTypeOf(port)
  }
  io.out.bits.ctrl := ctrl
  // imm
  io.out.bits.imm := DontCare
  switch(ctrl.immSel) {
    is(ImmSel.I) { io.out.bits.imm := immI }
    is(ImmSel.S) { io.out.bits.imm := immS }
    is(ImmSel.B) { io.out.bits.imm := immB }
    is(ImmSel.U) { io.out.bits.imm := immU }
    is(ImmSel.J) { io.out.bits.imm := immJ }
  }

  // op
  io.out.bits.op1 := DontCare
  switch(ctrl.op1Sel) {
    is(Op1Sel.RS1) { io.out.bits.op1 := io.rdata1 }
    is(Op1Sel.PC) { io.out.bits.op1 := io.in.bits.pc }
  }
  io.out.bits.op2 := DontCare
  switch(ctrl.op2Sel) {
    is(Op2Sel.RS2) { io.out.bits.op2 := io.rdata2 }
    is(Op2Sel.IMM) { io.out.bits.op2 := io.out.bits.imm }
    is(Op2Sel.CSR) { io.out.bits.op2 := io.csrRdata }
  }

  io.out.bits.gprWdata := DontCare
  switch(ctrl.rdSel) {
    is(RdSel.IMM) { io.out.bits.gprWdata := immU }
    is(RdSel.CSR) { io.out.bits.gprWdata := io.csrRdata }
  }

  io.rs1             := rs1
  io.rs2             := rs2
  io.out.bits.rd     := rd
  io.out.bits.pc     := io.in.bits.pc
  io.out.bits.rdata1 := io.rdata1
  io.out.bits.rdata2 := io.rdata2

  // RAW处理
  io.raw.rs1R := rs1 =/= 0.U && (
    ctrl.op1Sel === Op1Sel.RS1 ||
      ctrl.csrSel === CsrSel.RS1 ||
      ctrl.pcSel === PcSel.BRANCH ||
      ctrl.pcSel === PcSel.RS1
  )
  io.raw.rs2R := rs2 =/= 0.U && (
    ctrl.op2Sel === Op2Sel.RS2 ||
      ctrl.memWen ||
      ctrl.pcSel === PcSel.BRANCH
  )
  io.raw.csrR := ctrl.op2Sel === Op2Sel.CSR || ctrl.rdSel === RdSel.CSR

  io.out.valid := io.in.valid && !io.raw.stall
  io.in.ready  := !io.raw.stall

  // 性能计数
  Perf.acc("idu_empty", !io.in.valid) // 前端没有送来指令
  Perf.acc("idu_raw_stall", io.in.valid && io.raw.stall)
  Perf.acc("dbg_idu_raw_stall_bubble", !io.in.valid && io.raw.stall) // 气泡的残留译码结果触发的伪 RAW 阻塞

  when(io.in.bits.excValid) {
    io.out.bits.ctrl.excType  := io.in.bits.excType
    io.out.bits.ctrl.excValid := true.B
  }
}

class RAWIO extends Bundle {
  val rs1R = Output(Bool())
  val rs2R = Output(Bool())
  val csrR = Output(Bool())

  val stall = Input(Bool())

}
