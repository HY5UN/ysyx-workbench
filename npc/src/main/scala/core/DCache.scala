package top

import chisel3._
import chisel3.util._

class DCacheBlock(p: DCacheParameters) extends Bundle {
  val dirty = Bool()
  val tag   = UInt(p.tagWidth.W)
  val data  = Vec(p.wordsPerBlock, UInt(32.W))
}

class DCache(p: DCacheParameters) extends Module {
  val io = IO(new Bundle {
    val req      = Flipped(Decoupled(new MemReq))
    val resp     = Decoupled(new MemResp)
    val axi      = new AXI4IO
    val fencei   = Input(Bool())
    val cleaning = Output(Bool())
  })

  object State extends ChiselEnum {
    val Idle, ReadAddr, ReadData, Replay, Write, Scan, Done = Value
  }
  import State._
  val state = RegInit(Idle)
  val cleaning = RegInit(false.B)
  io.cleaning := cleaning
  io.req.ready := state === Idle && !io.fencei
  val saved = RegEnable(io.req.bits, io.req.fire)
  val req = Mux(state === Idle, io.req.bits, saved)
  val addr = req.addr
  val cached = if (sys.env.getOrElse("USE_YSYXSOC", "1") == "0")
    addr(31, 26) === "b100000".U // NPC 64 MiB
  else addr(31, 27) === "b10100".U // ysyxSoC SDRAM 128 MiB
  val offset = if (p.offsetLen > 2) addr(p.offsetLen - 1, 2) else 0.U
  val index  = if (p.indexLen > 0) addr(p.offsetLen + p.indexLen - 1, p.offsetLen) else 0.U
  val tag    = addr(31, p.offsetLen + p.indexLen)

  val cache    = Reg(Vec(p.sets, Vec(p.ways, new DCacheBlock(p))))
  val validArr = RegInit(VecInit(Seq.fill(p.sets)(VecInit(Seq.fill(p.ways)(false.B)))))
  val wayHitsOH = VecInit((0 until p.ways).map(i => validArr(index)(i) && cache(index)(i).tag === tag))
  val hit = wayHitsOH.asUInt.orR
  val wayHitIdx = if (p.ways == 1) 0.U else OHToUInt(wayHitsOH)
  val plruBits = Option.when(p.ways > 1)(
    RegInit(VecInit(Seq.fill(p.sets)(VecInit(Seq.fill(p.ways - 1)(false.B))))))
  val replaceWay = plruBits.map(bits => PLRU.victim(bits(index))).getOrElse(0.U)
  val word = cache(index)(wayHitIdx).data(offset)
  val mask = FillInterleaved(8, req.wstrb)

  val scan = RegInit(0.U(log2Ceil(p.blocks).max(1).W))
  val scanSet = if (p.indexLen > 0) scan(p.indexLen - 1, 0) else 0.U
  val scanWay = if (p.ways > 1) scan(log2Ceil(p.blocks) - 1, p.indexLen) else 0.U
  val set = Mux(cleaning, scanSet, index)
  val way = Mux(cleaning, scanWay, replaceWay)
  val victim = cache(set)(way)
  val valid = validArr(set)(way)
  val dirty = valid && victim.dirty
  val beat = RegInit(0.U(log2Ceil(p.wordsPerBlock).max(1).W))
  val victimBase = if (p.indexLen > 0) Cat(victim.tag, set, 0.U(p.offsetLen.W))
                   else Cat(victim.tag, 0.U(p.offsetLen.W))
  val writeback = cleaning || cached
  val awDone = RegInit(false.B)
  val wDone = RegInit(false.B)
  val error = RegInit(false.B)
  val rdata = Reg(UInt(32.W))
  io.resp.valid := state === Done
  io.resp.bits.rdata := rdata
  io.resp.bits.error := error

