package top
import chisel3._
import chisel3.util._

class ysyx_26010036(p: CoreParams = CoreParams()) extends Module {
  val io = IO(new Bundle {
    val interrupt = Input(Bool())
    val master    = new AXI4IOFlat
    val slave     = Flipped(new AXI4IOFlat)
  })

  override def localModulePrefix              = Some("ysyx_26010036")
  override def localModulePrefixAppliesToSelf = false
  dontTouch(io)

  DriveZeroSinks(io)

  val bpu = Module(new BPU(p.btb))
  val ifu = Module(new IFU())
  val ica = Module(new ICache(p.icache))
  val idu = Module(new IDU())
  val iss = Module(new Issue())
  val cq  = Module(new CommitQ())
  val exu = Module(new EXU(p.mdu))
  val lsu = Module(new LSU(bpu.isNPC))
  val dca = Module(new DCache(p.dcache))
  val wbu = Module(new WBU())

  //flush
  val flush = wbu.io.redirectEn || exu.io.redirectEn
  ifu.io.flush := flush
  exu.io.flush := flush
  lsu.io.flush := flush
  cq.io.flush  := flush

  //frontend connection
  bpu.io.out <> ifu.io.in
  StageConnect(ifu.io.out, idu.io.in, flush)
  idu.io.out <> iss.io.in
  ica.io.req<>ifu.io.req
  ica.io.resp<>ifu.io.resp
  


  //backend connection
  iss.io.exu <> exu.io.in
  iss.io.lsu <> lsu.io.in
  exu.io.out <> wbu.io.exu
  lsu.io.out <> wbu.io.lsu

  iss.io.cq <> cq.io.in
  cq.io.out <> wbu.io.cq



  //
  val headExu = cq.io.out.valid && cq.io.out.bits.fu === Fu.EXU
  val headLsu = cq.io.out.valid && cq.io.out.bits.fu === Fu.LSU
  lsu.io.allowAccess := headLsu || (headExu && exu.io.mduActive)


  // gpr
  val gpr = Module(new RegFile())
  gpr.io.raddr1 := idu.io.rs1 // idu阶段读取
  gpr.io.raddr2 := idu.io.rs2
  gpr.io.wen    := wbu.io.wen // wbu阶段写回
  gpr.io.waddr  := wbu.io.rd
  gpr.io.wdata  := wbu.io.wdata


  // CSR
  val csr = Module(new CSRFile())
  csr.io.raddr         := idu.io.out.bits.imm // idu阶段读取
  idu.io.csrRdata      := csr.io.rdata
  csr.io.waddr         := wbu.io.csrWaddr
  csr.io.mret          := wbu.io.mret
  csr.io.wdata         := wbu.io.csrWdata
  csr.io.wen           := wbu.io.csrWen
  wbu.io.wbuRedirectPc := csr.io.wbuRedirectPc
  csr.io.excValid      := wbu.io.excValid
  csr.io.excType       := wbu.io.excType
  csr.io.excPc         := wbu.io.excPc

  def forward(rs: UInt, read: Bool, rdata: UInt): (UInt, Bool, Bool) = {
    val fromExu = read && exu.io.pendingRd.valid && exu.io.pendingRd.bits === rs
    val fromLsu = read && lsu.io.pendingRd.valid && lsu.io.pendingRd.bits === rs
    val useExu  = fromExu && (!fromLsu || headLsu)
    val useLsu  = fromLsu && (!fromExu || headExu)

    val data = Mux(useExu, exu.io.out.bits.gprWdata, Mux(useLsu, lsu.io.out.bits.gprWdata, rdata))
    (data, useExu && !exu.io.out.valid, useLsu && !lsu.io.out.valid)
  }

