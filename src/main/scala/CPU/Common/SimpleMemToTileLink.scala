package MyCPU.common

import chisel3._
import chisel3.util._

// Temporary bridge (until the LSU is rebuilt on TileLink in Stage 4):
// SimpleMemIO (one request, one Valid response) -> TileLink Get / PutPartialData on a 64-bit beat.
// - Always addresses a full aligned doubleword; byte selection stays in the LSU (load shift/sign-extend)
//   and in the A-channel mask (store), so misaligned loads behave exactly as before.
// - Store acks (AccessAck) are consumed here; only load data (AccessAckData) goes back to the LSU.
class SimpleMemToTileLink(implicit p: CoreParams, tlp: TileLinkParams) extends Module
    with MyCPU.common.constants.ScalaOpConsts {
  require(tlp.dataBits == 64, "SimpleMemToTileLink only supports a 64-bit beat")

  val io = IO(new Bundle {
    val core = Flipped(new SimpleMemIO)
    val tl   = new TileLinkC
  })

  val mgr = Module(new TileLinkManager(1))
  io.tl <> mgr.io.tl

  val req     = io.core.req.bits
  val isWrite = req.cmd === MC_W.U

  val baseMask = MuxLookup(req.size, "hFF".U(8.W))(Seq(
    MT_B.U -> "h01".U(8.W),
    MT_H.U -> "h03".U(8.W),
    MT_W.U -> "h0F".U(8.W)
  ))
  val wmask = (baseMask << req.addr(2, 0))(7, 0)

  mgr.io.req.valid        := io.core.req.valid
  io.core.req.ready       := mgr.io.req.ready
  mgr.io.req.bits.opcode  := Mux(isWrite, TLOpcodeA.PutPartialData, TLOpcodeA.Get)
  mgr.io.req.bits.param   := 0.U
  mgr.io.req.bits.size    := 3.U
  mgr.io.req.bits.address := TileLinkHelper.beatAlign(req.addr)
  mgr.io.req.bits.mask    := Mux(isWrite, wmask, "hFF".U)
  mgr.io.req.bits.data    := req.data
  mgr.io.req.bits.tag     := 0.U

  // Only load data goes back; store acks are dropped
  mgr.io.resp.ready        := true.B
  io.core.resp.valid       := mgr.io.resp.valid && mgr.io.resp.bits.hasData
  io.core.resp.bits.data   := mgr.io.resp.bits.data
  // DEBUG(temporary): remember the last request address to report which access was denied
  val dbgAddr = RegEnable(req.addr, io.core.req.fire)
  val dbgWr   = RegEnable(isWrite, io.core.req.fire)
  when(mgr.io.resp.valid && mgr.io.resp.bits.denied) {
    printf(p"[DMEM-DENIED] addr=0x${Hexadecimal(dbgAddr)} write=$dbgWr\n")
  }
  // Not an assert: the LSU ordering bug (B-class failures) lets a load run before an older store, so a garbage
  // pointer can reach dmem; the old slave wrapped such addresses silently. Warn only (see [DMEM-DENIED]).

  // The LSU enters its wait state when the load is accepted from the issue queue, not when dmem.req fires,
  // so a load that stalls here would be lost. Warn instead of asserting (the harness also stalls after halt).
  when(io.core.req.valid && !isWrite && !io.core.req.ready) {
    printf("[DMEM-LOAD-STALL] load request not accepted, LSU may lose it\n")
  }
}
