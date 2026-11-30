package top
import chisel3._
import chisel3.util._

class ICA2IDU extends IFU2ICA {
  val inst     = UInt(32.W)
  val excValid = Bool()
  val excType  = ExceptionType()
}

class ICacheBlock(blockBytes: Int) extends Bundle {
  val tag  = UInt()
  val data = Vec(blockBytes / 4, UInt(32.W))
}

class ICache(p: ICacheParams) extends Module {
  val io   = IO(new Bundle {
    val axi = new AXI4IO
    val out = Decoupled(new ICA2IDU)
    val in  = Flipped(Decoupled(new IFU2ICA))

    val fenceiValid = Input(Bool())
  })
  val pc   = io.in.bits.pc
  val inst = io.out.bits.inst

  DriveZeroSinks(io.axi)

  // 参数计算
  val offset = if (p.offsetLen > 2) pc(p.offsetLen - 1, 2) else 0.U
  val index  = if (p.indexLen > 0) pc(p.offsetLen + p.indexLen - 1, p.offsetLen) else 0.U
  val tag    = pc(31, p.offsetLen + p.indexLen)

  // 读取cache
  val cache    = Reg(Vec(p.sets, Vec(p.ways, new ICacheBlock(p.blockBytes))))
  val validArr = RegInit(VecInit(Seq.fill(p.sets)(VecInit(Seq.fill(p.ways)(false.B)))))

  val wayHitsOH = (0 until p.ways).map(i => validArr(index)(i) && cache(index)(i).tag === tag)
  val wayDatas  = (0 until p.ways).map(i => cache(index)(i).data(offset))
  val hit       = VecInit(wayHitsOH).asUInt.orR
  inst := Mux1H(wayHitsOH, wayDatas)

  // 替换策略
  val plruBits   =
    if (p.ways > 1)
      Some(RegInit(VecInit(Seq.fill(p.sets)(VecInit(Seq.fill(p.ways - 1)(false.B))))))
    else None
  val wayHitIdx  = OHToUInt(wayHitsOH)
  val replaceWay = Wire(UInt())
  if (p.ways == 1) {
    replaceWay := 0.U
  } else {
    replaceWay := PLRU.victim(plruBits.get(index))
  }

  // 状态机
  object State extends ChiselEnum {
    val sIdle, sArWait, sRWait = Value
  }
  val state = RegInit(State.sIdle)
  val refillOffset = Reg(UInt((log2Ceil(p.wordsPerBlock).max(1)).W))

  io.axi.ar.burst := "b01".U  // INCR
  io.axi.ar.size  := "b010".U // 4字节
  io.axi.ar.addr  := Cat(pc(31, p.offsetLen), 0.U(p.offsetLen.W))
  io.axi.ar.valid := state === State.sArWait
  io.axi.ar.len   := (p.wordsPerBlock - 1).U
  io.axi.r.ready  := state === State.sRWait

  io.out.bits.excType := ExceptionType.InstructionAccessFault
  val excValidReg = RegInit(false.B)
  io.out.bits.excValid := excValidReg
  BundleConnect(io.in.bits, io.out.bits)
  io.in.ready          := false.B
  io.out.valid         := false.B
  val flushReg = RegEnable(true.B, false.B, io.in.bits.flush)
  val isFlush  = flushReg || io.in.bits.flush

  switch(state) {
    is(State.sIdle) {
      io.in.ready := true.B

      excValidReg := false.B

      when(hit) {
        if (p.ways > 1) PLRU.access(plruBits.get(index), wayHitIdx)
        io.out.valid := io.in.valid

      }.elsewhen(io.in.valid) {
        io.in.ready                 := false.B
        refillOffset                := 0.U
        validArr(index)(replaceWay) := false.B
        state                       := State.sArWait
      }
    }
    is(State.sArWait) {
      when(io.axi.ar.ready) {
        state := State.sRWait
      }
    }
    is(State.sRWait) {
      when(io.axi.r.valid) {
        cache(index)(replaceWay).data(refillOffset) := io.axi.r.data
        refillOffset                                := refillOffset + 1.U
        when(io.axi.r.last) {
          validArr(index)(replaceWay)  := !isFlush
          if (p.ways > 1) PLRU.access(plruBits.get(index), replaceWay)
          cache(index)(replaceWay).tag := tag

          state    := State.sIdle
          flushReg := false.B
        }
        when(io.axi.r.resp =/= 0.U) {
          excValidReg := true.B
        }

      }
    }

  }

  when(io.fenceiValid) {
    validArr := 0.U.asTypeOf(validArr)
  }

  // 性能计数
  Perf.acc("ifu_fetched", io.in.fire)                     // 送入译码的指令数 (含之后被冲刷的)
  Perf.acc("icache_misses", state === State.sIdle && io.in.valid && !hit)
  Perf.acc("icache_refills", io.axi.r.valid && io.axi.r.ready && io.axi.r.last)
  Perf.acc("icache_refill_cycles", state =/= State.sIdle) // 从发出读请求到最后一拍数据
  Perf.param("icache_bytes", p.bytes)
  Perf.param("icache_block_bytes", p.blockBytes)
  Perf.param("icache_ways", p.ways)
}
