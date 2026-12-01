package MyCPU

import chisel3._
import chisel3.util._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import MyCPU.common._

// Manager -> Router -> { CLINT @ 0x02000000/64KB, byte-masked memory @ 0x80000000/1MB }
class RouterBench(implicit p: TileLinkParams) extends Module {
  val io = IO(new Bundle {
    val req       = Flipped(Decoupled(new TLMgrReq(8)))
    val resp      = Decoupled(new TLMgrResp(8))
    val timer_irq = Output(Bool())
    val soft_irq  = Output(Bool())
  })
  val mgr    = Module(new TileLinkManager(8))
  val router = Module(new TileLinkRouter(Seq((BigInt(0x02000000L), BigInt(0x10000)), (BigInt(0x80000000L), BigInt(0x100000)))))
  val clint  = Module(new CLINT())
  val slv    = Module(new TileLinkSlave())
  mgr.io.req <> io.req
  io.resp <> mgr.io.resp
  router.io.in <> mgr.io.tl
  clint.io.tl <> router.io.out(0)
  slv.io.tl <> router.io.out(1)
  io.timer_irq := clint.io.timer_irq
  io.soft_irq  := clint.io.soft_irq

  val mem = Mem(256, Vec(8, UInt(8.W)))
  val r   = slv.io.mem.req
  val idx = r.bits.address(10, 3)
  r.ready := true.B
  when(r.fire && r.bits.write) {
    mem.write(idx, VecInit.tabulate(8)(i => r.bits.data(8 * i + 7, 8 * i)), r.bits.mask.asBools)
  }
  slv.io.mem.resp.valid     := RegNext(r.fire && !r.bits.write, false.B)
  slv.io.mem.resp.bits.data := RegNext(mem.read(idx).asUInt)
}

//   ./mill MyCPU.test.testOnly MyCPU.RouterSpec
class RouterSpec extends AnyFunSpec with ChiselSim {
  implicit val tlp: TileLinkParams = TileLinkParams()

  case class Rsp(tag: Int, data: BigInt, denied: Boolean, hasData: Boolean)

  private def send(dut: RouterBench, op: UInt, addr: BigInt, data: BigInt, tag: Int): Unit = {
    val b = dut.io.req.bits
    b.opcode.poke(op); b.param.poke(0.U); b.size.poke(3.U)
    b.address.poke(addr.U(64.W)); b.mask.poke(0xFF.U); b.data.poke(data.U(64.W)); b.tag.poke(tag.U)
    dut.io.req.valid.poke(true.B)
    var n = 0
    while (!dut.io.req.ready.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 50, "req never accepted") }
    dut.clock.step()
    dut.io.req.valid.poke(false.B)
  }
  private def recv(dut: RouterBench): Rsp = {
    dut.io.resp.ready.poke(true.B)
    var n = 0
    while (!dut.io.resp.valid.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 50, "no response") }
    val r = dut.io.resp.bits
    val rsp = Rsp(r.tag.peek().litValue.toInt, r.data.peek().litValue, r.denied.peek().litToBoolean, r.hasData.peek().litToBoolean)
    dut.clock.step()
    rsp
  }
  private def put(d: RouterBench, a: BigInt, v: BigInt, tag: Int) = { send(d, TLOpcodeA.PutFullData, a, v, tag); recv(d) }
  private def get(d: RouterBench, a: BigInt, tag: Int) = { send(d, TLOpcodeA.Get, a, 0, tag); recv(d) }

  describe("TileLinkRouter") {
    it("routes to memory and to the CLINT") {
      simulate(new RouterBench) { dut =>
        dut.io.resp.ready.poke(true.B)
        dut.io.req.valid.poke(false.B)
        dut.clock.step(2)
        assert(put(dut, 0x80000010L, BigInt("DEADBEEFCAFEF00D", 16), 1) == Rsp(1, 0, false, false))
        assert(get(dut, 0x80000010L, 2) == Rsp(2, BigInt("DEADBEEFCAFEF00D", 16), false, true))
        put(dut, 0x02004000L, 12345, 3)
        assert(get(dut, 0x02004000L, 4).data == 12345)
        put(dut, 0x02000000L, 1, 5)
        dut.io.soft_irq.expect(true.B)
      }
    }

    it("denies unmapped addresses without touching the slaves") {
      simulate(new RouterBench) { dut =>
        dut.io.resp.ready.poke(true.B)
        dut.io.req.valid.poke(false.B)
        dut.clock.step(2)
        assert(get(dut, 0x10000000L, 1) == Rsp(1, 0, true, true))
        assert(put(dut, 0x00000000L, 7, 2) == Rsp(2, 0, true, false))
        assert(get(dut, 0x02010000L, 3).denied)      // just past the CLINT window
        assert(get(dut, 0x80100000L, 4).denied)      // just past memory
        dut.io.soft_irq.expect(false.B)
      }
    }

    it("keeps tags straight with mixed back-to-back requests") {
      simulate(new RouterBench) { dut =>
        dut.io.resp.ready.poke(true.B)
        dut.io.req.valid.poke(false.B)
        dut.clock.step(2)
        put(dut, 0x80000020L, 0x55, 1)
        put(dut, 0x02004000L, 0x66, 2)
        dut.io.resp.ready.poke(false.B)
        send(dut, TLOpcodeA.Get, 0x80000020L, 0, 0x10)
        send(dut, TLOpcodeA.Get, 0x02004000L, 0, 0x11)
        send(dut, TLOpcodeA.Get, 0x10000000L, 0, 0x12)
        send(dut, TLOpcodeA.Get, 0x80000020L, 0, 0x13)
        val got = (0 until 4).map(_ => recv(dut)).map(r => r.tag -> r).toMap
        assert(got.keySet == Set(0x10, 0x11, 0x12, 0x13))
        assert(got(0x10).data == 0x55 && !got(0x10).denied)
        assert(got(0x11).data == 0x66 && !got(0x11).denied)
        assert(got(0x12).denied)
        assert(got(0x13).data == 0x55)
      }
    }
  }
}
