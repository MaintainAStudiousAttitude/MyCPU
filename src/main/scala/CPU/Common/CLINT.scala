package MyCPU.common

import chisel3._
import chisel3.util._

// Single-hart CLINT behind a TileLink slave port (64-bit beat).
// Offsets (address[15:0]): msip 0x0000, mtimecmp 0x4000, mtime 0xBFF8. The base address is decoded outside.
// Supports Get / PutFullData / PutPartialData; other opcodes and misaligned accesses get denied.
// Unmapped offsets inside the CLINT window read as 0 and ignore writes.
// One request at a time, responses in order. a.ready does not depend on a.valid.
class CLINT(mtimeDiv: Int = 1)(implicit p: TileLinkParams) extends Module {
  require(p.dataBits == 64, "CLINT only supports a 64-bit beat")
  require(mtimeDiv >= 1)

  val io = IO(new Bundle {
    val tl        = Flipped(new TileLinkC)
    val timer_irq = Output(Bool())
    val soft_irq  = Output(Bool())
  })

  val msip     = RegInit(false.B)
  val mtimecmp = RegInit("hFFFFFFFFFFFFFFFF".U(64.W))
  val mtime    = RegInit(0.U(64.W))

  val a       = io.tl.a.bits
  val isGet   = a.opcode === TLOpcodeA.Get
  val isPut   = a.opcode === TLOpcodeA.PutFullData || a.opcode === TLOpcodeA.PutPartialData
  val aligned = TileLinkHelper.isAligned(a.address, a.size)
  val ok      = (isGet || isPut) && aligned

  val off     = Cat(a.address(15, 3), 0.U(3.W))
  val selMsip = off === 0x0000.U
  val selCmp  = off === 0x4000.U
  val selTime = off === 0xBFF8.U

  def merge(old: UInt, data: UInt, mask: UInt): UInt =
    VecInit.tabulate(8)(i => Mux(mask(i), data(8 * i + 7, 8 * i), old(8 * i + 7, 8 * i))).asUInt

  val rdata = Mux(selMsip, Cat(0.U(63.W), msip),
              Mux(selCmp, mtimecmp,
              Mux(selTime, mtime, 0.U(64.W))))

  // mtime ticks every mtimeDiv cycles
  val tick = if (mtimeDiv == 1) true.B else {
    val c    = RegInit(0.U(log2Ceil(mtimeDiv).W))
    val wrap = c === (mtimeDiv - 1).U
    c := Mux(wrap, 0.U, c + 1.U)
    wrap
  }
  when(tick) { mtime := mtime + 1.U }

  // Register writes (a write to mtime wins over the tick above)
  val doWrite = io.tl.a.fire && ok && isPut
  when(doWrite && selMsip && a.mask(0)) { msip := a.data(0) }
  when(doWrite && selCmp)               { mtimecmp := merge(mtimecmp, a.data, a.mask) }
  when(doWrite && selTime)              { mtime := merge(mtime, a.data, a.mask) }

  // Channel D: one response register
  val dValid = RegInit(false.B)
  val dReg   = Reg(new TileLinkD)

  io.tl.a.ready := !dValid
  when(io.tl.a.fire) {
    dValid := true.B
    dReg.opcode := MuxLookup(a.opcode, TLOpcodeD.AccessAck)(Seq(
      TLOpcodeA.Get            -> TLOpcodeD.AccessAckData,
      TLOpcodeA.ArithmeticData -> TLOpcodeD.AccessAckData,
      TLOpcodeA.LogicalData    -> TLOpcodeD.AccessAckData,
      TLOpcodeA.Intent         -> TLOpcodeD.HintAck
    ))
    dReg.param   := 0.U
    dReg.size    := a.size
    dReg.source  := a.source
    dReg.sink    := 0.U
    dReg.denied  := !ok
    dReg.data    := Mux(isGet && ok, rdata, 0.U)
    dReg.corrupt := false.B
  }.elsewhen(io.tl.d.fire) {
    dValid := false.B
  }

  io.tl.d.valid := dValid
  io.tl.d.bits  := dReg

  // Channel E unused until Stage 6
  io.tl.e.ready := true.B

  io.timer_irq := mtime >= mtimecmp
  io.soft_irq  := msip
}
