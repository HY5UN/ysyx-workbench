package top

import chisel3._
import chisel3.util._

class RegFile extends Module {
  val io = IO(new Bundle {
    val raddr1 = Input(UInt(5.W))
    val raddr2 = Input(UInt(5.W))
    val rdata1 = Output(UInt(32.W))
    val rdata2 = Output(UInt(32.W))
    val waddr  = Input(UInt(5.W))
    val wdata  = Input(UInt(32.W))
    val wen    = Input(Bool())
  })


  val regFile = Reg(Vec(32, UInt(32.W)))


  when(io.wen) {
    regFile(io.waddr) := io.wdata
  }
  regFile(0) := 0.U
  io.rdata1 := regFile(io.raddr1)
  io.rdata2 := regFile(io.raddr2)

  Difftest.gpr(regFile)
}
