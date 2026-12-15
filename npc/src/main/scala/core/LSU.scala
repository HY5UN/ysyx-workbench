package top

import chisel3._
import chisel3.util._

class LsuToWbu extends WbuResult

class LSU extends Module {
  val io = IO(new Bundle {
    val in    = Flipped(Decoupled(new IssToLsu))
    val out   = Decoupled(new LsuToWbu)
    val axi   = new AXI4IO
    val flush = Input(Bool())

    val allowAccess = Input(Bool())
    val pendingRd   = Output(Valid(UInt(5.W)))
  })

  DriveZeroSinks(io.axi)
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

  // 读
  val bytes = VecInit.tabulate(4)(i => io.axi.r.data(8 * i + 7, 8 * i))
  val b     = bytes(memAddr(1, 0))
  val h     = Mux(memAddr(1), Cat(bytes(3), bytes(2)), Cat(bytes(1), bytes(0)))

  val readByte = Mux(ctrl.memSext, b.asSInt.pad(32).asUInt, b.pad(32))
  val readHalf = Mux(ctrl.memSext, h.asSInt.pad(32).asUInt, h.pad(32))

  val memReadData = MuxLookup(ctrl.memLen, io.axi.r.data)(
    Seq(
      MemLen.BYTE -> readByte,
      MemLen.HALF -> readHalf,
      MemLen.WORD -> io.axi.r.data
    )
  )

  // 状态机控制AXI4读写事务
  object State extends ChiselEnum {
    val sIdle, sArWait, sAwWait, sRWait, sBWait, sDone = Value
  }
  val state = RegInit(State.sIdle)

  io.in.ready  := !io.flush && ((!valid && state === State.sIdle) || io.out.fire)
  io.out.valid := false.B
  when(io.flush) {
    valid := false.B
  }.elsewhen(io.in.ready) {
    valid := io.in.valid
  }

  val awDone = RegInit(false.B)
  val wDone  = RegInit(false.B)
  when(io.axi.aw.valid && io.axi.aw.ready) {
    awDone := true.B
  }
  when(io.axi.w.valid && io.axi.w.ready) {
    wDone := true.B
  }

  io.axi.ar.addr  := memAddr
  io.axi.ar.valid := state === State.sArWait
  io.axi.ar.size  := ctrl.memLen
  io.axi.ar.len   := 0.U
  io.axi.r.ready  := state === State.sRWait

  io.axi.aw.addr  := memAddr
  io.axi.aw.valid := state === State.sAwWait && !awDone
  io.axi.aw.len   := 0.U
  io.axi.aw.size  := ctrl.memLen
  io.axi.w.data   := wdata
  io.axi.w.strb   := wstrb
  io.axi.w.valid  := state === State.sAwWait && !wDone
  io.axi.w.last   := true.B
  io.axi.b.ready  := state === State.sBWait

  val rFire = io.axi.r.valid && io.axi.r.ready
  val bFire = io.axi.b.valid && io.axi.b.ready

  val savedResp = Reg(UInt(2.W))
  val savedData = Reg(UInt(32.W))
  val resp      = WireDefault(0.U(2.W))
  val readData  = WireDefault(0.U(32.W))

  switch(state) {
    is(State.sIdle) {
      when(valid && ctrl.excValid) {
        io.out.valid := true.B
      }.elsewhen(valid && io.allowAccess && !io.flush) {
        when(ctrl.memR) {
          state := State.sArWait
        }.elsewhen(ctrl.memWen) {
          state  := State.sAwWait
          wDone  := false.B
          awDone := false.B
        }
      }
    }
    is(State.sArWait) {
      when(io.axi.ar.valid && io.axi.ar.ready) {
        state := State.sRWait
      }
    }
    is(State.sAwWait) {
      when((awDone || io.axi.aw.ready) && (wDone || io.axi.w.ready)) {
        state := State.sBWait
      }
    }
    is(State.sRWait) {
      when(rFire) {
        io.out.valid := valid
        resp         := io.axi.r.resp
        readData     := memReadData

        when(io.out.fire || !valid || io.flush) {
          state := State.sIdle
        }.otherwise {
          savedResp := io.axi.r.resp
          savedData := memReadData
          state     := State.sDone
        }
      }
    }
    is(State.sBWait) {
      when(bFire) {
        io.out.valid := valid
        resp         := io.axi.b.resp

        when(io.out.fire || !valid || io.flush) {
          state := State.sIdle
        }.otherwise {
          savedResp := io.axi.b.resp
          state     := State.sDone
        }
      }
    }
    is(State.sDone) {
      io.out.valid := valid
      resp         := savedResp
      readData     := savedData

      when(io.out.fire || !valid || io.flush) {
        state := State.sIdle
      }
    }
  }

  when(resp =/= 0.U && !ctrl.excValid) {
    io.out.bits.ctrl.excValid := true.B
    io.out.bits.ctrl.excType  := Mux(ctrl.memR, ExceptionType.LoadAccessFault, ExceptionType.StoreAccessFault)
  }

  val memValid  = io.out.valid && !ctrl.excValid
  val loadValid = memValid && ctrl.memR
  io.out.bits.gprWdata := Mux(loadValid, readData, 0.U)
  io.out.bits.debug.foreach { d =>
    d.memRValid := loadValid
    d.memWValid := memValid && ctrl.memWen
    d.memAddr   := memAddr
    d.memRdata  := io.out.bits.gprWdata
    d.memWdata  := in.rdata2
  }

  // 性能计数 (*_cycles 为从发出请求到收到响应的周期数)
  val readBusy  = state === State.sArWait || state === State.sRWait
  val writeBusy = state === State.sAwWait || state === State.sBWait
  val axiBusy   = readBusy || writeBusy
  Perf.acc("lsu_reads", rFire)
  Perf.acc("lsu_read_cycles", readBusy)
  Perf.acc("lsu_writes", bFire)
  Perf.acc("lsu_write_cycles", writeBusy)
  // 包含结果已就绪、等待按序提交的周期。
  Perf.acc("lsu_hold_cycles", valid && !io.out.fire && !io.flush)
}
