package top

import chisel3._
import chisel3.util._

class LsuToWbu extends WbuResult

class MemReq extends Bundle {
  val cacheable = Bool()
  val addr  = UInt(32.W)
  val wen   = Bool()
  val size  = UInt(2.W)
  val wdata = UInt(32.W)
  val wstrb = UInt(4.W)
}

class MemResp extends Bundle {
  val rdata = UInt(32.W)
  val error = Bool()
}

class LSU(isNPC: Boolean) extends Module {
  val io = IO(new Bundle {
    val in    = Flipped(Decoupled(new IssToLsu))
    val out   = Decoupled(new LsuToWbu)
    val req   = Decoupled(new MemReq)
    val resp  = Flipped(Decoupled(new MemResp))
    val flush = Input(Bool())

    val allowAccess = Input(Bool())
    val pendingRd   = Output(Valid(UInt(5.W)))
  })

  val valid   = RegInit(false.B)
  val in      = RegEnable(io.in.bits, io.in.fire)
  val ctrl    = in.ctrl
  val memAddr = in.memAddr
  BundleConnect(in, io.out.bits)
  io.pendingRd.valid := valid && ctrl.regWen && !ctrl.excValid
  io.pendingRd.bits  := in.rd

  // 写
  val wdata = MuxLookup(ctrl.memLen, in.rdata2)(
    Seq(
      MemLen.BYTE -> Fill(4, in.rdata2(7, 0)),
      MemLen.HALF -> Fill(2, in.rdata2(15, 0)),
      MemLen.WORD -> in.rdata2
    )
  )

  val wstrb = MuxLookup(ctrl.memLen, "b0000".U)(
    Seq(
      MemLen.BYTE -> UIntToOH(memAddr(1, 0)),
      MemLen.HALF -> Mux(memAddr(1), "b1100".U, "b0011".U),
      MemLen.WORD -> "b1111".U
    )
  )

  object State extends ChiselEnum {
    val sIdle, sReq, sResp, sDone = Value
  }
  val state = RegInit(State.sIdle)

  io.in.ready  := !io.flush && ((!valid && state === State.sIdle) || io.out.fire)
  io.out.valid := false.B
  when(io.flush) {
    valid := false.B
  }.elsewhen(io.in.ready) {
    valid := io.in.valid
  }

  // Flash/SRAM 中的启动代码直接搬运到 SDRAM，应用访问 MMIO 也走单拍。
  def inRam(addr: UInt): Bool =
    if (isNPC) addr(31, 26) === "b100000".U // 0x80000000, 64 MiB
    else addr(31, 27) === "b10100".U       // 0xa0000000, 128 MiB

  io.req.bits.cacheable := inRam(in.pc) && inRam(memAddr)
  io.req.valid      := state === State.sReq && !io.flush
  io.req.bits.addr  := memAddr
  io.req.bits.wen   := ctrl.memWen
  io.req.bits.size  := ctrl.memLen
  io.req.bits.wdata := wdata
  io.req.bits.wstrb := wstrb
  io.resp.ready     := state === State.sResp

  val savedResp = Reg(new MemResp)
  val resp      = Mux(state === State.sDone, savedResp, io.resp.bits)

  switch(state) {
    is(State.sIdle) {
      when(valid && ctrl.excValid) {
        io.out.valid := true.B
      }.elsewhen(valid && io.allowAccess && !io.flush && (ctrl.memR || ctrl.memWen)) {
        state := State.sReq
      }
    }
    is(State.sReq) {
      when(io.flush) {
        state := State.sIdle
      }.elsewhen(io.req.fire) {
        state := State.sResp
      }
    }
    is(State.sResp) {
      when(io.resp.fire) {
        io.out.valid := valid
        when(io.out.fire || !valid || io.flush) {
          state := State.sIdle
        }.otherwise {
          savedResp := io.resp.bits
          state     := State.sDone
        }
      }
    }
    is(State.sDone) {
      io.out.valid := valid
      when(io.out.fire || io.flush) {
        state := State.sIdle
      }
    }
  }

  // 读
  val bytes = VecInit.tabulate(4)(i => resp.rdata(8 * i + 7, 8 * i))
  val b     = bytes(memAddr(1, 0))
  val h     = Mux(memAddr(1), Cat(bytes(3), bytes(2)), Cat(bytes(1), bytes(0)))

  val readByte = Mux(ctrl.memSext, b.asSInt.pad(32).asUInt, b.pad(32))
  val readHalf = Mux(ctrl.memSext, h.asSInt.pad(32).asUInt, h.pad(32))

  val memReadData = MuxLookup(ctrl.memLen, resp.rdata)(
    Seq(
      MemLen.BYTE -> readByte,
      MemLen.HALF -> readHalf,
      MemLen.WORD -> resp.rdata
    )
  )

  when(io.out.valid && !ctrl.excValid && resp.error) {
    io.out.bits.ctrl.excValid := true.B
    io.out.bits.ctrl.excType  := Mux(ctrl.memR, ExceptionType.LoadAccessFault, ExceptionType.StoreAccessFault)
  }

  val memValid  = io.out.valid && !ctrl.excValid
  val loadValid = memValid && ctrl.memR
  io.out.bits.gprWdata := Mux(loadValid, memReadData, 0.U)
  io.out.bits.debug.foreach { d =>
    d.memRValid := loadValid
    d.memWValid := memValid && ctrl.memWen
    d.memAddr   := memAddr
    d.memRdata  := io.out.bits.gprWdata
    d.memWdata  := in.rdata2
  }

  // 性能计数 (*_cycles 为从发出请求到收到响应的周期数)
  val memBusy = state === State.sReq || state === State.sResp
  Perf.acc("lsu_reads", io.resp.fire && ctrl.memR)
  Perf.acc("lsu_read_cycles", memBusy && ctrl.memR)
  Perf.acc("lsu_writes", io.resp.fire && ctrl.memWen)
  Perf.acc("lsu_write_cycles", memBusy && ctrl.memWen)
  // 包含结果已就绪、等待按序提交的周期。
  Perf.acc("lsu_hold_cycles", valid && !io.out.fire && !io.flush)
}
