package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec
import scala.collection.mutable
import scala.util.Random

import MyCPU.common._

// Randomized backpressure on Manager -> Router -> {CLINT mtimecmp, memory, unmapped} (reuses RouterBench).
// Each cycle: req.valid is raised at random and held (bits stable) until accepted; resp.ready is random.
// Checks: every response matches a software model (matched by tag, responses may return out of order across slaves);
// a D response that is not accepted stays valid with the same tag/data in the next cycle; every request is answered once.
// Several (resp.ready %, req.valid %) profiles run, including a slow consumer and a slow producer.
//   ./mill MyCPU.test.testOnly MyCPU.RouterBackpressureSpec
class RouterBackpressureSpec extends AnyFunSpec with ChiselSim {
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val mask64 = (BigInt(1) << 64) - 1
  case class Op(isPut: Boolean, addr: BigInt, data: BigInt, tag: Int)
  case class Exp(data: BigInt, denied: Boolean, hasData: Boolean)

  // Same address always goes to the same slave in order, so the expected Get data is the last earlier Put.
  // A Get to a mapped address that was never written is turned into a Put (memory contents are undefined at start).
  private def genOps(n: Int, rnd: Random): (Seq[Op], Map[Int, Exp]) = {
    val mem = mutable.Map[BigInt, BigInt]()
    val exp = mutable.Map[Int, Exp]()
    val ops = (0 until n).map { i =>
      val addr = rnd.nextInt(3) match {
        case 0 => BigInt(0x80000000L + 8 * rnd.nextInt(8))
        case 1 => BigInt(0x02004000L)
        case _ => BigInt(0x10000000L + 8 * rnd.nextInt(4))
      }
      val denied = addr < BigInt(0x20000000L) && addr >= BigInt(0x10000000L)
      val isPut  = rnd.nextBoolean() || (!denied && !mem.contains(addr))
      val data   = BigInt(rnd.nextLong()) & mask64
      if (denied) exp(i) = Exp(0, true, !isPut)
      else if (isPut) { mem(addr) = data; exp(i) = Exp(0, false, false) }
      else exp(i) = Exp(mem(addr), false, true)
      Op(isPut, addr, data, i)
    }
    (ops, exp.toMap)
  }

  private def run(dut: RouterBench, ops: Seq[Op], exp: Map[Int, Exp], rdyPct: Int, reqPct: Int, rnd: Random): Unit = {
    var next = 0
    var holding = false
    var got = 0
    var cyc = 0
    var prev: Option[(Int, BigInt, Boolean, Boolean)] = None
    val seen = mutable.Set[Int]()
    while (got < ops.length) {
      cyc += 1
      assert(cyc < 40000, s"stuck: got=$got of ${ops.length} rdy=$rdyPct req=$reqPct")
      if (!holding && next < ops.length && rnd.nextInt(100) < reqPct) holding = true
      if (holding) {
        val o = ops(next)
        val b = dut.io.req.bits
        b.opcode.poke(if (o.isPut) TLOpcodeA.PutFullData else TLOpcodeA.Get)
        b.param.poke(0.U); b.size.poke(3.U)
        b.address.poke(o.addr.U(64.W)); b.mask.poke(0xFF.U); b.data.poke(o.data.U(64.W)); b.tag.poke(o.tag.U)
      }
      dut.io.req.valid.poke(holding.B)
      val rdy = rnd.nextInt(100) < rdyPct
      dut.io.resp.ready.poke(rdy.B)

      val accepted = holding && dut.io.req.ready.peek().litToBoolean
      val rv = dut.io.resp.valid.peek().litToBoolean
      val r = dut.io.resp.bits
      val tag = if (rv) r.tag.peek().litValue.toInt else -1
      val dat = if (rv) r.data.peek().litValue else BigInt(0)
      val den = if (rv) r.denied.peek().litToBoolean else false
      val hd  = if (rv) r.hasData.peek().litToBoolean else false

      prev.foreach { case (pt, pd, _, _) =>
        assert(rv && tag == pt && dat == pd, s"D response changed while not accepted: tag $pt -> $tag")
      }
      if (rv && rdy) {
        assert(exp.contains(tag) && !seen(tag), s"unexpected or duplicate response tag $tag")
        seen += tag
        val e = exp(tag)
        assert(den == e.denied && hd == e.hasData, s"tag $tag denied=$den hasData=$hd, expected $e")
        if (!e.denied && e.hasData) assert(dat == e.data, s"tag $tag data=$dat expected ${e.data}")
        got += 1
        prev = None
      } else if (rv) prev = Some((tag, dat, den, hd))
      else prev = None

      if (accepted) { holding = false; next += 1 }
      dut.clock.step()
    }
    dut.io.req.valid.poke(false.B)
  }

  describe("TileLinkRouter under random backpressure") {
    it("answers every request exactly once with correct data and a stable D channel") {
      simulate(new RouterBench) { dut =>
        dut.io.req.valid.poke(false.B)
        dut.io.resp.ready.poke(true.B)
        dut.clock.step(2)
        val rnd = new Random(12345)
        for ((rp, qp) <- Seq((100, 100), (50, 70), (10, 100), (100, 10), (30, 30), (5, 50))) {
          val (ops, exp) = genOps(200, rnd)
          run(dut, ops, exp, rp, qp, rnd)
        }
      }
    }
  }
}
