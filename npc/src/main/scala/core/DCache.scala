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
  })

  object State extends ChiselEnum {
    val Idle, ReadAddr, ReadData, Replay, Writeback, Write, Done = Value
  }
  import State._
  val state = RegInit(Idle)
  io.req.ready := state === Idle
  val saved = RegEnable(io.req.bits, io.req.fire)
  val req = Mux(state === Idle, io.req.bits, saved)
  val addr = req.addr
  val cached = req.cacheable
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

  val way = Mux(hit, wayHitIdx, replaceWay)
  val line = cache(index)(way)
  val word = line.data(offset)
  val mask = FillInterleaved(8, req.wstrb)
  val valid = validArr(index)(way)
  val dirty = valid && line.dirty
  val beat = RegInit(0.U(log2Ceil(p.wordsPerBlock).max(1).W))
  val victimBase = if (p.indexLen > 0) Cat(line.tag, index, 0.U(p.offsetLen.W))
                   else Cat(line.tag, 0.U(p.offsetLen.W))
  val writeback = state === Writeback
  val writing = writeback || state === Write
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

  axi.aw.valid := writing && !awDone
  axi.aw.addr  := Mux(writeback, victimBase, addr)
  axi.aw.len   := Mux(writeback, (p.wordsPerBlock - 1).U, 0.U)
  axi.aw.size  := Mux(writeback, 2.U, req.size)
  axi.aw.burst := 1.U
  axi.w.valid  := writing && !wDone
  axi.w.data   := Mux(writeback, line.data(beat), req.wdata)
  axi.w.strb   := Mux(writeback, 15.U, req.wstrb)
  axi.w.last   := !writeback || beat === (p.wordsPerBlock - 1).U
  axi.b.ready  := awDone && wDone

  val access = Mux(!cached && req.wen, Write, ReadAddr)
  val needWriteback = dirty && Mux(cached, !hit, hit)
  when(io.req.fire || state === Replay) {
    error := false.B
    beat := 0.U
    when(cached && hit) {
      plruBits.foreach(bits => PLRU.access(bits(index), way))
      rdata := word
      when(req.wen) {
        word := (word & ~mask) | (req.wdata & mask)
        line.dirty := true.B
      }
      state := Done
    }.otherwise {
      state := Mux(needWriteback, Writeback, access)
    }
  }

  switch(state) {
    is(Writeback, Write) {
      when(axi.aw.valid && axi.aw.ready) { awDone := true.B }
      when(axi.w.valid && axi.w.ready) {
        wDone := axi.w.last
        beat := Mux(axi.w.last, 0.U, beat + 1.U)
      }
      when(axi.b.valid && axi.b.ready) {
        awDone := false.B
        wDone := false.B
        val failed = axi.b.resp =/= 0.U
        error := failed
        when(!failed && (writeback || hit)) { valid := false.B }
        state := Mux(writeback && !failed, access, Done)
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
          line.data(beat) := axi.r.data
          beat := beat + 1.U
        }
        when(axi.r.last) {
          when(cached && !failed) {
            line.tag := tag
            line.dirty := false.B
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
  val axiBusy = state === ReadAddr || state === ReadData || writing
  Perf.acc("dcache_accesses", io.req.fire && cached)
  Perf.acc("dcache_misses", miss)
  Perf.acc("dcache_writebacks", io.req.fire && needWriteback)
  Perf.param("dcache_bytes", p.bytes)
  Perf.param("dcache_block_bytes", p.blockBytes)
  Perf.param("dcache_ways", p.ways)
}
