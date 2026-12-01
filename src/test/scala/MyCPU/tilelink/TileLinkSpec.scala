package MyCPU

import chisel3._
import chisel3.util._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import MyCPU.common._

// Manager -> Slave -> byte-masked memory (256 x 64-bit, 1-cycle read latency).
class TLLoopback(implicit p: TileLinkParams) extends Module {
  val io = IO(new Bundle {
    val req   = Flipped(Decoupled(new TLMgrReq(8)))
    val resp  = Decoupled(new TLMgrResp(8))
    val stall = Input(Bool())  // hold backing-store req.ready low
  })
  val mgr = Module(new TileLinkManager(8))
  val slv = Module(new TileLinkSlave())
  mgr.io.req <> io.req
  io.resp <> mgr.io.resp
  slv.io.tl <> mgr.io.tl

  val mem = Mem(256, Vec(p.beatBytesCalc, UInt(8.W)))
  val r   = slv.io.mem.req
  val idx = r.bits.address(log2Ceil(256) + log2Ceil(p.beatBytesCalc) - 1, log2Ceil(p.beatBytesCalc))
  r.ready := !io.stall
  when(r.fire && r.bits.write) {
    mem.write(idx, VecInit.tabulate(p.beatBytesCalc)(i => r.bits.data(8 * i + 7, 8 * i)), r.bits.mask.asBools)
  }
  slv.io.mem.resp.valid     := RegNext(r.fire && !r.bits.write, false.B)
  slv.io.mem.resp.bits.data := RegNext(mem.read(idx).asUInt)
}

// Manager only, with the TileLink port exposed so the test can play the slave.
class TLMgrOnly(implicit p: TileLinkParams) extends Module {
  val io = IO(new Bundle {
    val req  = Flipped(Decoupled(new TLMgrReq(8)))
    val resp = Decoupled(new TLMgrResp(8))
    val tl   = new TileLinkC
  })
  val mgr = Module(new TileLinkManager(8))
  mgr.io.req <> io.req
  io.resp <> mgr.io.resp
  io.tl <> mgr.io.tl
}

class TileLinkSpec extends AnyFunSpec with ChiselSim {
  implicit val tlp: TileLinkParams = TileLinkParams()

  case class Rsp(tag: Int, data: BigInt, denied: Boolean, hasData: Boolean)

  private def hex(s: String): BigInt = BigInt(s, 16)

