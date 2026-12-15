package top

import chisel3._
import chisel3.util._
import multiplier.SignedWallaceMultiplier

class ExuToWbu extends WbuResult {
  val csrWdata = UInt(32.W)
}

class EXU(p: MDUParams) extends Module {
  val io   = IO(new Bundle {
    val in    = Flipped(Decoupled(new IssToExu))
    val out   = Decoupled(new ExuToWbu)
    val flush = Input(Bool())

    val pendingRd = Output(Valid(UInt(5.W)))
    val mduActive = Output(Bool())

    val redirectEn = Output(Bool())
    val redirectPc = Output(UInt(32.W))

    val branch = Output(new BranchInfo)

    val fenceiValid = Output(Bool())
  })
  val valid = RegInit(false.B)
  val in    = RegEnable(io.in.bits, io.in.fire)
  val ctrl  = in.ctrl

  io.in.ready := !io.flush && (!valid || io.out.fire)
  when(io.flush) {
    valid := false.B
  }.elsewhen(io.in.ready) {
    valid := io.in.valid
  }

  io.pendingRd.valid := valid && ctrl.regWen && !ctrl.excValid
  io.pendingRd.bits  := in.rd

  // ALU
  val alu = Module(new ALU())
  alu.io.op1  := in.op1
  alu.io.op2  := in.op2
  alu.io.ctrl := ctrl

  BundleConnect(in, io.out.bits)

  // 分支
  val branchTaken = MuxLookup(ctrl.brOp, false.B)(
    Seq(
      BranchOp.EQ  -> (in.rdata1 === in.rdata2),
      BranchOp.NEQ -> (in.rdata1 =/= in.rdata2),
      BranchOp.LT  -> (in.rdata1.asSInt < in.rdata2.asSInt),
      BranchOp.GE  -> (in.rdata1.asSInt >= in.rdata2.asSInt),
      BranchOp.LTU -> (in.rdata1 < in.rdata2),
      BranchOp.GEU -> (in.rdata1 >= in.rdata2)
    )
  )

  val pcImm = in.pc + in.imm
  val pc4   = in.pc + 4.U
  val pcRs1 = (in.rdata1 + in.imm) & "hfffffffe".U
  io.redirectPc := MuxLookup(ctrl.pcSel, pc4)(
    Seq(
      PcSel.IMM    -> pcImm,
      PcSel.RS1    -> pcRs1,
      PcSel.BRANCH -> Mux(branchTaken, pcImm, pc4)
    )
  )
  val normalFire    = io.out.fire && !ctrl.excValid
  val isBranch      = ctrl.pcSel === PcSel.BRANCH
  val branchCorrect = isBranch && in.branchPreTaken === branchTaken
  val needRedirect  = !(ctrl.pcSel === PcSel.NEXT || branchCorrect)
  io.redirectEn  := normalFire && (needRedirect || ctrl.fencei)
  io.fenceiValid := normalFire && ctrl.fencei

  io.branch.pc     := in.pc
  io.branch.target := pcImm
  io.branch.dir    := in.imm(12)
  io.branch.valid  := normalFire && isBranch
  io.branch.taken  := branchTaken

  val mdu = withReset(reset.asBool || io.flush) { Module(new MDU(p)) }
  val isMdu = ctrl.rdSel === RdSel.MDU && !ctrl.excValid
  val started = RegInit(false.B)
  io.mduActive := valid && isMdu
  mdu.io.ctrl      := ctrl
  mdu.io.in.bits.a := Mux(isMdu, in.op1, 0.U)
  mdu.io.in.bits.b := Mux(isMdu, in.op2, 0.U)
  mdu.io.in.valid  := io.mduActive && !started
  mdu.io.out.ready := io.out.ready
  io.out.valid     := valid && (!isMdu || mdu.io.out.valid)

  when(io.flush || io.out.fire) {
    started := false.B
  }.elsewhen(mdu.io.in.fire) {
    started := true.B
  }

  // 写回补充
  switch(ctrl.rdSel) {
    is(RdSel.PC4) { io.out.bits.gprWdata := pc4 }
    is(RdSel.ALU) { io.out.bits.gprWdata := alu.io.result }
    is(RdSel.MDU) { io.out.bits.gprWdata := mdu.io.out.bits }
  }

  io.out.bits.csrWdata := DontCare
  switch(ctrl.csrSel) {
    is(CsrSel.RS1) { io.out.bits.csrWdata := in.rdata1 }
    is(CsrSel.ALU) { io.out.bits.csrWdata := alu.io.result }
  }

  // 性能计数 (在 EXU 离开时统计, 每条指令只计一次)
  Perf.acc("bp_branches", io.branch.valid)
  Perf.acc("bp_mispredicts", io.branch.valid && !branchCorrect)
  Perf.acc("bp_taken", io.branch.valid && branchTaken) // 实际跳转的分支
  Perf.acc("bp_mispredict_taken", io.branch.valid && in.branchPreTaken && !branchTaken)
  Perf.acc("exu_redirects", io.redirectEn)

}

class ALU extends Module {
  val io = IO(new Bundle {
    val op1    = Input(UInt(32.W))
    val op2    = Input(UInt(32.W))
    val ctrl   = Input(new CtrlBundle)
    val result = Output(UInt(32.W))
  })

