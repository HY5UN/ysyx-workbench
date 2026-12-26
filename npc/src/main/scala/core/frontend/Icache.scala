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
  val io = IO(new Bundle {
    val req         = Flipped(Decoupled(new MemReq))
    val resp        = Decoupled(new MemResp)
    val axi         = new AXI4IO
    val fenceiValid = Input(Bool())

  })

  DriveZeroSinks(io)
  val inst = io.resp.bits.rdata
  val addr = RegEnable(io.req.bits.addr, io.req.valid)
  val pc   = Mux(io.req.valid, io.req.bits.addr, addr)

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
    val sIdle, sArWait, sRWait, sDone = Value
  }
  val state = RegInit(State.sIdle)
  val refillOffset = Reg(UInt((log2Ceil(p.wordsPerBlock).max(1)).W))

  io.axi.ar.burst := "b01".U  // INCR
  io.axi.ar.size  := "b010".U // 4字节
  io.axi.ar.addr  := Cat(pc(31, p.offsetLen), 0.U(p.offsetLen.W))
  io.axi.ar.valid := state === State.sArWait
  io.axi.ar.len   := (p.wordsPerBlock - 1).U
  io.axi.r.ready  := state === State.sRWait

  val fault = RegInit(false.B)
  io.resp.bits.error := fault

  when(io.fenceiValid) {
    validArr := 0.U.asTypeOf(validArr)
  }
  val flushed = RegEnable(true.B, io.fenceiValid)
  val flush   = io.fenceiValid || flushed
  val miss    = io.req.fire && !hit

  switch(state) {
    is(State.sIdle) {
      io.req.ready := true.B
      when(io.req.fire && hit && !flush) {
        state := State.sDone
        if (p.ways > 1) PLRU.access(plruBits.get(index), wayHitIdx)
      }
      when(miss) {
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
        val failed = io.axi.r.resp =/= 0.U
        cache(index)(replaceWay).data(refillOffset) := io.axi.r.data
        refillOffset                                := refillOffset + 1.U
        when(failed) { fault := true.B }

        when(io.axi.r.last && !fault && !failed) {
          cache(index)(replaceWay).tag := tag
          validArr(index)(replaceWay)  := true.B
        }
        when(io.axi.r.last && !flush) {
          state := State.sDone
        }
        when(io.axi.r.last && flush) {
          flushed:= false.B
          state := State.sIdle
        }
      }
    }
    is(State.sDone) {
      io.resp.valid := true.B
      when(io.resp.fire) {
        fault := false.B
        state := State.sIdle
      }
    }
  }

  // 按 ICache 接收的请求统计，包括未交付给译码级的错误路径访问。
  Perf.acc("icache_accesses", io.req.fire)
  Perf.acc("icache_misses", miss)
  // 从发出 AXI 读请求到最后一拍数据，排除命中和回填后的响应状态 sDone。
  Perf.acc("icache_refill_cycles", state === State.sArWait || state === State.sRWait)
  Perf.param("icache_bytes", p.bytes)
  Perf.param("icache_block_bytes", p.blockBytes)
  Perf.param("icache_ways", p.ways)
}
