package top

import chisel3._
import chisel3.util._

class IFU() extends Module {
  val io    = IO(new Bundle {
    val req  = Decoupled(new MemReq)
    val resp = Flipped(Decoupled(new MemResp))
    val out  = Decoupled(new ICA2IDU)
    val in   = Flipped(Decoupled(new IFU2ICA))

    val flush = Input(Bool())
  })
  val valid = RegInit(false.B)
  val in    = RegEnable(io.in.bits, io.in.fire)
  DriveZeroSinks(io)

  val req = io.req.bits
  req.addr      := in.pc
  req.cacheable := true.B
  req.size      := "b010".U
  req.wen       := false.B
  io.req.valid  := false.B
  io.resp.ready := false.B

  // 状态机
  object State extends ChiselEnum {
    val Idle, Req, Resp, Done = Value
  }
  val state = RegInit(State.Idle)

  val fault = RegEnable(io.resp.bits.error, io.resp.valid)
  val inst  = RegEnable(io.resp.bits.rdata, io.resp.valid)
  BundleConnect(in, io.out.bits)
  io.out.bits.inst     := Mux(io.resp.valid, io.resp.bits.rdata, inst)
  io.out.bits.excType  := ExceptionType.InstructionAccessFault
  io.out.bits.excValid := Mux(io.resp.valid, io.resp.bits.error, fault)
  io.out.valid         := false.B
  io.in.ready          := false.B

  when(io.flush) {
    valid := false.B
    fault := false.B
  }.elsewhen(io.in.ready) {
    valid := io.in.valid
    fault := false.B
  }
  val flushed = io.flush || !valid

  switch(state) {
    is(State.Idle) {
      io.in.ready := io.out.ready && !valid
      when(valid) {
        state := State.Req
      }
    }
    is(State.Req) {
      io.req.valid := true.B
      when(io.req.fire) {
        state := State.Resp
      }
    }
    is(State.Resp) {
      io.resp.ready := true.B
      when(io.resp.fire) {
        io.out.valid := valid
      io.in.ready:= io.out.ready
        when(io.out.fire || flushed) {
          state := State.Idle
          fault := false.B
        }.otherwise {
          state := State.Done
        }
      }
    }
    is(State.Done) {
      io.out.valid := valid
      io.in.ready:= io.out.ready
      when(io.out.fire || flushed) {
        state := State.Idle
        fault := false.B
      }
    }
  }

  // 只在送入译码级时计一次，包含交付后才被冲刷的指令。
  Perf.acc("ifu_fetched", io.out.fire)
}
