package top

import chisel3._
import chisel3.util._
import top.RdSel.MDU

object BaseCtrl {
  val R      = Ctrl(op1Sel = Op1Sel.RS1, op2Sel = Op2Sel.RS2, rdSel = RdSel.ALU, regWen = true.B, pcit = PfmCntInstType.R)
  val I      = Ctrl(immSel = ImmSel.I, op1Sel = Op1Sel.RS1, op2Sel = Op2Sel.IMM, rdSel = RdSel.ALU, regWen = true.B, pcit = PfmCntInstType.I)
  val Load   = Ctrl(immSel = ImmSel.I, op1Sel = Op1Sel.RS1, op2Sel = Op2Sel.IMM, rdSel = RdSel.MEM, regWen = true.B, memR = true.B, aluOp = AluOp.ADD, pcit = PfmCntInstType.L)
  val Store  = Ctrl(immSel = ImmSel.S, op1Sel = Op1Sel.RS1, op2Sel = Op2Sel.IMM, memWen = true.B, aluOp = AluOp.ADD, pcit = PfmCntInstType.S)
  val Branch = Ctrl(immSel = ImmSel.B, pcSel = PcSel.BRANCH, pcit = PfmCntInstType.B)
}

object RV32IDecode {
  import RV32IInstr._

  val table: Seq[(BitPat, Ctrl)] = Seq(
    // R-type
    ADD  -> BaseCtrl.R.copy(aluOp = AluOp.ADD),
    SUB  -> BaseCtrl.R.copy(aluOp = AluOp.SUB),
    XOR  -> BaseCtrl.R.copy(aluOp = AluOp.XOR),
    OR   -> BaseCtrl.R.copy(aluOp = AluOp.OR),
    AND  -> BaseCtrl.R.copy(aluOp = AluOp.AND),
    SLL  -> BaseCtrl.R.copy(aluOp = AluOp.LL),
    SRL  -> BaseCtrl.R.copy(aluOp = AluOp.RL),
    SRA  -> BaseCtrl.R.copy(aluOp = AluOp.RA),
    SLT  -> BaseCtrl.R.copy(aluOp = AluOp.LT),
    SLTU -> BaseCtrl.R.copy(aluOp = AluOp.LTU),

    // I-type
    ADDI  -> BaseCtrl.I.copy(aluOp = AluOp.ADD),
    ANDI  -> BaseCtrl.I.copy(aluOp = AluOp.AND),
    ORI   -> BaseCtrl.I.copy(aluOp = AluOp.OR),
    XORI  -> BaseCtrl.I.copy(aluOp = AluOp.XOR),
    SLLI  -> BaseCtrl.I.copy(aluOp = AluOp.LL),
    SRLI  -> BaseCtrl.I.copy(aluOp = AluOp.RL),
    SRAI  -> BaseCtrl.I.copy(aluOp = AluOp.RA),
    SLTI  -> BaseCtrl.I.copy(aluOp = AluOp.LT),
    SLTIU -> BaseCtrl.I.copy(aluOp = AluOp.LTU),

    // Loads
    LB  -> BaseCtrl.Load.copy(memLen = MemLen.BYTE, memSext = true.B),
    LH  -> BaseCtrl.Load.copy(memLen = MemLen.HALF, memSext = true.B),
    LW  -> BaseCtrl.Load.copy(memLen = MemLen.WORD),
    LBU -> BaseCtrl.Load.copy(memLen = MemLen.BYTE),
    LHU -> BaseCtrl.Load.copy(memLen = MemLen.HALF),

    // Stores
    SB -> BaseCtrl.Store.copy(memLen = MemLen.BYTE),
    SH -> BaseCtrl.Store.copy(memLen = MemLen.HALF),
    SW -> BaseCtrl.Store.copy(memLen = MemLen.WORD),

    // Branches
    BEQ  -> BaseCtrl.Branch.copy(brOp = BranchOp.EQ),
    BNE  -> BaseCtrl.Branch.copy(brOp = BranchOp.NEQ),
    BLT  -> BaseCtrl.Branch.copy(brOp = BranchOp.LT),
    BGE  -> BaseCtrl.Branch.copy(brOp = BranchOp.GE),
    BLTU -> BaseCtrl.Branch.copy(brOp = BranchOp.LTU),
    BGEU -> BaseCtrl.Branch.copy(brOp = BranchOp.GEU),

    // U-type
    LUI   -> Ctrl(immSel = ImmSel.U, rdSel = RdSel.IMM, regWen = true.B, pcit = PfmCntInstType.U),
    AUIPC -> Ctrl(immSel = ImmSel.U, op1Sel = Op1Sel.PC, op2Sel = Op2Sel.IMM, rdSel = RdSel.ALU, regWen = true.B, aluOp = AluOp.ADD, pcit = PfmCntInstType.U),

    // Jumps
    JAL  -> Ctrl(immSel = ImmSel.J, regWen = true.B, rdSel = RdSel.PC4, pcSel = PcSel.IMM, pcit = PfmCntInstType.J),
    JALR -> Ctrl(immSel = ImmSel.I, rdSel = RdSel.PC4, regWen = true.B, pcSel = PcSel.RS1, pcit = PfmCntInstType.J),

    // SYSTEM
    EBREAK -> Ctrl(excValid = true.B, excType = ExceptionType.Breakpoint, pcit = PfmCntInstType.SYS),
    ECALL  -> Ctrl(excValid = true.B, excType = ExceptionType.EcallM, pcit = PfmCntInstType.SYS)
  )
}

object ZicsrDecode {
  import RV32IInstr.{CSRRS, CSRRW}


  val table: Seq[(BitPat, Ctrl)] = Seq(
    CSRRW -> Ctrl(immSel = ImmSel.I, csrWen = true.B, rdSel = RdSel.CSR, regWen = true.B, csrSel = CsrSel.RS1, pcit = PfmCntInstType.CSR),
    CSRRS -> Ctrl(
      immSel = ImmSel.I,
      csrWen = true.B,
      rdSel = RdSel.CSR,
      regWen = true.B,
      csrSel = CsrSel.ALU,
      aluOp = AluOp.OR,
      op1Sel = Op1Sel.RS1,
      op2Sel = Op2Sel.CSR,
      pcit = PfmCntInstType.CSR
    )
  )
}

object ZifenceiDecode {
  import RV32IInstr.FENCEI

  val table: Seq[(BitPat, Ctrl)] = Seq(
    FENCEI -> Ctrl(fencei = true.B, pcSel = PcSel.NEXT, pcit = PfmCntInstType.SYS)
  )
}

// 特权架构
object PrivDecode {
  import RV32IInstr.MRET

  val table: Seq[(BitPat, Ctrl)] = Seq(
    MRET -> Ctrl(mret = true.B, pcit = PfmCntInstType.SYS)
  )
}

object RV32MDecode {
  import RV32MInstr._

  val base = BaseCtrl.R.copy(rdSel = RdSel.MDU)

  val table: Seq[(BitPat,Ctrl)]=Seq(
    MUL -> base.copy(mduOp = MduOp.MUL),
    MULH -> base.copy(mduOp = MduOp.MULH),
    MULHSU -> base.copy(mduOp = MduOp.MULHSU),
    MULHU -> base.copy(mduOp = MduOp.MULHU),
    DIV -> base.copy(mduOp = MduOp.DIV),
    DIVU -> base.copy(mduOp = MduOp.DIVU),
    REM -> base.copy(mduOp = MduOp.REM),
    REMU -> base.copy(mduOp = MduOp.REMU)
    
  )
}