  io.result := DontCare
  switch(io.ctrl.aluOp) {
    is(AluOp.ADD) { io.result := io.op1 + io.op2 }
    is(AluOp.SUB) { io.result := io.op1 - io.op2 }
    is(AluOp.XOR) { io.result := io.op1 ^ io.op2 }
    is(AluOp.OR) { io.result := io.op1 | io.op2 }
    is(AluOp.AND) { io.result := io.op1 & io.op2 }
    is(AluOp.LL) { io.result := io.op1 << io.op2(4, 0) }
    is(AluOp.RL) { io.result := io.op1 >> io.op2(4, 0) }
    is(AluOp.RA) { io.result := (io.op1.asSInt >> io.op2(4, 0)).asUInt }
    is(AluOp.LT) { io.result := (io.op1.asSInt < io.op2.asSInt).asUInt }
    is(AluOp.LTU) { io.result := (io.op1 < io.op2).asUInt }
  }

}

class MDU(p: MDUParams) extends Module {
  val io = IO(new Bundle {
    val in   = Flipped(Decoupled(new Bundle {
      val a = UInt(32.W)
      val b = UInt(32.W)
    }))
    val ctrl = Input(new CtrlBundle)
    val out  = Decoupled(UInt(32.W))
  })

  val mduOp = io.ctrl.mduOp
  import MduOp._
  val isMul = mduOp === MUL || mduOp === MULH || mduOp === MULHSU || mduOp === MULHU

  val div = Module(new Divider(p))
  val mul = Module(new Multiplier(p))

  mul.io.in.valid  := false.B
  mul.io.out.ready := false.B
  mul.io.in.bits.a := 0.U
  mul.io.in.bits.b := 0.U
  div.io.in.valid  := false.B
  div.io.out.ready := false.B
  div.io.in.bits.a := 0.U
  div.io.in.bits.b := 0.U
  when(isMul) {
    mul.io.in <> io.in
    mul.io.out <> io.out
  }.otherwise {
    div.io.in <> io.in
    div.io.out <> io.out
  }
  div.io.ctrl      := io.ctrl
  mul.io.ctrl      := io.ctrl

}

class Multiplier(p: MDUParams) extends Module {
  val io = IO(new Bundle {
    val in   = Flipped(Decoupled(new Bundle {
      val a = UInt(32.W)
      val b = UInt(32.W)
    }))
    val ctrl = Input(new CtrlBundle)
    val out  = Decoupled(UInt(32.W))
  })

  val mduOp   = io.ctrl.mduOp
  val aSigned = mduOp =/= MduOp.MULHU
  val bSigned = mduOp === MduOp.MUL || mduOp === MduOp.MULH

  val mul = Module(new SignedWallaceMultiplier(p.mulWidth, p.mulWidth)(pipeAt = p.pipeAt))
  mul.a       := Cat(aSigned && io.in.bits.a(31), io.in.bits.a).asSInt
  mul.b       := Cat(bSigned && io.in.bits.b(31), io.in.bits.b).asSInt
  io.out.bits := Mux(mduOp === MduOp.MUL, mul.z(31, 0), mul.z(63, 32))

  if (p.nStages == 0) {
    io.in.ready  := io.out.ready
    io.out.valid := io.in.valid
  } else {
    val valids = RegInit(0.U(p.nStages.W))
    io.in.ready := !io.out.valid || io.out.ready
    when(io.in.ready) {
      valids := Cat(io.in.valid, valids) >> 1
    }
    io.out.valid := valids(0).asBool
  }

}

class Divider(p: MDUParams) extends Module {
  val io = IO(new Bundle {
    val in   = Flipped(Decoupled(new Bundle {
      val a = UInt(32.W)
      val b = UInt(32.W)
    }))
    val ctrl = Input(new CtrlBundle)
    val out  = Decoupled(UInt(32.W))
  })

  object State extends ChiselEnum {
    val Idle, Busy, Done = Value
  }
  val state = RegInit(State.Idle)

  import MduOp._
  val op      = io.ctrl.mduOp
  val signed  = op === DIV || op === REM
  val a       = io.in.bits.a
  val b       = io.in.bits.b
  val aNeg    = signed && a(31)
  val bNeg    = signed && b(31)
  val divZero = b === 0.U

  val rem    = Reg(UInt(32.W)) // 部分余数, 始终 < 除数
  val quo    = Reg(UInt(32.W)) // 高位逐步移出被除数, 低位逐步移入商
  val dsr    = Reg(UInt(32.W)) // |除数|
  val cnt    = Reg(UInt(6.W))
  val qNeg   = Reg(Bool())
  val rNeg   = Reg(Bool())
  val outRem = Reg(Bool())

  // 一步迭代: 33 位减法, 结果符号位即"不够减"
  val shifted = Cat(rem, quo(31))
  val diff    = shifted - Cat(0.U(1.W), dsr)
  val ge      = !diff(32)

  io.in.ready  := state === State.Idle || (state === State.Done && io.out.ready)
  io.out.valid := state === State.Done

  when(io.in.fire) {
    rem    := 0.U
    quo    := Mux(aNeg, -a, a)
    dsr    := Mux(bNeg, -b, b)
    cnt    := 32.U
    qNeg   := (aNeg ^ bNeg) && !divZero
    rNeg   := aNeg
    outRem := op === REM || op === REMU
    state  := State.Busy
  }.elsewhen(state === State.Busy) {
    rem := Mux(ge, diff(31, 0), shifted(31, 0))
    quo := Cat(quo(30, 0), ge)
    cnt := cnt - 1.U
    when(cnt === 1.U) { state := State.Done }
  }.elsewhen(io.out.fire) {
    state := State.Idle
  }

  val q = Mux(qNeg, -quo, quo)
  val r = Mux(rNeg, -rem, rem)
  io.out.bits := Mux(outRem, r, q)
}
