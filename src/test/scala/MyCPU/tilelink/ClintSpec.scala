package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import MyCPU.common._

//   ./mill MyCPU.test.testOnly MyCPU.ClintSpec
class ClintSpec extends AnyFunSpec with ChiselSim {
  implicit val tlp: TileLinkParams = TileLinkParams()

  case class Rsp(op: Int, data: BigInt, denied: Boolean)

  private val MSIP = 0x02000000L
  private val CMP  = 0x02004000L
  private val TIME = 0x0200BFF8L

  private def send(dut: CLINT, op: UInt, size: Int, addr: BigInt, mask: Int, data: BigInt): Unit = {
    val b = dut.io.tl.a.bits
    b.opcode.poke(op); b.param.poke(0.U); b.size.poke(size.U); b.source.poke(3.U)
    b.address.poke(addr.U(64.W)); b.mask.poke(mask.U); b.data.poke(data.U(64.W)); b.corrupt.poke(false.B)
    dut.io.tl.a.valid.poke(true.B)
    var n = 0
    while (!dut.io.tl.a.ready.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 20, "a never ready") }
    dut.clock.step()
    dut.io.tl.a.valid.poke(false.B)
  }

  private def recv(dut: CLINT): Rsp = {
    var n = 0
    while (!dut.io.tl.d.valid.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 20, "no response") }
    val d = dut.io.tl.d.bits
    assert(d.source.peek().litValue == 3)
    val r = Rsp(d.opcode.peek().litValue.toInt, d.data.peek().litValue, d.denied.peek().litToBoolean)
    dut.clock.step()
    r
  }

  private def put(d: CLINT, addr: BigInt, data: BigInt, mask: Int = 0xFF) = {
    send(d, TLOpcodeA.PutPartialData, 3, addr, mask, data); recv(d)
  }
  private def get(d: CLINT, addr: BigInt, size: Int = 3) = {
    send(d, TLOpcodeA.Get, size, addr, 0xFF, 0); recv(d)
  }
  private def init(d: CLINT): Unit = {
    d.io.tl.d.ready.poke(true.B)
    d.io.tl.a.valid.poke(false.B)
    d.clock.step(2)
  }
  private val AckData = 1
  private val Ack     = 0

  describe("CLINT") {
    it("resets with no interrupts and mtime counts up") {
      simulate(new CLINT()) { dut =>
        init(dut)
        dut.io.timer_irq.expect(false.B)
        dut.io.soft_irq.expect(false.B)
        val t0 = get(dut, TIME)
        val t1 = get(dut, TIME)
        assert(t0.op == AckData && !t0.denied)
        assert(t1.data > t0.data, s"mtime did not advance: ${t0.data} -> ${t1.data}")
        assert(get(dut, CMP).data == BigInt("FFFFFFFFFFFFFFFF", 16))
      }
    }

    it("reads back mtimecmp and honours the byte mask") {
      simulate(new CLINT()) { dut =>
        init(dut)
        val r = put(dut, CMP, BigInt("1122334455667788", 16))
        assert(r == Rsp(Ack, 0, false))
        assert(get(dut, CMP).data == BigInt("1122334455667788", 16))
        put(dut, CMP, BigInt("AABBCCDDEEFF0011", 16), 0x0F)  // low 4 bytes only
        assert(get(dut, CMP).data == BigInt("11223344EEFF0011", 16))
      }
    }

    it("raises and clears the timer interrupt") {
      simulate(new CLINT()) { dut =>
        init(dut)
        put(dut, CMP, 2000)
        dut.io.timer_irq.expect(false.B)
        put(dut, TIME, 1990)
        dut.io.timer_irq.expect(false.B)
        dut.clock.step(20)
        dut.io.timer_irq.expect(true.B)
        put(dut, CMP, BigInt("FFFFFFFFFFFFFFFF", 16))
        dut.io.timer_irq.expect(false.B)
      }
    }

    it("sets and clears the software interrupt") {
      simulate(new CLINT()) { dut =>
        init(dut)
        put(dut, MSIP, 1, 0x0F)
        dut.io.soft_irq.expect(true.B)
        assert(get(dut, MSIP).data == 1)
        put(dut, MSIP, 0, 0x0F)
        dut.io.soft_irq.expect(false.B)
      }
    }

    it("denies unsupported ops and misaligned accesses, ignores unmapped offsets") {
      simulate(new CLINT()) { dut =>
        init(dut)
        send(dut, TLOpcodeA.ArithmeticData, 3, CMP, 0xFF, 1)
        assert(recv(dut) == Rsp(AckData, 0, true))
        assert(get(dut, CMP + 1).denied)             // size 3 at an odd address
        val u = get(dut, 0x02001000L)                // unmapped inside the window
        assert(u == Rsp(AckData, 0, false))
        assert(!put(dut, 0x02001000L, 5).denied)
        dut.io.timer_irq.expect(false.B)
      }
    }
  }
}
