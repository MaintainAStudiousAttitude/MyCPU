package MyCPU.common

import chisel3._
import chisel3.util._

// Manager-side request (source is allocated internally; tag is returned untouched in the response)
class TLMgrReq(tagBits: Int)(implicit p: TileLinkParams) extends Bundle {
  val opcode  = UInt(3.W)
  val param   = UInt(3.W)
  val size    = UInt(p.sizeBits.W)
  val address = UInt(p.addressBits.W)
  val mask    = UInt(p.maskBitsCalc.W)
  val data    = UInt(p.dataBits.W)
  val tag     = UInt(tagBits.W)
}

class TLMgrResp(tagBits: Int)(implicit p: TileLinkParams) extends Bundle {
  val tag     = UInt(tagBits.W)
  val data    = UInt(p.dataBits.W)
  val denied  = Bool()
  val hasData = Bool()  // true for AccessAckData
}

// Multi-outstanding TileLink manager. Allocates a free source ID per request,
// remembers the caller tag per ID, and returns responses in any order.
class TileLinkManager(tagBits: Int = 8)(implicit p: TileLinkParams) extends Module {
  val io = IO(new Bundle {
    val req  = Flipped(Decoupled(new TLMgrReq(tagBits)))
    val resp = Decoupled(new TLMgrResp(tagBits))
    val tl   = new TileLinkC
  })

  val nIds    = 1 << p.sourceBits
  val busy    = RegInit(VecInit(Seq.fill(nIds)(false.B)))
  val tags    = Reg(Vec(nIds, UInt(tagBits.W)))
  val hasFree = !busy.asUInt.andR
  val freeId  = PriorityEncoder(busy.map(!_))

  // Channel A
  io.tl.a.valid        := io.req.valid && hasFree
  io.req.ready         := hasFree && io.tl.a.ready
  io.tl.a.bits.opcode  := io.req.bits.opcode
  io.tl.a.bits.param   := io.req.bits.param
  io.tl.a.bits.size    := io.req.bits.size
  io.tl.a.bits.source  := freeId
  io.tl.a.bits.address := io.req.bits.address
  io.tl.a.bits.mask    := io.req.bits.mask
  io.tl.a.bits.data    := io.req.bits.data
  io.tl.a.bits.corrupt := false.B

  when(io.tl.a.fire) {
    busy(freeId) := true.B
    tags(freeId) := io.req.bits.tag
  }

  // Channel D
  val d = io.tl.d.bits
  io.resp.valid        := io.tl.d.valid
  io.tl.d.ready        := io.resp.ready
  io.resp.bits.tag     := tags(d.source)
  io.resp.bits.data    := d.data
  io.resp.bits.denied  := d.denied
  io.resp.bits.hasData := d.opcode === TLOpcodeD.AccessAckData

  when(io.tl.d.fire) {
    busy(d.source) := false.B
  }
  assert(!io.tl.d.valid || busy(d.source))

  // Channel E unused until Stage 6
  io.tl.e.valid     := false.B
  io.tl.e.bits.sink := 0.U
}
