package top
import chisel3._
import chisel3.util._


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


class MMU extends Module{

}