package MyCPU.common

import chisel3._
import chisel3.util._

// Simple backing-store port: req accepted via Decoupled, read data returned later via Valid (any latency, in order).
// Writes produce no response on this port.
class TLSlaveMemReq(implicit p: TileLinkParams) extends Bundle {
  val address = UInt(p.addressBits.W)
  val data    = UInt(p.dataBits.W)
  val mask    = UInt(p.maskBitsCalc.W)
  val write   = Bool()
}

class TLSlaveMemResp(implicit p: TileLinkParams) extends Bundle {
  val data = UInt(p.dataBits.W)
}

class TLSlaveMemIO(implicit p: TileLinkParams) extends Bundle {
  val req  = Decoupled(new TLSlaveMemReq)
  val resp = Flipped(Valid(new TLSlaveMemResp))
}

class TLSlaveMeta(implicit p: TileLinkParams) extends Bundle {
  val opcode   = UInt(3.W)  // channel D opcode
  val size     = UInt(p.sizeBits.W)
  val source   = UInt(p.sourceBits.W)
  val denied   = Bool()
  val needsRsp = Bool()     // waits for a read response from the backing store
}

// TL-UH slave (Stage 2 subset): Get / PutFullData / PutPartialData go to the backing store.
// Arithmetic / Logical / Intent / Acquire* and misaligned accesses are answered with denied.
// Responses are returned in request order (allowed by TileLink).
class TileLinkSlave(depth: Int = 4)(implicit p: TileLinkParams) extends Module {
  val io = IO(new Bundle {
    val tl  = Flipped(new TileLinkC)
    val mem = new TLSlaveMemIO
  })

  val a       = io.tl.a.bits
  val isGet   = a.opcode === TLOpcodeA.Get
  val isPut   = a.opcode === TLOpcodeA.PutFullData || a.opcode === TLOpcodeA.PutPartialData
  val aligned = TileLinkHelper.isAligned(a.address, a.size)
  val goMem   = (isGet || isPut) && aligned

  val metaQ = Module(new Queue(new TLSlaveMeta, depth))
  val rspQ  = Module(new Queue(new TLSlaveMemResp, depth))

  // Channel A -> backing store + metadata queue
  io.mem.req.valid        := io.tl.a.valid && metaQ.io.enq.ready && goMem
  io.mem.req.bits.address := a.address
  io.mem.req.bits.data    := a.data
  io.mem.req.bits.write   := isPut
  io.mem.req.bits.mask    := Mux(isPut, a.mask, TileLinkHelper.maskGen(a.size, TileLinkHelper.byteOffset(a.address)))

  io.tl.a.ready         := metaQ.io.enq.ready && (!goMem || io.mem.req.ready)
  metaQ.io.enq.valid    := io.tl.a.valid && (!goMem || io.mem.req.ready)
  metaQ.io.enq.bits.opcode := MuxLookup(a.opcode, TLOpcodeD.AccessAck)(Seq(
    TLOpcodeA.Get            -> TLOpcodeD.AccessAckData,
    TLOpcodeA.ArithmeticData -> TLOpcodeD.AccessAckData,
    TLOpcodeA.LogicalData    -> TLOpcodeD.AccessAckData,
    TLOpcodeA.Intent         -> TLOpcodeD.HintAck
  ))
  metaQ.io.enq.bits.size     := a.size
  metaQ.io.enq.bits.source   := a.source
  metaQ.io.enq.bits.denied   := !goMem
  metaQ.io.enq.bits.needsRsp := isGet && goMem

  // Read data from the backing store (at most `depth` reads in flight, so rspQ cannot overflow)
  rspQ.io.enq.valid := io.mem.resp.valid
  rspQ.io.enq.bits  := io.mem.resp.bits
  assert(!io.mem.resp.valid || rspQ.io.enq.ready)

  // Channel D
  val head    = metaQ.io.deq.bits
  val waitRsp = head.needsRsp
  val rspOk   = !waitRsp || rspQ.io.deq.valid

  io.tl.d.valid        := metaQ.io.deq.valid && rspOk
  io.tl.d.bits.opcode  := head.opcode
  io.tl.d.bits.param   := 0.U
  io.tl.d.bits.size    := head.size
  io.tl.d.bits.source  := head.source
  io.tl.d.bits.sink    := 0.U
  io.tl.d.bits.denied  := head.denied
  io.tl.d.bits.data    := Mux(waitRsp, rspQ.io.deq.bits.data, 0.U)
  io.tl.d.bits.corrupt := false.B

  metaQ.io.deq.ready := io.tl.d.ready && rspOk
  rspQ.io.deq.ready  := io.tl.d.ready && metaQ.io.deq.valid && waitRsp

  // Channel E unused until Stage 6
  io.tl.e.ready := true.B
}
