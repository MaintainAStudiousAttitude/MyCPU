package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Interrupt vs. branch misprediction. The body of a 24-iteration loop has a branch that is taken every other
// iteration (the BTB predicts taken only after training, so mispredicts are frequent). A timer interrupt is swept over
// 40 timings (mtimecmp = 30 + n) so that it can land in the same cycle as a mispredict or during a rollback.
// The handler counts itself in x21, disarms the timer and returns. Main code requires x21 == 1, x20 == 24 (no
// iteration lost or repeated) and x25 == 12 (the odd-iteration counter).
// tohost: 1 pass, 3 x21 != 1, 7 x20 != 24, 9 x25 != 12.
//   ./mill MyCPU.test.testOnly MyCPU.IrqMispSpec
// env: IRQM_MAX_CYCLES (default 5000), IRQM_ONLY (one n); results in sim-out/irqm-result.txt
class IrqMispSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val handlerOff = 0x100
  private val tohostOff  = 0x200
  private val maxCycles  = sys.env.getOrElse("IRQM_MAX_CYCLES", "5000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/irqm-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def andi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x13
  private def lui(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x37
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def csrrs(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73
  private def sd(rs2: Int, rs1: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | 0x23
  private def branch(f3: Int, rs1: Int, rs2: Int, off: Int): Long = {
    val o = off & 0x1FFF
    (((o >> 12) & 1).toLong << 31) | (((o >> 5) & 0x3F).toLong << 25) | (rs2.toLong << 20) | (rs1 << 15) |
      (f3 << 12) | (((o >> 1) & 0xF).toLong << 8) | (((o >> 11) & 1).toLong << 7) | 0x63
  }
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL
  private val mret = 0x30200073L

  private def program(n: Int): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    val pending = ArrayBuffer[(Int, Int, Int)]()
    def chk(rs1: Int, code: Int): Unit = { pending += ((i, rs1, code)); emit(nop) }

    emit(auipc(6, 0))
    emit(addi(6, 6, handlerOff))            // x6 = handler
    emit(csrrw(0, 0x305, 6))                // mtvec
    emit(lui(9, 0x2004))                    // x9 = mtimecmp
    emit(addi(26, 0, -1))                   // all ones
    emit(addi(10, 0, 30 + n))
    emit(sd(10, 9))                         // mtimecmp = 30 + n
    emit(addi(11, 0, 0x80))
    emit(csrrw(0, 0x304, 11))               // mie.MTIE
    emit(addi(12, 0, 8))
    emit(csrrs(0, 0x300, 12))               // mstatus.MIE = 1
    emit(addi(24, 0, 24))                   // iteration counter
    emit(addi(20, 20, 1))                   // L: loop body
    emit(andi(14, 20, 1))
    emit(branch(0, 14, 0, 8))               // even iteration: skip the next addi (taken)
    emit(addi(25, 25, 1))
    emit(addi(24, 24, -1))
    emit(branch(1, 24, 0, -20))             // back to L
    emit(branch(0, 21, 0, 0))               // wait for the interrupt if it has not come yet
    emit(addi(23, 0, 1)); chk(21, 3)
    emit(addi(23, 0, 24)); chk(20, 7)
    emit(addi(23, 0, 12)); chk(25, 9)
    emit(addi(7, 0, 1)); val a0 = i; emit(auipc(8, 0))
    emit(addi(8, 8, tohostOff - 4 * a0)); emit(sd(7, 8)); emit(loop)
    val failAt = scala.collection.mutable.Map[Int, Int]()
    for (code <- Seq(3, 7, 9)) {
      failAt(code) = i
      emit(addi(7, 0, code)); val a = i; emit(auipc(8, 0))
      emit(addi(8, 8, tohostOff - 4 * a)); emit(sd(7, 8)); emit(loop)
    }
    for ((idx, rs1, code) <- pending) w(idx) = branch(1, rs1, 23, (failAt(code) - idx) * 4)
    require(i < handlerOff / 4)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    hemit(addi(21, 21, 1))
    hemit(sd(26, 9))                        // disarm the timer
    hemit(mret)
    w
  }

  describe("interrupt vs. branch misprediction") {
    it("loses or repeats no loop iteration when an interrupt lands among mispredicts") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for (n <- 0 until 40 if sys.env.get("IRQM_ONLY").forall(_ == n.toString)) {
          val w = program(n)
          val words = (0 until w.length / 2).map(k => BigInt(w(2 * k) & 0xFFFFFFFFL) | (BigInt(w(2 * k + 1) & 0xFFFFFFFFL) << 32))

          dut.io.soft_reset.poke(true.B)
          dut.io.load_valid.poke(false.B)
          dut.clock.step(2)
          dut.io.load_valid.poke(true.B)
          for ((d, i) <- words.zipWithIndex) {
            dut.io.load_addr.poke(i.U(17.W))
            dut.io.load_data.poke(d.U(64.W))
            dut.clock.step()
          }
          dut.io.load_valid.poke(false.B)
          dut.io.tohost_addr.poke((0x80000000L + tohostOff).U(64.W))

          dut.io.soft_reset.poke(false.B)
          var cycles = 0
          while (!dut.io.halt.peek().litToBoolean && cycles < maxCycles) { dut.clock.step(); cycles += 1 }

          val halted = dut.io.halt.peek().litToBoolean
          val data   = dut.io.tohost_data.peek().litValue
          val tag    = s"misp n=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-14s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
