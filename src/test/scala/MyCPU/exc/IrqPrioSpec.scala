package MyCPU

import chisel3._
import chisel3.simulator.scalatest.ChiselSim
import org.scalatest.funspec.AnyFunSpec

import java.nio.file.{Files, Path, Paths}
import java.nio.file.StandardOpenOption.{APPEND, CREATE, TRUNCATE_EXISTING}
import scala.collection.mutable.ArrayBuffer

import MyCPU.common._

// Interrupt priority: msip = 1 and mtimecmp = 0 are both set before mstatus.MIE is enabled, so MSI and MTI are pending
// together. The handler appends its mcause low byte to x22 (x22 = x22 << 8 + cause), clears the source it served and returns.
// Expected: first MSI (3), then MTI (7), so x22 == 0x307 after exactly two interrupts (x21 == 2).
// n inserts n nops before the csrrs that enables MIE. tohost: 1 pass, 3 wrong order or count.
//   ./mill MyCPU.test.testOnly MyCPU.IrqPrioSpec
// env: IRQP_MAX_CYCLES (default 5000); results in sim-out/irqp-result.txt
class IrqPrioSpec extends AnyFunSpec with ChiselSim {
  implicit val p: CoreParams = CoreParams(numRobEntries = 16, numIssueEntries = 8)
  implicit val tlp: TileLinkParams = TileLinkParams()

  private val handlerOff = 0x100
  private val tohostOff  = 0x200
  private val maxCycles  = sys.env.getOrElse("IRQP_MAX_CYCLES", "5000").toInt
  private val resultFile: Path =
    Paths.get(sys.env.getOrElse("MILL_WORKSPACE_ROOT", sys.props("user.dir"))).resolve("sim-out/irqp-result.txt")
  private def appendResult(line: String): Unit =
    Files.write(resultFile, (line + "\n").getBytes("UTF-8"), CREATE, APPEND)

  private def addi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (rd << 7) | 0x13
  private def andi(rd: Int, rs1: Int, imm: Int): Long = ((imm & 0xFFF).toLong << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x13
  private def slli(rd: Int, rs1: Int, sh: Int): Long = (sh.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x13
  private def add(rd: Int, rs1: Int, rs2: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (rd << 7) | 0x33
  private def lui(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x37
  private def auipc(rd: Int, imm20: Int): Long = ((imm20 & 0xFFFFF).toLong << 12) | (rd << 7) | 0x17
  private def csrrw(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73
  private def csrrs(rd: Int, csr: Int, rs1: Int): Long = (csr.toLong << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73
  private def sd(rs2: Int, rs1: Int): Long = (rs2.toLong << 20) | (rs1 << 15) | (3 << 12) | 0x23
  private def bne(rs1: Int, rs2: Int, off: Int): Long = {
    val o = off & 0x1FFF
    (((o >> 12) & 1).toLong << 31) | (((o >> 5) & 0x3F).toLong << 25) | (rs2.toLong << 20) | (rs1 << 15) |
      (1 << 12) | (((o >> 1) & 0xF).toLong << 8) | (((o >> 11) & 1).toLong << 7) | 0x63
  }
  private val nop  = addi(0, 0, 0)
  private val loop = 0x6FL
  private val mret = 0x30200073L

  private def program(n: Int): Array[Long] = {
    val w = Array.fill[Long](0x400 / 4)(0L)
    var i = 0
    def emit(x: Long): Unit = { w(i) = x; i += 1 }
    emit(auipc(6, 0))
    emit(addi(6, 6, handlerOff))            // x6 = handler
    emit(csrrw(0, 0x305, 6))                // mtvec
    emit(lui(5, 0x2000))                    // x5 = msip
    emit(lui(9, 0x2004))                    // x9 = mtimecmp
    emit(addi(26, 0, -1))                   // all ones
    emit(addi(27, 0, 1))
    emit(sd(27, 5))                         // msip = 1
    emit(sd(0, 9))                          // mtimecmp = 0, timer pending
    emit(addi(11, 0, 0x88))
    emit(csrrw(0, 0x304, 11))               // mie = MSIE | MTIE
    emit(addi(12, 0, 8))
    for (_ <- 0 until n) emit(nop)
    emit(csrrs(0, 0x300, 12))               // mstatus.MIE = 1, both pending
    emit(addi(20, 20, 1))                   // wait for two interrupts
    emit(addi(23, 0, 2))
    emit(bne(21, 23, -8))
    emit(addi(23, 0, 0x307))
    val b = i
    emit(nop)                               // bne x22, x23 -> fail (patched below)
    emit(addi(7, 0, 1)); val a1 = i; emit(auipc(8, 0))
    emit(addi(8, 8, tohostOff - 4 * a1)); emit(sd(7, 8)); emit(loop)
    val failStart = i
    emit(addi(7, 0, 3)); val a2 = i; emit(auipc(8, 0))
    emit(addi(8, 8, tohostOff - 4 * a2)); emit(sd(7, 8)); emit(loop)
    w(b) = bne(22, 23, (failStart - b) * 4)
    require(i < handlerOff / 4)

    var h = handlerOff / 4
    def hemit(x: Long): Unit = { w(h) = x; h += 1 }
    hemit(csrrs(13, 0x342, 0))              // mcause
    hemit(andi(14, 13, 0xFF))
    hemit(slli(22, 22, 8))
    hemit(add(22, 22, 14))
    hemit(addi(21, 21, 1))
    hemit(addi(15, 0, 3))
    hemit(bne(14, 15, 8))                   // not MSI: skip the msip clear
    hemit(sd(0, 5))                         // msip = 0
    hemit(addi(15, 0, 7))
    hemit(bne(14, 15, 8))                   // not MTI: skip the mtimecmp disarm
    hemit(sd(26, 9))                        // mtimecmp = all ones
    hemit(mret)
    w
  }

  describe("interrupt priority") {
    it("takes MSI before MTI when both are pending") {
      val failures = ArrayBuffer[String]()
      Files.createDirectories(resultFile.getParent)
      Files.write(resultFile, Array.emptyByteArray, CREATE, TRUNCATE_EXISTING)
      simulate(new TestHarness("")) { dut =>
        for (n <- 0 until 8) {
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
          val tag    = s"prio n=$n"
          if (!halted) { failures += s"$tag: timeout"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d timeout") }
          else if (data != 1) { failures += s"$tag: tohost=$data"; appendResult(f"FAIL $tag%-14s cycles=$cycles%-6d tohost=$data") }
          else appendResult(f"PASS $tag%-14s cycles=$cycles%-6d")
        }
      }
      assert(failures.isEmpty, s"${failures.length} failed: ${failures.mkString("; ")}")
    }
  }
}