  private def send(dut: TLLoopback, op: UInt, param: UInt, size: Int, addr: BigInt, mask: Int, data: BigInt, tag: Int): Unit = {
    val b = dut.io.req.bits
    b.opcode.poke(op); b.param.poke(param); b.size.poke(size.U)
    b.address.poke(addr.U(64.W)); b.mask.poke(mask.U); b.data.poke(data.U(64.W)); b.tag.poke(tag.U)
    dut.io.req.valid.poke(true.B)
    var n = 0
    while (!dut.io.req.ready.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 50, "req never accepted") }
    dut.clock.step()
    dut.io.req.valid.poke(false.B)
  }
  private def put(d: TLLoopback, addr: BigInt, data: BigInt, tag: Int) = send(d, TLOpcodeA.PutFullData, 0.U, 3, addr, 0xFF, data, tag)
  private def get(d: TLLoopback, addr: BigInt, tag: Int) = send(d, TLOpcodeA.Get, 0.U, 3, addr, 0xFF, 0, tag)

  private def recv(dut: TLLoopback): Rsp = {
    dut.io.resp.ready.poke(true.B)
    var n = 0
    while (!dut.io.resp.valid.peek().litToBoolean) { dut.clock.step(); n += 1; assert(n < 50, "no response") }
    val r = dut.io.resp.bits
    val rsp = Rsp(r.tag.peek().litValue.toInt, r.data.peek().litValue, r.denied.peek().litToBoolean, r.hasData.peek().litToBoolean)
    dut.clock.step()
    rsp
  }

  describe("TileLink Manager + Slave") {
    it("writes then reads back a doubleword") {
      simulate(new TLLoopback) { dut =>
        dut.io.stall.poke(false.B)
        put(dut, 0x80, hex("DEADBEEFCAFEF00D"), 1)
        val w = recv(dut)
        assert(w == Rsp(1, 0, false, false))
        get(dut, 0x80, 2)
        assert(recv(dut) == Rsp(2, hex("DEADBEEFCAFEF00D"), false, true))
      }
    }

    it("honours the PutPartialData byte mask") {
      simulate(new TLLoopback) { dut =>
        dut.io.stall.poke(false.B)
        put(dut, 0x10, hex("1122334455667788"), 1); recv(dut)
        send(dut, TLOpcodeA.PutPartialData, 0.U, 3, 0x10, 0x0C, hex("AABBCCDDEEFF0011"), 2)
        assert(!recv(dut).denied)
        get(dut, 0x10, 3)
        assert(recv(dut).data == hex("11223344EEFF7788"))
      }
    }

    it("denies unsupported opcodes and misaligned accesses") {
      simulate(new TLLoopback) { dut =>
        dut.io.stall.poke(false.B)
        send(dut, TLOpcodeA.ArithmeticData, TLAtomicOp.ADD, 3, 0x20, 0xFF, 1, 1)
        assert(recv(dut) == Rsp(1, 0, true, true))
        get(dut, 0x21, 2)  // size 3 at an odd address
        assert(recv(dut) == Rsp(2, 0, true, true))
        send(dut, TLOpcodeA.Intent, 0.U, 3, 0x20, 0xFF, 0, 3)
        assert(recv(dut) == Rsp(3, 0, true, false))
        send(dut, TLOpcodeA.AcquireBlock, 0.U, 3, 0x20, 0xFF, 0, 4)
        assert(recv(dut) == Rsp(4, 0, true, false))
      }
    }

    it("keeps several requests in flight and matches tags") {
      simulate(new TLLoopback) { dut =>
        dut.io.stall.poke(false.B)
        for (i <- 0 until 4) { put(dut, 0x40 + 8 * i, 0x100 + i, i); recv(dut) }
        dut.io.resp.ready.poke(false.B)  // let requests pile up
        for (i <- 0 until 4) get(dut, 0x40 + 8 * i, 0x10 + i)
        for (i <- 0 until 4) assert(recv(dut) == Rsp(0x10 + i, 0x100 + i, false, true))
      }
    }

    it("backpressure: a stalled store blocks req, a stalled resp holds its fields") {
      simulate(new TLLoopback) { dut =>
        dut.io.resp.ready.poke(false.B)
        dut.io.stall.poke(true.B)
        val b = dut.io.req.bits
        b.opcode.poke(TLOpcodeA.PutFullData); b.param.poke(0.U); b.size.poke(3.U)
        b.address.poke(0x30.U(64.W)); b.mask.poke(0xFF.U); b.data.poke(7.U(64.W)); b.tag.poke(5.U)
        dut.io.req.valid.poke(true.B)
        for (_ <- 0 until 5) { dut.io.req.ready.expect(false.B); dut.clock.step() }

        // release the backing store: the request is accepted
        dut.io.stall.poke(false.B)
        dut.io.req.ready.expect(true.B)
        dut.clock.step()
        dut.io.req.valid.poke(false.B)
        dut.clock.step(2)

        // resp.ready is low: the response must stay valid with stable fields
        for (_ <- 0 until 4) {
          dut.io.resp.valid.expect(true.B)
          dut.io.resp.bits.tag.expect(5.U)
          dut.io.resp.bits.denied.expect(false.B)
          dut.io.resp.bits.hasData.expect(false.B)
          dut.clock.step()
        }
        dut.io.resp.ready.poke(true.B)
        dut.clock.step()
        dut.io.resp.valid.expect(false.B)
      }
    }
  }

  describe("TileLink Manager out-of-order responses") {
    it("matches D-channel responses to tags by source") {
      simulate(new TLMgrOnly) { dut =>
        dut.io.tl.a.ready.poke(true.B)
        dut.io.resp.ready.poke(true.B)
        dut.io.tl.d.valid.poke(false.B)
        val ids = for (i <- 0 until 3) yield {
          val b = dut.io.req.bits
          b.opcode.poke(TLOpcodeA.Get); b.param.poke(0.U); b.size.poke(3.U)
          b.address.poke((0x80 + 8 * i).U); b.mask.poke(0xFF.U); b.data.poke(0.U); b.tag.poke((0xA0 + i).U)
          dut.io.req.valid.poke(true.B)
          dut.io.tl.a.valid.expect(true.B)
          val id = dut.io.tl.a.bits.source.peek().litValue.toInt
          dut.clock.step()
          id
        }
        dut.io.req.valid.poke(false.B)
        assert(ids.distinct.size == 3, s"source IDs must be unique: $ids")

        // return in the order 1, 0, 2
        for (i <- Seq(1, 0, 2)) {
          val d = dut.io.tl.d.bits
          d.opcode.poke(TLOpcodeD.AccessAckData); d.param.poke(0.U); d.size.poke(3.U)
          d.source.poke(ids(i).U); d.sink.poke(0.U); d.denied.poke(false.B)
          d.data.poke((0x100 + i).U); d.corrupt.poke(false.B)
          dut.io.tl.d.valid.poke(true.B)
          dut.io.resp.valid.expect(true.B)
          dut.io.resp.bits.tag.expect((0xA0 + i).U)
          dut.io.resp.bits.data.expect((0x100 + i).U)
          dut.clock.step()
        }
        dut.io.tl.d.valid.poke(false.B)

        // freed IDs are reusable: the next request gets the lowest free ID
        dut.io.req.valid.poke(true.B)
        dut.io.req.bits.tag.poke(0xB0.U)
        dut.io.tl.a.bits.source.expect(0.U)
      }
    }
  }
}
