package MyCPU.common

import chisel3._
import chisel3.util._

// Single-master, N-slave TileLink router with a static address map.
// map: (base, size) per slave; size must be a power of two and base aligned to it. Ranges must not overlap.
// - A channel goes to the slave whose range matches; a.ready comes from the selected slave and depends on the
//   address only, never on a.valid.
// - An address that matches no range gets a denied response from an internal one-entry responder.
// - D channel: responses from all slaves and the error responder are merged by a fixed-priority selection (slaves by index, then the error responder) that is locked while a response is not accepted.
//   Responses are matched by source at the master, so the order across slaves does not matter.
// - E channel is unused in Stage 2: out(i).e is tied off, in.e.ready is true.
class TileLinkRouter(map: Seq[(BigInt, BigInt)])(implicit p: TileLinkParams) extends Module {
  val n = map.length
  require(n >= 1)
  map.foreach { case (b, s) =>
    require(s > 0 && (s & (s - 1)) == 0, "slave size must be a power of two")
    require(b % s == 0, "slave base must be aligned to its size")
  }

  val io = IO(new Bundle {
    val in  = Flipped(new TileLinkC)
    val out = Vec(n, new TileLinkC)
  })

  val a = io.in.a.bits
  val hit = VecInit(map.map { case (b, s) =>
    val sh = log2Ceil(s)
    (a.address >> sh) === (b >> sh).U
  })
  val anyHit = hit.asUInt.orR

  // Error responder for unmapped addresses
  val errValid = RegInit(false.B)
  val errReg   = Reg(new TileLinkD)
  val errFire  = io.in.a.valid && !anyHit && !errValid

  io.in.a.ready := Mux(anyHit, Mux1H(hit, io.out.map(_.a.ready)), !errValid)

  for (i <- 0 until n) {
    io.out(i).a.valid := io.in.a.valid && hit(i)
    io.out(i).a.bits  := a
    io.out(i).e.valid := false.B
    io.out(i).e.bits.sink := 0.U
  }

  when(errFire) {
    errValid := true.B
    errReg.opcode := MuxLookup(a.opcode, TLOpcodeD.AccessAck)(Seq(
      TLOpcodeA.Get            -> TLOpcodeD.AccessAckData,
      TLOpcodeA.ArithmeticData -> TLOpcodeD.AccessAckData,
      TLOpcodeA.LogicalData    -> TLOpcodeD.AccessAckData,
      TLOpcodeA.Intent         -> TLOpcodeD.HintAck
    ))
    errReg.param   := 0.U
    errReg.size    := a.size
    errReg.source  := a.source
    errReg.sink    := 0.U
    errReg.denied  := true.B
    errReg.data    := 0.U
    errReg.corrupt := false.B
  }

  // Channel D merge. Idea (found by RouterBackpressureSpec: tag changed while a D response was not accepted):
  // RRArbiter does not hold its choice, so a higher-priority input turning valid swapped the output under
  // backpressure, which violates TileLink (a valid D beat must stay stable until ready). Here the selected input
  // is locked while io.in.d.valid && !io.in.d.ready. Fixed priority: slaves in index order, then the error responder.
  val dValids = VecInit(io.out.map(_.d.valid) :+ errValid)
  val dBits   = VecInit(io.out.map(_.d.bits) :+ errReg)
  val dLockValid = RegInit(false.B)
  val dLockIdx   = Reg(UInt(log2Ceil(n + 1).W))
  val dSel       = Mux(dLockValid, dLockIdx, PriorityEncoder(dValids))
  io.in.d.valid := dValids(dSel)
  io.in.d.bits  := dBits(dSel)
  for (i <- 0 until n) { io.out(i).d.ready := io.in.d.ready && dSel === i.U }
  when(io.in.d.valid && !io.in.d.ready) {
    dLockValid := true.B
    dLockIdx   := dSel
  }.elsewhen(io.in.d.fire) {
    dLockValid := false.B
  }
  when(!errFire && io.in.d.fire && dSel === n.U) { errValid := false.B }
  io.in.e.ready := true.B
}
