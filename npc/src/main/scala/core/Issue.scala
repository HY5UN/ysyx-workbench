package top

import chisel3._
import chisel3.util._

class IssToExu extends WbuResult {
  val op1, op2       = UInt(32.W)
  val rdata1, rdata2 = UInt(32.W)
  val imm            = UInt(32.W)
  val branchPreTaken = Bool()
}

class IssToLsu extends Bundle {
  val ctrl    = new CtrlBundle
  val rd      = UInt(5.W)
  val pc      = UInt(32.W)
  val inst    = UInt(32.W)
  val debug   = Option.when(Sim.enabled)(new DebugInfo)
  val memAddr = UInt(32.W)
  val rdata2  = UInt(32.W)
}

class Issue extends Module {
  val io = IO(new Bundle {
    val in  = Flipped(Decoupled(new IDU2ISS))
    val exu = Decoupled(new IssToExu)
    val lsu = Decoupled(new IssToLsu)
    val cq  = Decoupled(new CommitQIO)
  })

  val in    = io.in.bits
  val fu    = in.ctrl.fu
  val toExu = fu === Fu.EXU
  val toLsu = fu === Fu.LSU

  BundleConnect(in, io.exu.bits)
  BundleConnect(in, io.lsu.bits)
  io.lsu.bits.memAddr := in.op1 + in.op2
  io.cq.bits.fu       := fu

  // 两个接收端互相检查 ready，保证目标通路和 CQ 同拍接收。
  val fuReady = (toExu && io.exu.ready) || (toLsu && io.lsu.ready)
  io.exu.valid := io.in.valid && toExu && io.cq.ready
  io.lsu.valid := io.in.valid && toLsu && io.cq.ready
  io.cq.valid  := io.in.valid && fuReady
  io.in.ready  := fuReady && io.cq.ready
}

class CommitQIO extends Bundle {
  val fu = Fu()
}

class CommitQ extends Module {
  val io = IO(new Bundle {
    val in    = Flipped(Decoupled(new CommitQIO))
    val out   = Decoupled(new CommitQIO)
    val flush = Input(Bool())
  })

  val fifo = Module(new Queue(new CommitQIO, entries = 2, pipe = true, hasFlush = true))
  fifo.io.enq       <> io.in
  io.out            <> fifo.io.deq
  fifo.io.flush.get := io.flush
}
