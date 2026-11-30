package top
import chisel3._
import chisel3.util._

class IFU2ICA extends Bundle {
  val pc             = UInt(32.W)
  val branchPreTaken = Bool()
  val flush          = Output(Bool())
  val debug          = Option.when(Sim.enabled)(new DebugInfo)
}

class BTBEntry(tagWidth: Int) extends Bundle {
  val tag     = UInt(tagWidth.W)
  val target  = UInt(32.W)
  // val dir     = UInt(1.W)
  val history = UInt(2.W)
}

class BranchInfo extends Bundle {
  val pc     = UInt(32.W)
  val target = UInt(32.W)
  val dir    = UInt(1.W)
  val valid  = Bool()
  val taken  = Bool()
}

class IFU(p : BTBParams)  extends Module {
  val io        = IO(new Bundle {
    val out        = Decoupled(new IFU2ICA)
    val redirectEn = Input(Bool())
    val redirectPc = Input(UInt(32.W))
    val branch     = Input(new BranchInfo)
  })
  var isNPC     = sys.env.getOrElse("USE_YSYXSOC", "1") == "0"
  val initPc    =
    if (isNPC) "h80000000"
    else "h30000000"
  val pc        = RegInit(initPc.U(32.W))
  val pc4       = WireInit((pc + 4.U)(31, 0))
  val updateBTB = RegInit(false.B)
  val branchReg = RegEnable(io.branch, io.branch.valid)

  val branchTaken  = WireInit(false.B)
  io.out.bits.branchPreTaken := branchTaken

  io.out.bits.pc    := pc
  io.out.valid      := false.B
  io.out.bits.flush := io.redirectEn

  // BTB
  val btb      = Reg(Vec(p.numGroups, Vec(p.assoc, new BTBEntry(p.tagWidth))))
  val validArr = RegInit(VecInit(Seq.fill(p.numGroups)(VecInit(Seq.fill(p.assoc)(false.B)))))

  val readIndex     = if (p.indexLen > 0) pc(p.indexLen + 1, 2) else 0.U
  val readTag       = pc(31, p.indexLen + 2)
  val readWayHitsOH = VecInit((0 until p.assoc).map(i => btb(readIndex)(i).tag === readTag && validArr(readIndex)(i)))
  val readWayDatas  = VecInit((0 until p.assoc).map(i => btb(readIndex)(i)))
  val readHit       = readWayHitsOH.asUInt.orR
  val entry         = Mux1H(readWayHitsOH, readWayDatas)
  val readWayHitIdx = OHToUInt(readWayHitsOH)

  val writeIndex     = if (p.indexLen > 0) branchReg.pc(p.indexLen + 1, 2) else 0.U
  val writeTag       = branchReg.pc(31, p.indexLen + 2)
  val writeWayHitsOH = VecInit((0 until p.assoc).map(i => btb(writeIndex)(i).tag === writeTag && validArr(writeIndex)(i)))
  val writeHit       = writeWayHitsOH.asUInt.orR

  val plruBits        =
    if (p.assoc > 1) Some(RegInit(VecInit(Seq.fill(p.numGroups)(VecInit(Seq.fill(p.assoc - 1)(false.B)))))) else None
  val writeReplaceWay = if (p.assoc > 1) PLRU.victim(plruBits.get(writeIndex)) else 0.U

  when(updateBTB) {
    when(branchReg.valid) {
      when(writeHit) {

        for (i <- 0 until p.assoc) {
          when(writeWayHitsOH(i)) { // 直接用独热码做写使能
            val hist             = btb(writeIndex)(i).history
            val nextHistTaken    = Mux(hist === 3.U, 3.U, hist + 1.U)
            val nextHistNotTaken = Mux(hist === 0.U, 0.U, hist - 1.U)

            btb(writeIndex)(i).history := Mux(branchReg.taken, nextHistTaken, nextHistNotTaken)

          }
        }

        if (p.assoc > 1) PLRU.access(plruBits.get(writeIndex), OHToUInt(writeWayHitsOH))

      }.elsewhen(branchReg.taken) {
        validArr(writeIndex)(writeReplaceWay) := true.B
        val replaceEntry = btb(writeIndex)(writeReplaceWay)
        replaceEntry.tag     := writeTag
        replaceEntry.target  := branchReg.target
        replaceEntry.history := 2.U

        if (p.assoc > 1) PLRU.access(plruBits.get(writeIndex), writeReplaceWay)
      }
      branchReg.valid := false.B

    }

    updateBTB := false.B
  }.otherwise {
    when(readHit) {
      if (p.assoc > 1) PLRU.access(plruBits.get(readIndex), readWayHitIdx)
      when(entry.history(1).asBool) {
        branchTaken := true.B
      }.otherwise {
        branchTaken := false.B
      }
    }
  }

  when(reset.asBool) {
    branchReg.valid := false.B
    branchReg.taken := false.B
  }


  val branchNextPc = WireInit(entry.target)
  when(io.redirectEn) {
    pc        := io.redirectPc
    updateBTB := true.B
  }.otherwise {
    io.out.valid := true.B
    when(io.out.fire) {
      pc := Mux(branchTaken, branchNextPc, pc4)
    }
  }

  // 调试信息: 取指序号, 其余字段由 LSU 填写
  io.out.bits.debug.foreach { d =>
    val tag = RegInit(0.U(8.W))
    when(io.out.fire) { tag := tag + 1.U }
    d := 0.U.asTypeOf(d)
    d.tag := tag
  }

  // 性能计数
  // 查询侧按取指 fire 统计, 包含之后被冲刷的错误路径取指
  val btbWrite = updateBTB && branchReg.valid
  Perf.acc("dbg_btb_hits", io.out.fire && readHit && !updateBTB)          // 命中且参与预测
  Perf.acc("dbg_btb_hits_blocked", io.out.fire && readHit && updateBTB)   // 命中但本拍在更新 BTB, 预测被屏蔽为不跳转
  Perf.acc("dbg_btb_updates", btbWrite && writeHit)                       // 已有表项, 更新饱和计数器
  Perf.acc("dbg_btb_allocs", btbWrite && !writeHit && branchReg.taken)    // 新分配表项
  Perf.acc("dbg_btb_evictions", btbWrite && !writeHit && branchReg.taken && validArr(writeIndex)(writeReplaceWay))
  Perf.param("btb_entries", p.numEntries)
  Perf.param("btb_ways", p.assoc)
}
