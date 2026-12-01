package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Repeats the same exception K times. Each time the handler checks x10..x14 (rolled back RAT) and resumes at the retry
// point. Leaked physical registers pile up over K iterations (64 pregs) and show up as a timeout.
//   ./mill MyCPU.test.testOnly MyCPU.ExcLeakSpec
// env: LEAK_ITERS (default 100), LEAK_MAX_CYCLES (default 40000); results in sim-out/exc-leak-result.txt
class ExcLeakSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val handlerOff = 0x100
  private val tohostOff  = 0x200
  private val iters      = sys.env.getOrElse("LEAK_ITERS", "100").toInt
  private val maxCycles  = sys.env.getOrElse("LEAK_MAX_CYCLES", "40000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/exc-leak-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def sd(rs2: Int, rs1: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | 0x23
  private def bne(rs1: Int, rs2: Int, off: Int): Long = {
    val o = off & 0x1FFF
    (((o >> 12) & 1).toLong << 31) | (((o >> 5) & 0x3F).toLong << 25) | (rs2.toLong << 20) | (rs1 << 15) |
      (1 << 12) | (((o >> 1) & 0xF).toLong << 8) | (((o >> 11) & 1).toLong << 7) | 0x63
  }
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL
  private val mret = 0x30200073L

  private def program(nNops: Int, fault: Long): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    emit(auipc(6, 0))                       // 0
    emit(addi(6, 6, handlerOff))            // 1  x6 = handler
    emit(csrrw(0, 0x305, 6))                // 2  mtvec
    emit(addi(20, 0, 0))                    // 3  x20 = iteration count
    emit(auipc(21, 0))                      // 4  at 0x10
    emit(addi(21, 21, 8))                   // 5  x21 = retry point (index 6, 0x18)
    for (k <- 0 until 5) emit(addi(10 + k, 0, k + 1))   // 6..10: x10..x14 = 1..5
    for (_ <- 0 until nNops) emit(nop)
    emit(fault)
    for (k <- 0 until 12) emit(addi(10 + k % 5, 0, 99))  // wrong path
    require(i < handlerOff / 4)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    val f = 20                              // handler index of the fail block
    hemit(addi(20, 20, 1))                  // 0
    hemit(addi(22, 0, iters))               // 1
    for (k <- 0 until 5) {                  // 2..11: check x10+k == k+1
      hemit(addi(23, 0, k + 1))
      hemit(bne(10 + k, 23, (f - (3 + 2 * k)) * 4))
    }
    hemit(bne(20, 22, 24))                  // 12 -> 18 (retry)
    hemit(addi(7, 0, 1))                    // 13
    hemit(auipc(8, 0))                      // 14
    hemit(addi(8, 8, tohostOff - (handlerOff + 4 * 14)))  // 15
    hemit(sd(7, 8))                         // 16
    hemit(loop)                             // 17
    hemit(csrrw(0, 0x341, 21))              // 18 mepc = retry point
    hemit(mret)                             // 19
    hemit(addi(7, 0, 3))                    // 20 fail
    hemit(auipc(8, 0))                      // 21
    hemit(addi(8, 8, tohostOff - (handlerOff + 4 * 21)))  // 22
    hemit(sd(7, 8))                         // 23
    hemit(loop)                             // 24
    w
  }

  describe("repeated exceptions") {
    it(s"keep the RAT and free list intact over $iters iterations") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for ((fname, fault) <- Seq(("illegal", 0L), ("ebreak", 0x00100073L)); n <- 0 until 8) {
          val w = program(n, fault)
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
          val tag    = s"$fname nops=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-16s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-16s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-16s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