  val axi = io.axi
  DriveZeroSinks(axi)
  axi.ar.valid := state === ReadAddr
  axi.ar.addr  := Mux(cached, Cat(addr(31, p.offsetLen), 0.U(p.offsetLen.W)), addr)
  axi.ar.size  := Mux(cached, 2.U, req.size)
  axi.ar.len   := Mux(cached, (p.wordsPerBlock - 1).U, 0.U)
  axi.ar.burst := 1.U
  axi.r.ready  := state === ReadData

  axi.aw.valid := state === Write && !awDone
  axi.aw.addr  := Mux(writeback, victimBase, addr)
  axi.aw.len   := Mux(writeback, (p.wordsPerBlock - 1).U, 0.U)
  axi.aw.size  := Mux(writeback, 2.U, req.size)
  axi.aw.burst := 1.U
  axi.w.valid  := state === Write && !wDone
  axi.w.data   := Mux(writeback, victim.data(beat), req.wdata)
  axi.w.strb   := Mux(writeback, 15.U, req.wstrb)
  axi.w.last   := !writeback || beat === (p.wordsPerBlock - 1).U
  axi.b.ready  := awDone && wDone

  def nextLine(): Unit = {
    scan := scan + 1.U
    state := Scan
    when(scan === (p.blocks - 1).U) {
      cleaning := false.B
      state := Idle
    }
  }

  when(state === Idle && io.fencei) {
    cleaning := true.B
    scan := 0.U
    beat := 0.U
    state := Scan
  }
  when(io.req.fire || state === Replay) {
    error := false.B
    beat := 0.U
    when(!cached) {
      state := Mux(req.wen, Write, ReadAddr)
    }.elsewhen(hit) {
      plruBits.foreach(bits => PLRU.access(bits(index), wayHitIdx))
      rdata := word
      when(req.wen) {
        word := (word & ~mask) | (req.wdata & mask)
        cache(index)(wayHitIdx).dirty := true.B
      }
      state := Done
    }.otherwise {
      state := Mux(dirty, Write, ReadAddr)
    }
  }

  switch(state) {
    is(Scan) {
      when(dirty) { state := Write }.otherwise { nextLine() }
    }
    is(Write) {
      when(axi.aw.valid && axi.aw.ready) { awDone := true.B }
      when(axi.w.valid && axi.w.ready) {
        wDone := axi.w.last
        beat := Mux(axi.w.last, 0.U, beat + 1.U)
      }
      when(axi.b.valid && axi.b.ready) {
        awDone := false.B
        wDone := false.B
        val failed = axi.b.resp =/= 0.U
        when(!writeback || (failed && !cleaning)) {
          error := failed
          state := Done
        }.elsewhen(!failed) {
          victim.dirty := false.B
          when(cleaning) { nextLine() }.otherwise { state := ReadAddr }
        }
      }
    }
    is(ReadAddr) {
      when(axi.ar.ready) {
        when(cached) { valid := false.B }
        state := ReadData
      }
    }
    is(ReadData) {
      when(axi.r.valid) {
        val failed = error || axi.r.resp =/= 0.U
        error := failed
        rdata := axi.r.data
        when(cached) {
          victim.data(beat) := axi.r.data
          beat := beat + 1.U
        }
        when(axi.r.last) {
          when(cached && !failed) {
            victim.tag := tag
            victim.dirty := false.B
            valid := true.B
            state := Replay
          }.otherwise { state := Done }
        }
      }
    }
    is(Done) {
      when(io.resp.ready) { state := Idle }
    }
  }

  val miss = io.req.fire && cached && !hit
  val axiBusy = state === ReadAddr || state === ReadData || state === Write
  Perf.acc("dcache_accesses", io.req.fire && cached)
  Perf.acc("dcache_misses", miss)
  Perf.acc("dcache_writebacks", (miss || state === Scan) && dirty)
  Perf.param("dcache_bytes", p.bytes)
  Perf.param("dcache_block_bytes", p.blockBytes)
  Perf.param("dcache_ways", p.ways)
}