  val (rs1Data, rs1WaitExu, rs1WaitLsu) = forward(idu.io.rs1, idu.io.raw.rs1R, gpr.io.rdata1)
  val (rs2Data, rs2WaitExu, rs2WaitLsu) = forward(idu.io.rs2, idu.io.raw.rs2R, gpr.io.rdata2)
  val mduStall  = rs1WaitExu || rs2WaitExu
  val loadStall = rs1WaitLsu || rs2WaitLsu
  val csrStall  = idu.io.raw.csrR && exu.io.out.valid && exu.io.out.bits.ctrl.csrWen
  idu.io.rdata1    := rs1Data
  idu.io.rdata2    := rs2Data
  idu.io.raw.stall := mduStall || loadStall || csrStall

  // 前端重定向
  bpu.io.branch <> exu.io.branch
  bpu.io.redirectEn := flush
  bpu.io.redirectPc := Mux(wbu.io.redirectEn, wbu.io.redirectPc, exu.io.redirectPc)

  // AXI4总线连接
  val arb   = Module(new AXI4Arbiter())
  val clint = Module(new CLINT())

  ica.io.axi <> arb.io.sIFU
  lsu.io.req <> dca.io.req
  lsu.io.resp <> dca.io.resp
  dca.io.axi <> clint.io.lsu
  clint.io.out <> arb.io.sLSU
  AXI4Bridge.connect(arb.io.m, io.master)

  // fencei
  ica.io.fenceiValid := exu.io.fenceiValid

  // 仿真专用: difftest 与性能计数器, 各模块内部登记, 这里统一收集 (ENABLE_DPIC=0 时不生成)
  if (Sim.enabled) {
    val mduBusy     = exu.io.mduActive && !exu.io.out.valid
    val headWaitLsu = headLsu && !lsu.io.out.valid
    val headWaitMdu = headExu && mduBusy

    // 队头等待时向另一通路发射。实际执行重叠按 AXI 事务和 MDU 计算的交集统计，允许任一通路在队头。
    Perf.acc("issue_under_lsu", headWaitLsu && iss.io.exu.fire)
    Perf.acc("issue_under_mdu", headWaitMdu && iss.io.lsu.fire)
    Perf.acc("mdu_lsu_overlap_cycles", mduBusy && Sim.tap(dca.axiBusy))

    // 每拍一个发射槽，后端反压优先于 RAW。队头能提交时，反压来自仍占用目标通路的年轻指令。
    val tdValid   = idu.io.in.valid
    val tdBeStall = tdValid && !idu.io.out.ready
    val tdReady   = tdValid && idu.io.out.ready
    Perf.seq(
      "td",
      true.B,
      Seq(
        "issue"       -> idu.io.out.fire,
        "be_lsu_wait" -> (tdBeStall && headWaitLsu),
        "be_mdu_wait" -> (tdBeStall && headWaitMdu),
        "be_fu_busy"  -> (tdBeStall && cq.io.out.fire),
        "raw_mdu"     -> (tdReady && mduStall),
        "raw_load"    -> (tdReady && !mduStall && loadStall),
        "raw_csr"     -> (tdReady && !mduStall && !loadStall && csrStall),
        "fe_empty"    -> !tdValid
      )
    )

    val ebreak = wbu.io.excValid && wbu.io.excType === ExceptionType.Breakpoint

    // difftest: 无窗口, 从第一条提交开始; ebreak 时结束仿真
    Difftest.collect(ebreak)

    // 性能计数器: 各模块通过 Perf.acc 声明, 这里统一生成并在 ebreak 时报告给仿真器
    // 从 IFU 接收首个应用 PC 开始，避免把重定向时仍在回填的 bootloader 请求计入窗口。
    val start = if (bpu.isNPC) "h80000000".U else "ha0000000".U
    Perf.collect(
      begin = bpu.io.out.fire && bpu.io.out.bits.pc >= start,
      dump  = ebreak
    )
  }
}

object StageConnect {
  def apply[T <: Data](left: DecoupledIO[T], right: DecoupledIO[T], flush: Bool = false.B): Unit = {
    val valid = RegInit(false.B)

    left.ready  := !flush && (!valid || right.ready)
    right.valid := valid && !flush
    right.bits  := RegEnable(left.bits, left.fire)

    when(flush) {
      valid := false.B
    }.elsewhen(left.ready) {
      valid := left.valid
    }
  }
}
